package dev.mikeciav.wisp.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import dev.mikeciav.wisp.agent.AgentActivities;
import dev.mikeciav.wisp.agent.AgentActivitiesImpl;
import dev.mikeciav.wisp.agent.UsageActivities;
import dev.mikeciav.wisp.git.GitActivities;
import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.github.GitHubActivities.PublishedPr;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
import dev.mikeciav.wisp.model.AgentOutcome;
import dev.mikeciav.wisp.model.AgentRequest;
import dev.mikeciav.wisp.model.AgentStatus;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.IssueResult;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import dev.mikeciav.wisp.model.PrLifecycle;
import dev.mikeciav.wisp.model.PrState;
import dev.mikeciav.wisp.model.RepoConfig;
import dev.mikeciav.wisp.model.TriggerSignal;
import dev.mikeciav.wisp.model.WorkStatus;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.notify.NotifyActivities;
import dev.mikeciav.wisp.safety.Marker;
import dev.mikeciav.wisp.safety.MarkerType;
import dev.mikeciav.wisp.safety.SecretLeak;
import io.temporal.activity.Activity;
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class IssueWorkflowTest {

    private static final IssueRef ISSUE = new IssueRef("mikeciav", "sandbox", 7);
    private static final String ACCOUNT = "mike";
    private static final Set<TriggerSignal> SIGNALS = Set.of(TriggerSignal.LABEL);
    private static final Workspace WS = new Workspace("/work/mikeciav/sandbox/7", "wisp/issue-7", "main", false);
    private static final IssueContext CONTEXT =
            new IssueContext(ISSUE, "Add retries", "Please add retries.", List.of(), List.of(), null);

    private TestWorkflowEnvironment env;
    private GitHubActivities gitHub;
    private GitActivities git;
    private UsageActivities usage;
    private NotifyActivities notifier;
    private AgentActivities agent;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        env.registerSearchAttribute("WispRepo", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
        env.registerSearchAttribute("WispIssue", IndexedValueType.INDEXED_VALUE_TYPE_INT);
        env.registerSearchAttribute("WispPhase", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);

        gitHub = mock(GitHubActivities.class, withSettings().withoutAnnotations());
        git = mock(GitActivities.class, withSettings().withoutAnnotations());
        usage = mock(UsageActivities.class, withSettings().withoutAnnotations());
        notifier = mock(NotifyActivities.class, withSettings().withoutAnnotations());
        agent = mock(AgentActivities.class, withSettings().withoutAnnotations());

        Worker main = env.newWorker(ActivityStubs.WORKFLOW_QUEUE);
        main.registerWorkflowImplementationTypes(IssueWorkflowImpl.class);
        main.registerActivitiesImplementations(gitHub, git, usage, notifier);
        Worker agentWorker = env.newWorker(ActivityStubs.AGENT_QUEUE);
        agentWorker.registerActivitiesImplementations(agent);
        env.start();

        when(gitHub.openBlockers(ISSUE, ACCOUNT)).thenReturn(List.of());
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenReturn(new RepoConfig(null, false));
        when(gitHub.loadIssueContext(ISSUE, ACCOUNT, null)).thenReturn(CONTEXT);
        when(git.prepareWorkspace(ISSUE, ACCOUNT)).thenReturn(WS);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenReturn(new PublishedPr(12, false));
        when(gitHub.fetchPrState(eq(ISSUE), eq(ACCOUNT), anyInt()))
                .thenReturn(new PrState(PrLifecycle.MERGED, "sha-1", WS.branch()));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void happyPathOpensPrAndMovesToInReview() {
        when(agent.runAgent(any())).thenReturn(done());
        when(git.commitAll(WS.path(), "Add retry with backoff")).thenReturn(true);

        WorkflowStub stub = start(0);
        IssueResult result = stub.getResult(IssueResult.class);

        assertThat(result).isEqualTo(IssueResult.PR_MERGED);
        InOrder order = inOrder(gitHub, git, agent, notifier);
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_PROGRESS);
        order.verify(git).prepareWorkspace(ISSUE, ACCOUNT);
        order.verify(agent).runAgent(any());
        order.verify(git).commitAll(WS.path(), "Add retry with backoff");
        order.verify(git).push(WS, ACCOUNT);
        order.verify(gitHub).publishPullRequest(ISSUE, ACCOUNT, WS, "Add retries to sync", "What changed", false);
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_REVIEW);
        order.verify(notifier).notify(eq(ACCOUNT), eq("PR opened"), anyString(),
                eq("https://github.com/mikeciav/sandbox/pull/12"));
        order.verify(git).removeWorkspace(WS);
        order.verify(gitHub).fetchPrState(ISSUE, ACCOUNT, 12);
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.DONE);
        order.verify(git).deleteBranch(ISSUE, WS.branch(), ACCOUNT);
        verify(gitHub, never()).postComment(any(), any(), any(), any());
        verify(agent, never()).runSetup(any(), any(), any());

        Map<String, List<?>> attrs = stub.describe().getTypedSearchAttributes().getUntypedValues().entrySet()
                .stream().collect(Collectors.toMap(e -> e.getKey().getName(),
                        e -> List.of(e.getValue())));
        assertThat(attrs).containsEntry("WispPhase", List.of("done"))
                .containsEntry("WispRepo", List.of("mikeciav/sandbox"))
                .containsEntry("WispIssue", List.of(7L));
    }

    @Test
    void doneOnContinuedBranchPublishesReadyPr() {
        Workspace continued = new Workspace(WS.path(), WS.branch(), "main", true);
        when(git.prepareWorkspace(ISSUE, ACCOUNT)).thenReturn(continued);
        when(agent.runAgent(any())).thenReturn(done());
        when(git.commitAll(WS.path(), "Add retry with backoff")).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(continued), anyString(), any(), anyBoolean()))
                .thenReturn(new PublishedPr(9, false));

        assertThat(run(1)).isEqualTo(IssueResult.PR_MERGED);

        verify(gitHub).publishPullRequest(ISSUE, ACCOUNT, continued, "Add retries to sync", "What changed", false);
        verify(gitHub, never()).publishPullRequest(any(), any(), any(), any(), any(), eq(true));
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_REVIEW);
    }

    @Test
    void blockerAtClaimUnclaimsAndPostsWaitingOn() {
        IssueRef blocker = new IssueRef("mikeciav", "sandbox", 3);
        when(gitHub.openBlockers(ISSUE, ACCOUNT)).thenReturn(List.of(blocker));

        assertThat(run(0)).isEqualTo(IssueResult.UNCLAIMED);

        InOrder order = inOrder(gitHub);
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_PROGRESS);
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.READY);
        order.verify(gitHub).postWaitingOnOnce(ISSUE, ACCOUNT, List.of(blocker));
        verify(gitHub, never()).postComment(any(), any(), any(), any());
        verify(gitHub, never()).setStatus(any(), any(), any(), eq(WorkStatus.NEEDS_HUMAN));
        verify(gitHub, never()).readRepoConfig(any(), any());
        verify(agent, never()).runAgent(any());
        verify(git, never()).prepareWorkspace(any(), any());
    }

    @Test
    void blockedOutcomeHandsBackWithAttemptMarker() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));

        assertThat(run(1)).isEqualTo(IssueResult.HANDED_BACK);

        InOrder order = inOrder(gitHub);
        order.verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.HANDBACK, Map.of("attempt", "2")),
                "I need the API spec.");
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(git).commitAll(WS.path(), "WIP on #7: waiting on a human");
        verify(git, never()).push(any(), any());
        verify(gitHub, never()).publishPullRequest(any(), any(), any(), any(), any(), anyBoolean());
        verify(notifier).notify(eq(ACCOUNT), eq("Handed back"), anyString(),
                eq("https://github.com/mikeciav/sandbox/issues/7"));
        verify(git).removeWorkspace(WS);
    }

    @Test
    void blockedPrFailureStillPostsAgentHandback() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));
        when(git.hasCommitsAhead(WS)).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("Validation Failed",
                        GitHubActivitiesImpl.GITHUB_REJECTED));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.HANDBACK, Map.of("attempt", "1")),
                "I need the API spec.\n\nCouldn't publish the work so far: Validation Failed. "
                        + "It's on branch wisp/issue-7.");
        verify(gitHub, never()).postComment(any(), any(), eq(new Marker(MarkerType.INFRA_FAILURE, Map.of())), any());
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void blockedWithChangesOpensDraftAndHandsBack() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));
        when(git.commitAll(anyString(), anyString())).thenReturn(true);
        when(git.hasCommitsAhead(WS)).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenReturn(new PublishedPr(15, true));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        InOrder order = inOrder(git, gitHub);
        order.verify(git).push(WS, ACCOUNT);
        order.verify(gitHub).publishPullRequest(ISSUE, ACCOUNT, WS, "Add retries", "I need the API spec.", true);
        order.verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.HANDBACK, Map.of("attempt", "1")),
                "I need the API spec.\n\nWork so far is in draft PR #15.");
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void doneWithoutChangesHandsBack() {
        when(agent.runAgent(any())).thenReturn(done());

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.HANDBACK, Map.of("attempt", "1")),
                IssueWorkflowImpl.NO_CHANGES);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(git, never()).push(any(), any());
        verify(gitHub, never()).publishPullRequest(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void agentFailureTwiceGivesInfraHandbackAfterFreshWorktreeRetry() {
        when(agent.runAgent(any())).thenThrow(
                ApplicationFailure.newFailure("No result file", AgentActivitiesImpl.AGENT_RUN_FAILED));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(git, times(2)).prepareWorkspace(ISSUE, ACCOUNT);
        verify(agent, times(2)).runAgent(any());
        String text = postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of()));
        assertThat(text).startsWith("What broke: running the agent").contains("No result file");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(git).removeWorkspace(WS);
        verify(gitHub, never()).publishPullRequest(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void agentTimeoutDoesNotRetry() {
        when(agent.runAgent(any())).thenThrow(
                ApplicationFailure.newNonRetryableFailure("Agent run timed out", AgentActivitiesImpl.AGENT_TIMED_OUT));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(git, times(1)).prepareWorkspace(ISSUE, ACCOUNT);
        verify(agent, times(1)).runAgent(any());
    }

    @Test
    void setupFailureGivesInfraHandbackWithTail() {
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenReturn(new RepoConfig("./gradlew build", false));
        doThrow(ApplicationFailure.newNonRetryableFailure("Setup exited with 1\nBUILD FAILED: missing jdk",
                AgentActivitiesImpl.SETUP_FAILED))
                .when(agent).runSetup(ACCOUNT, WS.path(), "./gradlew build");

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        String text = postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of()));
        assertThat(text).startsWith("What broke: running setup").contains("BUILD FAILED: missing jdk");
        verify(agent, never()).runAgent(any());
        verify(git).removeWorkspace(WS);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void m3ConfigHandsBack() {
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenReturn(new RepoConfig(null, true));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.INFRA_FAILURE, Map.of()),
                IssueWorkflowImpl.NEEDS_M3);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(git, never()).prepareWorkspace(any(), any());
        verify(git, never()).removeWorkspace(any());
    }

    @Test
    void missingConfigHandsBack() {
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenReturn(null);

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.INFRA_FAILURE, Map.of()),
                IssueWorkflowImpl.NO_CONFIG);
    }

    @Test
    void invalidRepoConfigGivesInfraHandback() {
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenThrow(ApplicationFailure.newNonRetryableFailure(
                "Malformed .wisp.yml: 'setup' must be a string", GitHubActivitiesImpl.INVALID_REPO_CONFIG));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).readRepoConfig(ISSUE, ACCOUNT);
        String text = postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of()));
        assertThat(text).isEqualTo(
                "This repo's .wisp.yml couldn't be parsed.\n\n```\nMalformed .wisp.yml: 'setup' must be a string\n```");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void invalidRepoConfigWithoutMessageSaysNoDetails() {
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenThrow(ApplicationFailure.newNonRetryableFailure(
                null, GitHubActivitiesImpl.INVALID_REPO_CONFIG));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        String text = postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of()));
        assertThat(text).isEqualTo("This repo's .wisp.yml couldn't be parsed.\n\n```\n(no details)\n```");
    }

    @Test
    void inReviewFailureStillReturnsPrOpened() {
        when(agent.runAgent(any())).thenReturn(done());
        when(git.commitAll(anyString(), anyString())).thenReturn(true);
        doThrow(ApplicationFailure.newNonRetryableFailure("Project not found", GitHubActivitiesImpl.GITHUB_REJECTED))
                .when(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_REVIEW);

        assertThat(run(0)).isEqualTo(IssueResult.PR_MERGED);

        verify(gitHub, never()).postComment(any(), any(), any(), any());
        verify(gitHub, never()).setStatus(any(), any(), any(), eq(WorkStatus.NEEDS_HUMAN));
        verify(notifier).notify(eq(ACCOUNT), eq("PR opened"), anyString(), anyString());
        verify(git).removeWorkspace(WS);
    }

    @Test
    void inReviewRetriesThroughAnOutage() {
        when(agent.runAgent(any())).thenReturn(done());
        when(git.commitAll(anyString(), anyString())).thenReturn(true);
        ApplicationFailure outage = ApplicationFailure.newFailure("502 Bad Gateway", "GitHubException");
        doThrow(outage, outage, outage, outage, outage, outage).doNothing()
                .when(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_REVIEW);

        assertThat(run(0)).isEqualTo(IssueResult.PR_MERGED);

        verify(gitHub, times(7)).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_REVIEW);
    }

    @Test
    void donePublishFailureAfterPushSaysWhereTheWorkIs() {
        when(agent.runAgent(any())).thenReturn(done());
        when(git.commitAll(anyString(), anyString())).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("Validation Failed",
                        GitHubActivitiesImpl.GITHUB_REJECTED));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        String text = postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of()));
        assertThat(text).startsWith("What broke: opening the pull request").contains("Validation Failed")
                .endsWith("The work is on branch wisp/issue-7.");
    }

    @Test
    void handbackCommentWithSecretIsRepostedGenerically() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));
        Marker marker = new Marker(MarkerType.HANDBACK, Map.of("attempt", "1"));
        doThrow(SecretLeak.of(List.of("API_KEY")))
                .when(gitHub).postComment(ISSUE, ACCOUNT, marker, "I need the API spec.");

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        InOrder order = inOrder(gitHub);
        order.verify(gitHub).postComment(ISSUE, ACCOUNT, marker, "I need the API spec.");
        order.verify(gitHub).postComment(ISSUE, ACCOUNT, marker,
                "Blocked: outgoing text contained API_KEY. That text was not posted.");
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void handbackCommentRetriesThroughAnOutage() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));
        Marker marker = new Marker(MarkerType.HANDBACK, Map.of("attempt", "1"));
        ApplicationFailure outage = ApplicationFailure.newFailure("502 Bad Gateway", "GitHubException");
        doThrow(outage, outage, outage, outage, outage, outage).doNothing()
                .when(gitHub).postComment(ISSUE, ACCOUNT, marker, "I need the API spec.");

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub, times(7)).postComment(ISSUE, ACCOUNT, marker, "I need the API spec.");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void cancellingMidRunHandsBackAndEndsCancelled() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        AtomicBoolean agentFinished = new AtomicBoolean();
        AtomicBoolean finishedBeforeRemoval = new AtomicBoolean();
        // Heartbeats until the cancel reaches the activity, like the real one does while claude runs.
        when(agent.runAgent(any())).thenAnswer(inv -> {
            running.countDown();
            try {
                for (int i = 0; i < 300; i++) {
                    Activity.getExecutionContext().heartbeat(i);
                    Thread.sleep(100);
                }
                return done();
            } finally {
                agentFinished.set(true);
            }
        });
        doAnswer(inv -> {
            finishedBeforeRemoval.set(agentFinished.get());
            return null;
        }).when(git).removeWorkspace(WS);

        // A short heartbeat timeout keeps the SDK's heartbeat throttling, and so the cancel delivery, fast.
        WorkflowStub stub = start(0, Duration.ofSeconds(1));
        assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();
        stub.cancel();

        assertThatThrownBy(() -> stub.getResult(IssueResult.class))
                .isInstanceOf(WorkflowFailedException.class)
                .hasCauseInstanceOf(CanceledFailure.class);
        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.INFRA_FAILURE, Map.of()),
                IssueWorkflowImpl.CANCELLED);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(git).removeWorkspace(WS);
        assertThat(finishedBeforeRemoval).isTrue();
        verify(git, never()).push(any(), any());
    }

    @Test
    void secretLeakOnPrHandsBackGenerically() {
        when(agent.runAgent(any())).thenReturn(done());
        when(git.commitAll(anyString(), anyString())).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenThrow(SecretLeak.of(List.of("DATABASE_URL")));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub, times(1)).publishPullRequest(any(), any(), any(), any(), any(), anyBoolean());
        String text = postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of()));
        assertThat(text).isEqualTo("Blocked: outgoing text contained DATABASE_URL. That text was not posted.\n\n"
                + "The work is on branch wisp/issue-7.")
                .doesNotContain("What changed");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void blockedSecretLeakHidesHandbackText() {
        when(agent.runAgent(any())).thenReturn(blocked("token is sk-123"));
        when(git.hasCommitsAhead(WS)).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenThrow(SecretLeak.of(List.of("API_KEY")));

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        String text = postedText(new Marker(MarkerType.HANDBACK, Map.of("attempt", "1")));
        assertThat(text).startsWith("Blocked: outgoing text contained API_KEY. That text was not posted.")
                .contains("It's on branch wisp/issue-7.")
                .doesNotContain("sk-123");
    }

    @Test
    void handbackCommentFailureStillSetsNeedsHuman() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));
        doThrow(ApplicationFailure.newNonRetryableFailure("Issue is locked", GitHubActivitiesImpl.GITHUB_REJECTED))
                .when(gitHub).postComment(any(), any(), any(), any());

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(notifier).notify(eq(ACCOUNT), eq("Handed back"), anyString(), anyString());
        verify(git).removeWorkspace(WS);
    }

    @Test
    void usageGateSleepsBeforeRun() {
        Instant start = Instant.ofEpochMilli(env.currentTimeMillis());
        when(usage.usageGate(eq(ACCOUNT), anyDouble())).thenReturn(start.plus(Duration.ofHours(3)));
        AtomicLong ranAt = new AtomicLong();
        when(agent.runAgent(any())).thenAnswer(inv -> {
            ranAt.set(env.currentTimeMillis());
            return blocked("stuck");
        });

        run(0);

        verify(usage).usageGate(ACCOUNT, 0.9);
        assertThat(Instant.ofEpochMilli(ranAt.get())).isAfterOrEqualTo(start.plus(Duration.ofHours(3)));
        ArgumentCaptor<AgentRequest> req = ArgumentCaptor.forClass(AgentRequest.class);
        verify(agent).runAgent(req.capture());
        assertThat(req.getValue().usagePauseAt()).isEqualTo(0.9);
        assertThat(req.getValue().prompt()).contains("Add retries");
    }

    @Test
    void misconfiguredBoardFailsTheHandbackStatusMoveFast() {
        when(agent.runAgent(any())).thenReturn(blocked("I need the API spec."));
        doThrow(new IllegalArgumentException("Project mikeciav/1 has no Status option named Needs human"))
                .when(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        long start = env.currentTimeMillis();

        assertThat(run(0)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub, times(1)).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        InOrder order = inOrder(notifier, gitHub, git);
        order.verify(notifier).notify(eq(ACCOUNT), eq("Handed back"), anyString(), anyString());
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        order.verify(git).removeWorkspace(WS);
        assertThat(env.currentTimeMillis() - start).isLessThan(Duration.ofMinutes(1).toMillis());
    }

    @Test
    void usageGateInThePastDoesNotSleep() {
        Instant start = Instant.ofEpochMilli(env.currentTimeMillis());
        when(usage.usageGate(eq(ACCOUNT), anyDouble())).thenReturn(start.minus(Duration.ofHours(1)));
        AtomicLong ranAt = new AtomicLong();
        when(agent.runAgent(any())).thenAnswer(inv -> {
            ranAt.set(env.currentTimeMillis());
            return blocked("stuck");
        });

        run(0);

        assertThat(Instant.ofEpochMilli(ranAt.get())).isBefore(start.plus(Duration.ofMinutes(1)));
    }

    private String postedText(Marker marker) {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(gitHub).postComment(eq(ISSUE), eq(ACCOUNT), argThat(m -> m.equals(marker)), text.capture());
        return text.getValue();
    }

    private IssueResult run(int priorHandbacks) {
        return start(priorHandbacks).getResult(IssueResult.class);
    }

    private WorkflowStub start(int priorHandbacks) {
        return start(priorHandbacks, Duration.ofMinutes(5));
    }

    private WorkflowStub start(int priorHandbacks, Duration heartbeatTimeout) {
        IssueWorkflow workflow = env.getWorkflowClient().newWorkflowStub(IssueWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(ActivityStubs.WORKFLOW_QUEUE)
                        .setWorkflowId(ISSUE.workflowId())
                        .build());
        IssueWorkflowInput input = new IssueWorkflowInput(new Candidate(ISSUE, ACCOUNT, SIGNALS), priorHandbacks,
                true, 0.9, Duration.ofMinutes(90), heartbeatTimeout);
        WorkflowStub stub = WorkflowStub.fromTyped(workflow);
        WorkflowClient.start(workflow::run, input);
        return stub;
    }

    private static AgentOutcome done() {
        return new AgentOutcome(AgentStatus.DONE, "What changed", "Add retries to sync", "Add retry with backoff",
                null, "session-1", null, "/logs/7.jsonl");
    }

    private static AgentOutcome blocked(String handback) {
        return new AgentOutcome(AgentStatus.BLOCKED, null, null, null, handback, "session-1", null,
                "/logs/7.jsonl");
    }
}
