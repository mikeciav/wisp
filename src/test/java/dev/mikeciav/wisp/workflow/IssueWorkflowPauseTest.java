package dev.mikeciav.wisp.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import dev.mikeciav.wisp.agent.AgentActivities;
import dev.mikeciav.wisp.agent.UsageActivities;
import dev.mikeciav.wisp.git.GitActivities;
import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.github.GitHubActivities.PublishedPr;
import dev.mikeciav.wisp.model.AgentOutcome;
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
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.failure.CanceledFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class IssueWorkflowPauseTest {

    private static final IssueRef ISSUE = new IssueRef("mikeciav", "sandbox", 7);
    private static final String ACCOUNT = "mike";
    private static final Set<TriggerSignal> SIGNALS = Set.of(TriggerSignal.LABEL);
    private static final Workspace WS = new Workspace("/work/mikeciav/sandbox/7", "wisp/issue-7", "main", false);
    private static final Workspace CONTINUED = new Workspace(WS.path(), WS.branch(), "main", true);
    private static final IssueContext CONTEXT =
            new IssueContext(ISSUE, "Add retries", "Please add retries.", List.of(), List.of(), null);
    private static final String SUMMARY = "Added the retry loop; the backoff tests are left.";
    private static final String BRANCH_URL = "https://github.com/mikeciav/sandbox/tree/wisp/issue-7";

    private TestWorkflowEnvironment env;
    private GitHubActivities gitHub;
    private GitActivities git;
    private UsageActivities usage;
    private NotifyActivities notifier;
    private AgentActivities agent;
    private Instant start;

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
        start = Instant.ofEpochMilli(env.currentTimeMillis());

        when(gitHub.openBlockers(ISSUE, ACCOUNT)).thenReturn(List.of());
        when(gitHub.readRepoConfig(ISSUE, ACCOUNT)).thenReturn(new RepoConfig(null, false));
        when(gitHub.loadIssueContext(eq(ISSUE), eq(ACCOUNT), any())).thenReturn(CONTEXT);
        // The first run starts the branch; a resumed run continues the pushed one.
        when(git.prepareWorkspace(ISSUE, ACCOUNT)).thenReturn(WS, CONTINUED);
        when(agent.summarizeProgress(ACCOUNT, WS.path(), "session-1", "/logs/7.jsonl")).thenReturn(SUMMARY);
        when(gitHub.stillPaused(ISSUE, ACCOUNT, SIGNALS)).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), any(), anyString(), any(), anyBoolean()))
                .thenReturn(new PublishedPr(12, false));
        when(gitHub.fetchPrState(eq(ISSUE), eq(ACCOUNT), anyInt()))
                .thenReturn(new PrState(PrLifecycle.MERGED, "sha-1", WS.branch()));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void pauseCommitsPushesCommentsAndLabels() {
        Instant resetsAt = start.plus(Duration.ofHours(4));
        when(agent.runAgent(any())).thenReturn(paused(resetsAt));

        assertThat(run(0, false)).isEqualTo(IssueResult.PAUSED_WAITING_FOR_HUMAN);

        Marker marker = new Marker(MarkerType.PAUSED, Map.of("resets", resetsAt.toString()));
        InOrder order = inOrder(gitHub, git, agent, notifier);
        order.verify(agent).summarizeProgress(ACCOUNT, WS.path(), "session-1", "/logs/7.jsonl");
        order.verify(git).commitAll(WS.path(), "WIP: paused at usage limit");
        order.verify(git).push(WS, ACCOUNT);
        order.verify(gitHub).postComment(eq(ISSUE), eq(ACCOUNT), eq(marker), anyString());
        order.verify(gitHub).setPaused(ISSUE, ACCOUNT, true);
        order.verify(notifier).notify(eq(ACCOUNT), eq("Paused at usage limit"), anyString(), anyString());
        order.verify(git).removeWorkspace(WS);

        assertThat(postedText(marker)).contains(SUMMARY).contains(BRANCH_URL).contains(resetsAt.toString());
        assertThat(phase()).isEqualTo(SearchAttrs.PAUSED);
        verify(gitHub, never()).setStatus(any(), any(), any(), eq(WorkStatus.NEEDS_HUMAN));
    }

    @Test
    void autoResumeRunsAgainAfterResetAndOpensPr() {
        Instant resetsAt = start.plus(Duration.ofHours(4));
        AtomicLong secondRunAt = new AtomicLong();
        when(agent.runAgent(any())).thenReturn(paused(resetsAt)).thenAnswer(inv -> {
            secondRunAt.set(env.currentTimeMillis());
            return done();
        });
        when(git.commitAll(WS.path(), "Add retry with backoff")).thenReturn(true);

        assertThat(run(0, true)).isEqualTo(IssueResult.PR_MERGED);

        assertThat(Instant.ofEpochMilli(secondRunAt.get()))
                .isAfterOrEqualTo(start.plus(Duration.ofHours(4)).plus(Duration.ofMinutes(2)));
        InOrder order = inOrder(gitHub, git, agent, notifier, usage);
        order.verify(gitHub).loadIssueContext(ISSUE, ACCOUNT, null);
        order.verify(gitHub).setPaused(ISSUE, ACCOUNT, true);
        order.verify(gitHub).stillPaused(ISSUE, ACCOUNT, SIGNALS);
        order.verify(gitHub).setPaused(ISSUE, ACCOUNT, false);
        order.verify(notifier).notify(eq(ACCOUNT), eq("Resuming"), anyString(), anyString());
        order.verify(usage).usageGate(eq(ACCOUNT), eq(0.9));
        order.verify(gitHub).loadIssueContext(ISSUE, ACCOUNT, SUMMARY);
        order.verify(gitHub).publishPullRequest(ISSUE, ACCOUNT, CONTINUED, "Add retries to sync", "What changed",
                false);
        order.verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.IN_REVIEW);
        verify(agent, times(2)).runAgent(any());
        verify(git, times(2)).prepareWorkspace(ISSUE, ACCOUNT);
    }

    @Test
    void humanTookOverEndsWithoutTouchingGitHub() {
        // A second run would end the test with a hand-back rather than pause forever.
        when(agent.runAgent(any())).thenReturn(paused(start.plus(Duration.ofHours(4))), blocked());
        CountDownLatch paused = new CountDownLatch(1);
        doAnswer(inv -> {
            paused.countDown();
            return null;
        }).when(git).removeWorkspace(WS);
        when(gitHub.stillPaused(ISSUE, ACCOUNT, SIGNALS)).thenReturn(false);

        WorkflowStub stub = start(0, true);
        // Removing the workspace is the last pause step. Test time only moves once no activity runs, so after
        // the short env.sleep the workflow is idle in the 4h sleep, and everything recorded later is after it.
        awaitLatch(paused);
        env.sleep(Duration.ofMinutes(1));
        verify(gitHub).setPaused(ISSUE, ACCOUNT, true);
        clearInvocations(gitHub, git, agent, notifier);

        assertThat(stub.getResult(IssueResult.class)).isEqualTo(IssueResult.HUMAN_TOOK_OVER);

        verify(gitHub).stillPaused(ISSUE, ACCOUNT, SIGNALS);
        verifyNoMoreInteractions(gitHub, git, agent);
    }

    @Test
    void autoResumeOffEndsAfterPause() {
        when(agent.runAgent(any())).thenReturn(paused(start.plus(Duration.ofHours(4))));

        assertThat(run(0, false)).isEqualTo(IssueResult.PAUSED_WAITING_FOR_HUMAN);

        assertThat(env.currentTimeMillis() - start.toEpochMilli()).isLessThan(Duration.ofMinutes(1).toMillis());
        verify(gitHub, never()).stillPaused(any(), any(), any());
        verify(gitHub, never()).setPaused(any(), any(), eq(false));
        verify(agent, times(1)).runAgent(any());
        assertThat(postedText(new Marker(MarkerType.PAUSED,
                Map.of("resets", start.plus(Duration.ofHours(4)).toString()))))
                .contains("Auto-resume is off");
    }

    @Test
    void pauseDoesNotIncrementHandbackAttempt() {
        when(agent.runAgent(any())).thenReturn(paused(start.plus(Duration.ofHours(4))), blocked());

        assertThat(run(1, true)).isEqualTo(IssueResult.HANDED_BACK);

        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.HANDBACK, Map.of("attempt", "2")),
                "I need the API spec.");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
    }

    @Test
    void cancellingDuringPauseHandsBackAndClearsTheLabel() {
        when(agent.runAgent(any())).thenReturn(paused(start.plus(Duration.ofHours(4))), blocked());
        CountDownLatch paused = new CountDownLatch(1);
        doAnswer(inv -> {
            paused.countDown();
            return null;
        }).when(git).removeWorkspace(WS);

        WorkflowStub stub = start(0, true);
        awaitLatch(paused);
        // Test time only moves once no activity runs, so after this the workflow is idle in the 4h sleep.
        env.sleep(Duration.ofMinutes(1));
        stub.cancel();

        assertThatThrownBy(() -> stub.getResult(IssueResult.class))
                .isInstanceOf(WorkflowFailedException.class)
                .hasCauseInstanceOf(CanceledFailure.class);
        verify(gitHub).setPaused(ISSUE, ACCOUNT, false);
        verify(gitHub).postComment(ISSUE, ACCOUNT, new Marker(MarkerType.INFRA_FAILURE, Map.of()),
                IssueWorkflowImpl.CANCELLED + "\n\nThe work is on branch wisp/issue-7.");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(gitHub, never()).stillPaused(any(), any(), any());
        verify(git, times(1)).removeWorkspace(WS);
        verify(agent, times(1)).runAgent(any());
    }

    @Test
    void fallbackWaitDoublesUpToFourHours() {
        assertThat(IssueWorkflowImpl.fallbackWait(1)).isEqualTo(Duration.ofMinutes(30));
        assertThat(IssueWorkflowImpl.fallbackWait(2)).isEqualTo(Duration.ofHours(1));
        assertThat(IssueWorkflowImpl.fallbackWait(3)).isEqualTo(Duration.ofHours(2));
        assertThat(IssueWorkflowImpl.fallbackWait(4)).isEqualTo(Duration.ofHours(4));
        assertThat(IssueWorkflowImpl.fallbackWait(5)).isEqualTo(Duration.ofHours(4));
        assertThat(IssueWorkflowImpl.fallbackWait(40)).isEqualTo(Duration.ofHours(4));
    }

    @Test
    void pausesWithoutResetTimeBackOff() {
        List<Long> runsAt = new CopyOnWriteArrayList<>();
        when(agent.runAgent(any())).thenAnswer(inv -> {
            runsAt.add(env.currentTimeMillis());
            return runsAt.size() <= IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES ? paused(null) : done();
        });
        when(git.commitAll(WS.path(), "Add retry with backoff")).thenReturn(true);

        assertThat(run(0, true)).isEqualTo(IssueResult.PR_MERGED);

        assertThat(runsAt).hasSize(IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES + 1);
        List<Duration> waits = List.of(Duration.ofMinutes(30), Duration.ofHours(1), Duration.ofHours(2),
                Duration.ofHours(4), Duration.ofHours(4));
        for (int i = 0; i < waits.size(); i++) {
            Duration expected = waits.get(i).plus(IssueWorkflowImpl.RESUME_MARGIN);
            Duration gap = Duration.ofMillis(runsAt.get(i + 1) - runsAt.get(i));
            assertThat(gap).as("wait after pause %d", i + 1)
                    .isBetween(expected, expected.plus(Duration.ofMinutes(1)));
        }
    }

    @Test
    void sixthPauseInARowHandsBack() {
        when(agent.runAgent(any())).thenReturn(paused(null));

        assertThat(run(0, true)).isEqualTo(IssueResult.HANDED_BACK);

        verify(agent, times(IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES + 1)).runAgent(any());
        verify(agent, times(IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES))
                .summarizeProgress(any(), any(), any(), any());
        // Every run's work is committed and pushed, the sixth's included, before the hand-back is posted.
        int runs = IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES + 1;
        verify(git, times(runs)).commitAll(WS.path(), "WIP: paused at usage limit");
        verify(git, times(runs)).push(any(), any());
        InOrder order = inOrder(agent, git, gitHub);
        for (int i = 0; i < runs; i++) {
            order.verify(agent).runAgent(any());
            order.verify(git).commitAll(WS.path(), "WIP: paused at usage limit");
            order.verify(git).push(any(), eq(ACCOUNT));
        }
        order.verify(gitHub).postComment(eq(ISSUE), eq(ACCOUNT),
                eq(new Marker(MarkerType.INFRA_FAILURE, Map.of())), anyString());
        verify(gitHub, times(IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES)).setPaused(ISSUE, ACCOUNT, true);
        verify(gitHub, times(IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES)).setPaused(ISSUE, ACCOUNT, false);
        assertThat(postedText(new Marker(MarkerType.INFRA_FAILURE, Map.of())))
                .isEqualTo("Paused 6 times in a row at the usage limit.\n\nThe work is on branch wisp/issue-7.");
        verify(gitHub).setStatus(ISSUE, ACCOUNT, SIGNALS, WorkStatus.NEEDS_HUMAN);
        verify(git, times(IssueWorkflowImpl.MAX_CONSECUTIVE_PAUSES + 1)).removeWorkspace(any());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private String phase() {
        return WorkflowStub.fromTyped(env.getWorkflowClient().newWorkflowStub(IssueWorkflow.class,
                ISSUE.workflowId())).describe().getTypedSearchAttributes().get(SearchAttrs.PHASE);
    }

    private String postedText(Marker marker) {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(gitHub).postComment(eq(ISSUE), eq(ACCOUNT), argThat(m -> m.equals(marker)), text.capture());
        return text.getValue();
    }

    private IssueResult run(int priorHandbacks, boolean autoResume) {
        return start(priorHandbacks, autoResume).getResult(IssueResult.class);
    }

    private WorkflowStub start(int priorHandbacks, boolean autoResume) {
        IssueWorkflow workflow = env.getWorkflowClient().newWorkflowStub(IssueWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setTaskQueue(ActivityStubs.WORKFLOW_QUEUE)
                        .setWorkflowId(ISSUE.workflowId())
                        .build());
        IssueWorkflowInput input = new IssueWorkflowInput(new Candidate(ISSUE, ACCOUNT, SIGNALS), priorHandbacks,
                autoResume, 0.9, Duration.ofMinutes(90), Duration.ofMinutes(5));
        WorkflowStub stub = WorkflowStub.fromTyped(workflow);
        WorkflowClient.start(workflow::run, input);
        return stub;
    }

    private static AgentOutcome paused(Instant resetsAt) {
        return new AgentOutcome(AgentStatus.PAUSED, null, null, null, null, "session-1", resetsAt, "/logs/7.jsonl");
    }

    private static AgentOutcome blocked() {
        return new AgentOutcome(AgentStatus.BLOCKED, null, null, null, "I need the API spec.", "session-2", null,
                "/logs/7.jsonl");
    }

    private static AgentOutcome done() {
        return new AgentOutcome(AgentStatus.DONE, "What changed", "Add retries to sync", "Add retry with backoff",
                null, "session-2", null, "/logs/7.jsonl");
    }
}
