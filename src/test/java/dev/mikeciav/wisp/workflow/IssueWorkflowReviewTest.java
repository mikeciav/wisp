package dev.mikeciav.wisp.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import dev.mikeciav.wisp.agent.AgentActivities;
import dev.mikeciav.wisp.agent.UsageActivities;
import dev.mikeciav.wisp.git.GitActivities;
import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.github.GitHubActivities.PublishedPr;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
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
import dev.mikeciav.wisp.model.ReviewLoopState;
import dev.mikeciav.wisp.model.TriggerSignal;
import dev.mikeciav.wisp.model.WorkStatus;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.notify.NotifyActivities;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IssueWorkflowReviewTest {

    private static final IssueRef ISSUE = new IssueRef("mikeciav", "sandbox", 7);
    private static final String ACCOUNT = "mike";
    private static final Set<TriggerSignal> BOTH = Set.of(TriggerSignal.PROJECT, TriggerSignal.LABEL);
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
        when(git.commitAll(anyString(), anyString())).thenReturn(true);
        when(agent.runAgent(any())).thenReturn(new AgentOutcome(AgentStatus.DONE, "What changed",
                "Add retries to sync", "Add retry with backoff", null, "sess-1", null, "/logs/7.jsonl"));
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), anyBoolean()))
                .thenReturn(new PublishedPr(12, false));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void pollsEveryTwoMinutesUntilMergedThenCleansUp() {
        PrState open = new PrState(PrLifecycle.OPEN, "sha-1", WS.branch());
        PrState merged = new PrState(PrLifecycle.MERGED, "sha-1", WS.branch());
        when(gitHub.fetchPrState(ISSUE, ACCOUNT, 12)).thenReturn(open, open, open, merged);
        long before = env.currentTimeMillis();

        IssueResult result = run(BOTH, null);

        assertThat(result).isEqualTo(IssueResult.PR_MERGED);
        long elapsedMinutes = Duration.ofMillis(env.currentTimeMillis() - before).toMinutes();
        assertThat(elapsedMinutes).isGreaterThanOrEqualTo(8);
        verify(gitHub, times(4)).fetchPrState(ISSUE, ACCOUNT, 12);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, BOTH, WorkStatus.IN_REVIEW);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, BOTH, WorkStatus.DONE);
        verify(git).deleteBranch(ISSUE, WS.branch(), ACCOUNT);
    }

    @Test
    void closedUnmergedRemovesLabelAndDeletesBranch() {
        Set<TriggerSignal> labelOnly = Set.of(TriggerSignal.LABEL);
        when(gitHub.fetchPrState(ISSUE, ACCOUNT, 12))
                .thenReturn(new PrState(PrLifecycle.CLOSED, "sha-1", WS.branch()));

        IssueResult result = run(labelOnly, null);

        assertThat(result).isEqualTo(IssueResult.PR_CLOSED);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, labelOnly, WorkStatus.DONE);
        verify(git).deleteBranch(ISSUE, WS.branch(), ACCOUNT);
    }

    @Test
    void draftPrHandBackDoesNotEnterReviewLoop() {
        when(agent.runAgent(any())).thenReturn(new AgentOutcome(AgentStatus.BLOCKED, null, null, null,
                "Need API token", "sess-1", null, "/logs/7.jsonl"));
        when(git.hasCommitsAhead(WS)).thenReturn(true);
        when(gitHub.publishPullRequest(eq(ISSUE), eq(ACCOUNT), eq(WS), anyString(), any(), eq(true)))
                .thenReturn(new PublishedPr(12, true));

        IssueResult result = run(BOTH, null);

        assertThat(result).isEqualTo(IssueResult.HANDED_BACK);
        verify(gitHub, never()).fetchPrState(any(), any(), anyInt());
        verify(git, never()).deleteBranch(any(), any(), any());
    }

    @Test
    void transientFetchFailureLogsAndRetriesNextPoll() {
        ApplicationFailure transientError = ApplicationFailure.newFailure("502 Bad Gateway", "GitHubException");
        when(gitHub.fetchPrState(ISSUE, ACCOUNT, 12))
                .thenThrow(transientError, transientError, transientError, transientError, transientError)
                .thenReturn(new PrState(PrLifecycle.MERGED, "sha-1", WS.branch()));

        IssueResult result = run(BOTH, null);

        assertThat(result).isEqualTo(IssueResult.PR_MERGED);
        // 5 attempts on the first poll fail out of the activity stub; the next 2-minute poll succeeds.
        verify(gitHub, times(6)).fetchPrState(ISSUE, ACCOUNT, 12);
        verify(gitHub, never()).postComment(any(), any(), any(), any());
        verify(gitHub, never()).setStatus(any(), any(), any(), eq(WorkStatus.NEEDS_HUMAN));
    }

    @Test
    void permanentFetchFailureHandsBackInsteadOfSpinningForever() {
        when(gitHub.fetchPrState(ISSUE, ACCOUNT, 12))
                .thenThrow(ApplicationFailure.newNonRetryableFailure("404 Not Found",
                        GitHubActivitiesImpl.GITHUB_REJECTED));

        IssueResult result = run(BOTH, null);

        assertThat(result).isEqualTo(IssueResult.HANDED_BACK);
        verify(gitHub, times(1)).fetchPrState(ISSUE, ACCOUNT, 12);
        verify(gitHub).setStatus(ISSUE, ACCOUNT, BOTH, WorkStatus.NEEDS_HUMAN);
        verify(git, never()).deleteBranch(any(), any(), any());
    }

    @Test
    void cancellationDuringReviewDoesNotHandBackOrDeleteBranch() throws Exception {
        CountDownLatch enteredLoop = new CountDownLatch(1);
        when(gitHub.fetchPrState(ISSUE, ACCOUNT, 12)).thenAnswer(inv -> {
            enteredLoop.countDown();
            return new PrState(PrLifecycle.OPEN, "sha-1", WS.branch());
        });

        WorkflowStub stub = start(BOTH, null);
        env.sleep(Duration.ofMinutes(3));
        assertThat(enteredLoop.await(10, TimeUnit.SECONDS)).isTrue();
        stub.cancel();

        assertThatThrownBy(() -> stub.getResult(IssueResult.class))
                .isInstanceOf(WorkflowFailedException.class)
                .hasCauseInstanceOf(CanceledFailure.class);
        verify(gitHub, never()).postComment(any(), any(), any(), any());
        verify(gitHub, never()).setStatus(any(), any(), any(), eq(WorkStatus.NEEDS_HUMAN));
        verify(git, never()).deleteBranch(any(), any(), any());
    }

    @Test
    void continuesAsNewAfterPollLimitPreservingReviewState() {
        ReviewLoopState initial = new ReviewLoopState(12, WS.branch(), Set.of("review:9", "comment:42"), "sha-handled");
        AtomicInteger calls = new AtomicInteger();
        when(gitHub.fetchPrState(ISSUE, ACCOUNT, 12)).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            if (n <= IssueWorkflowImpl.MAX_POLLS_BEFORE_CONTINUE) {
                return new PrState(PrLifecycle.OPEN, "sha-handled", WS.branch());
            }
            return new PrState(PrLifecycle.MERGED, "sha-handled", WS.branch());
        });

        WorkflowStub stub = start(BOTH, initial);
        WorkflowExecution firstRun = stub.getExecution();
        IssueResult result = stub.getResult(IssueResult.class);

        assertThat(result).isEqualTo(IssueResult.PR_MERGED);
        assertThat(calls.get()).isEqualTo(IssueWorkflowImpl.MAX_POLLS_BEFORE_CONTINUE + 1);
        // Verify the initial run genuinely continued-as-new with the full ReviewLoopState intact.
        List<HistoryEvent> history = env.getWorkflowService().blockingStub()
                .getWorkflowExecutionHistory(GetWorkflowExecutionHistoryRequest.newBuilder()
                        .setNamespace(env.getNamespace())
                        .setExecution(firstRun)
                        .build())
                .getHistory()
                .getEventsList();
        HistoryEvent continuedEvent = history.stream()
                .filter(e -> e.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CONTINUED_AS_NEW)
                .findFirst()
                .orElseThrow();
        var attrs = continuedEvent.getWorkflowExecutionContinuedAsNewEventAttributes();
        IssueWorkflowInput carried = DefaultDataConverter.newDefaultInstance().fromPayload(
                attrs.getInput().getPayloads(0), IssueWorkflowInput.class, IssueWorkflowInput.class);
        assertThat(carried.review()).isEqualTo(initial);
        assertThat(List.copyOf(carried.review().handledIds())).containsExactly("comment:42", "review:9");
        assertThat(attrs.getNewExecutionRunId()).isNotBlank().isNotEqualTo(firstRun.getRunId());

        var finalAttrs = env.getWorkflowClient().newUntypedWorkflowStub(firstRun.getWorkflowId())
                .describe().getTypedSearchAttributes().getUntypedValues().entrySet().stream()
                .collect(Collectors.toMap(e -> e.getKey().getName(), e -> e.getValue()));
        assertThat(finalAttrs).containsEntry("WispRepo", "mikeciav/sandbox")
                .containsEntry("WispIssue", 7L)
                .containsEntry("WispPhase", "done");

        // Continued-as-new runs skip claim, workspace prep, and agent execution.
        verify(gitHub, never()).setStatus(any(), any(), any(), eq(WorkStatus.IN_PROGRESS));
        verify(agent, never()).runAgent(any());
        verify(gitHub).setStatus(ISSUE, ACCOUNT, BOTH, WorkStatus.DONE);
        verify(git).deleteBranch(ISSUE, WS.branch(), ACCOUNT);
    }

    private IssueResult run(Set<TriggerSignal> signals, ReviewLoopState review) {
        return start(signals, review).getResult(IssueResult.class);
    }

    private WorkflowStub start(Set<TriggerSignal> signals, ReviewLoopState review) {
        IssueWorkflow wf = env.getWorkflowClient().newWorkflowStub(IssueWorkflow.class, WorkflowOptions.newBuilder()
                .setTaskQueue(ActivityStubs.WORKFLOW_QUEUE)
                .setWorkflowId(ISSUE.workflowId() + "-" + System.nanoTime())
                .build());
        WorkflowStub untyped = WorkflowStub.fromTyped(wf);
        untyped.start(new IssueWorkflowInput(new Candidate(ISSUE, ACCOUNT, signals), 0, true, 0.9,
                Duration.ofMinutes(90), Duration.ofMinutes(5), review));
        return untyped;
    }
}
