package dev.mikeciav.wisp.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.model.AgentOutcome;
import dev.mikeciav.wisp.model.AgentRequest;
import dev.mikeciav.wisp.model.AgentStatus;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.testing.TestActivityEnvironment;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class AgentActivitiesImplTest {

    private static final Instant FIVE_HOUR_RESET = Instant.ofEpochSecond(1796884200);

    @TempDir
    Path tmp;

    private final TestActivityEnvironment env = TestActivityEnvironment.newInstance();
    private final AtomicInteger heartbeats = new AtomicInteger();
    private AgentTestSupport support;

    @AfterEach
    void tearDown() {
        env.close();
    }

    private AgentActivities activities(String fake) throws IOException {
        return activities(fake, ClaudeCliRunner.DEFAULT_SIGINT_GRACE, Duration.ofSeconds(30));
    }

    private AgentActivities activities(String fake, Duration sigintGrace, Duration heartbeatTimeout) throws IOException {
        support = new AgentTestSupport(tmp, fake);
        env.registerActivitiesImplementations(new AgentActivitiesImpl(support.runner(sigintGrace), support.accounts));
        env.setActivityHeartbeatListener(Long.class, details -> heartbeats.incrementAndGet());
        return env.newActivityStub(AgentActivities.class, ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .setHeartbeatTimeout(heartbeatTimeout)
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
                .build());
    }

    private AgentRequest request() {
        return new AgentRequest("mike", support.worktree.toString(), "Fix issue #7", 0.9);
    }

    private static ApplicationFailure applicationFailure(Throwable t) {
        assertThat(t).isInstanceOf(ActivityFailure.class);
        assertThat(t.getCause()).isInstanceOf(ApplicationFailure.class);
        return (ApplicationFailure) t.getCause();
    }

    @Test
    void doneProducesDoneOutcome() throws IOException {
        AgentActivities agent = activities("done.sh");

        AgentOutcome out = agent.runAgent(request());

        assertThat(out.status()).isEqualTo(AgentStatus.DONE);
        assertThat(out.summary()).isEqualTo("Added the retry flag");
        assertThat(out.prTitle()).isEqualTo("Add retry flag");
        assertThat(out.commitMessage()).isEqualTo("feat: add retry flag");
        assertThat(out.handback()).isNull();
        assertThat(out.sessionId()).isEqualTo("sess-done");
        assertThat(out.resumeAt()).isNull();
        // The SDK throttles heartbeats, so only the first is guaranteed to reach the server.
        assertThat(heartbeats.get()).isPositive();
        Path log = Path.of(out.streamLogPath());
        assertThat(log).exists();
        assertThat(log.startsWith(support.worktree)).isFalse();
        // The result file's directory is cleaned up; the stream log survives for a later summary.
        assertThat(log.resolveSibling("result")).doesNotExist();
    }

    @Test
    void blockedProducesBlockedOutcomeWithHandback() throws IOException {
        AgentOutcome out = activities("blocked.sh").runAgent(request());

        assertThat(out.status()).isEqualTo(AgentStatus.BLOCKED);
        assertThat(out.handback()).isEqualTo("Which config file should hold the retry flag?");
        assertThat(out.sessionId()).isEqualTo("sess-blocked");
        assertThat(out.summary()).isNull();
    }

    @Test
    void overLimitPausesQuicklyWithResumeAt() throws IOException {
        AgentActivities agent = activities("over-limit.sh");
        long start = System.nanoTime();

        AgentOutcome out = agent.runAgent(request());

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(25));
        assertThat(out.status()).isEqualTo(AgentStatus.PAUSED);
        assertThat(out.resumeAt()).isEqualTo(FIVE_HOUR_RESET);
        assertThat(out.sessionId()).isEqualTo("sess-over");
        assertThat(out.streamLogPath()).isNotNull();
        assertThat(support.tracker.latest("mike")).hasValueSatisfying(u -> assertThat(u.fiveHour()).isEqualTo(0.95));
    }

    @Test
    void missingResultFileThrowsAgentRunFailed() throws IOException {
        AgentActivities agent = activities("no-result.sh");

        assertThatThrownBy(() -> agent.runAgent(request())).satisfies(t -> {
            ApplicationFailure f = applicationFailure(t);
            assertThat(f.getType()).isEqualTo("AgentRunFailed");
            assertThat(f.isNonRetryable()).isFalse();
            assertThat(f.getOriginalMessage()).contains("without writing a result file").contains("forgot");
        });
    }

    @Test
    void crashThrowsAgentRunFailed() throws IOException {
        AgentActivities agent = activities("crash.sh");

        assertThatThrownBy(() -> agent.runAgent(request())).satisfies(t -> {
            ApplicationFailure f = applicationFailure(t);
            assertThat(f.getType()).isEqualTo("AgentRunFailed");
            assertThat(f.isNonRetryable()).isFalse();
            assertThat(f.getOriginalMessage()).contains("exited with code 1").contains("fatal: boom")
                    .doesNotContain(AgentTestSupport.CLAUDE_TOKEN);
        });
    }

    @Test
    void invalidResultJsonThrowsAgentRunFailed() throws IOException {
        Path fake = tmp.resolve("bad-json.sh");
        Files.writeString(fake, "#!/bin/sh\ncat > /dev/null\necho 'not json' > \"$WISP_RESULT\"\n");
        fake.toFile().setExecutable(true);
        AgentActivities agent = activities(fake.toString());

        assertThatThrownBy(() -> agent.runAgent(request())).satisfies(t ->
                assertThat(applicationFailure(t).getType()).isEqualTo("AgentRunFailed"));
    }

    private static final String OVER = "echo '{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"allowed_warning\","
            + "\"unifiedWindows\":{\"five_hour\":{\"utilization\":%s,\"resetsAt\":%d}}}}'\n";

    private static String over(double utilization, long resetsAt) {
        return OVER.formatted(utilization, resetsAt);
    }

    private void assertAgentRunFailed(AgentActivities agent, String messagePart) {
        assertThatThrownBy(() -> agent.runAgent(request())).satisfies(t -> {
            ApplicationFailure f = applicationFailure(t);
            assertThat(f.getType()).isEqualTo("AgentRunFailed");
            assertThat(f.isNonRetryable()).isFalse();
            assertThat(f.getOriginalMessage()).contains(messagePart);
        });
    }

    @Test
    void doneWithoutPrTitleOrCommitMessageThrowsAgentRunFailed() throws IOException {
        String fake = AgentTestSupport.script(tmp, "done-partial.sh",
                "echo '{\"status\":\"done\",\"summary\":\"Did it\",\"prTitle\":\" \"}' > \"$WISP_RESULT\"\n");

        assertAgentRunFailed(activities(fake), "missing prTitle, commitMessage");
    }

    @Test
    void blockedWithoutHandbackThrowsAgentRunFailed() throws IOException {
        String fake = AgentTestSupport.script(tmp, "blocked-empty.sh", "echo '{\"status\":\"blocked\"}' > \"$WISP_RESULT\"\n");

        assertAgentRunFailed(activities(fake), "missing handback");
    }

    @Test
    void symlinkedResultFileIsRejected() throws IOException {
        Files.writeString(tmp.resolve("elsewhere.json"), "{\"status\":\"blocked\",\"handback\":\"x\"}");
        String fake = AgentTestSupport.script(tmp, "symlink.sh", "ln -s '" + tmp.resolve("elsewhere.json") + "' \"$WISP_RESULT\"\n");

        assertAgentRunFailed(activities(fake), "without writing a result file");
    }

    @Test
    void hardlinkedResultFileIsRejected() throws IOException {
        String fake = AgentTestSupport.script(tmp, "hardlink.sh",
                "echo '{\"status\":\"blocked\",\"handback\":\"x\"}' > \"$WISP_RESULT.real\"\n"
                        + "ln \"$WISP_RESULT.real\" \"$WISP_RESULT\"\n");

        assertAgentRunFailed(activities(fake), "more than one hard link");
    }

    @Test
    void resultOwnedByForbiddenOwnerIsRejected() throws IOException {
        Path file = tmp.resolve("result.json");
        Files.writeString(file, "{}");
        var r = new ClaudeCliRunner.RunResult(0, null, null, false, file, tmp.resolve("log"), "");
        String me = Files.getOwner(file).getName();

        assertThat(AgentActivitiesImpl.readResult(r, "nobody-else")).isEqualTo("{}");
        assertThatThrownBy(() -> AgentActivitiesImpl.readResult(r, me))
                .isInstanceOf(ApplicationFailure.class).hasMessageContaining("owned by " + me);
    }

    @Test
    void pauseUsesTriggeringSnapshotAndToleratesMissingSession() throws IOException {
        // No init event; a later event with a different reset must not move resumeAt.
        String fake = AgentTestSupport.script(tmp, "over-twice.sh", "trap 'exit 130' INT\n"
                + over(0.95, 1796884200) + over(0.97, 1799999999) + "sleep 30 >/dev/null 2>&1 &\nwait $!\n");

        AgentOutcome out = activities(fake).runAgent(request());

        assertThat(out.status()).isEqualTo(AgentStatus.PAUSED);
        assertThat(out.resumeAt()).isEqualTo(FIVE_HOUR_RESET);
        assertThat(out.sessionId()).isNull();
    }

    @Test
    void validResultWrittenBeforeCleanExitBeatsPause() throws IOException {
        String fake = AgentTestSupport.script(tmp, "over-then-done.sh", "trap '' INT\n" + over(0.95, 1796884200)
                + "echo '{\"status\":\"done\",\"summary\":\"s\",\"prTitle\":\"t\",\"commitMessage\":\"c\"}' > \"$WISP_RESULT\"\n");

        AgentOutcome out = activities(fake).runAgent(request());

        assertThat(out.status()).isEqualTo(AgentStatus.DONE);
        assertThat(support.tracker.latest("mike")).hasValueSatisfying(u -> assertThat(u.fiveHour()).isEqualTo(0.95));
    }

    @Test
    void cliIgnoringSigintIsKilledAfterGrace() throws Exception {
        String fake = AgentTestSupport.script(tmp, "ignore-int.sh", "trap '' INT\n" + over(0.95, 1796884200)
                + "echo $$ > \"$PWD/cli.pid\"\nsleep 30\n");
        AgentActivities agent = activities(fake, Duration.ofSeconds(1), Duration.ofSeconds(30));
        long start = System.nanoTime();

        AgentOutcome out = agent.runAgent(request());

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(out.status()).isEqualTo(AgentStatus.PAUSED);
        assertThat(out.resumeAt()).isEqualTo(FIVE_HOUR_RESET);
        assertThat(AgentTestSupport.deadWithin5s(support.worktree.resolve("cli.pid"))).isTrue();
    }

    @Test
    void cancellationKillsTheCliPromptly() throws Exception {
        String fake = AgentTestSupport.script(tmp, "slow.sh", "echo '{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s\"}'\n"
                + "sleep 300 &\necho $! > \"$PWD/child.pid\"\necho $$ > \"$PWD/cli.pid\"\nwait\n");
        AgentActivities agent = activities(fake, Duration.ofSeconds(1), Duration.ofSeconds(1));
        CompletableFuture<AgentOutcome> run = CompletableFuture.supplyAsync(() -> agent.runAgent(request()));
        Path cliPid = support.worktree.resolve("cli.pid");
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(cliPid) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        long start = System.nanoTime();

        env.requestCancelActivity();

        assertThatThrownBy(() -> run.get(15, TimeUnit.SECONDS)).hasRootCauseInstanceOf(CanceledFailure.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(AgentTestSupport.deadWithin5s(cliPid)).isTrue();
        assertThat(AgentTestSupport.deadWithin5s(support.worktree.resolve("child.pid"))).isTrue();
    }

    @Test
    @EnabledOnOs(OS.LINUX) // Needs setsid: the sweep kills the CLI's whole process group after it exits.
    void orphanedChildrenAreSweptAfterExit() throws Exception {
        String fake = AgentTestSupport.script(tmp, "orphan.sh", "sleep 300 >/dev/null 2>&1 &\necho $! > \"$PWD/orphan.pid\"\n"
                + "echo '{\"status\":\"blocked\",\"handback\":\"x\"}' > \"$WISP_RESULT\"\n");

        AgentOutcome out = activities(fake).runAgent(request());

        assertThat(out.status()).isEqualTo(AgentStatus.BLOCKED);
        assertThat(AgentTestSupport.deadWithin5s(support.worktree.resolve("orphan.pid"))).isTrue();
    }
}
