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
import io.temporal.testing.TestActivityEnvironment;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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
        support = new AgentTestSupport(tmp, fake);
        env.registerActivitiesImplementations(new AgentActivitiesImpl(support.runner(), support.accounts));
        env.setActivityHeartbeatListener(Long.class, details -> heartbeats.incrementAndGet());
        return env.newActivityStub(AgentActivities.class, ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .setHeartbeatTimeout(Duration.ofSeconds(30))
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
}
