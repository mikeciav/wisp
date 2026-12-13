package dev.mikeciav.wisp.workflow;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.Eligibility;
import dev.mikeciav.wisp.model.Eligibility.Kind;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import dev.mikeciav.wisp.model.TriggerSignal;
import dev.mikeciav.wisp.workflow.PollActivities.PollSettings;
import io.temporal.client.WorkflowOptions;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PollWorkflowTest {

    private static final Duration RUN = Duration.ofMinutes(90);
    private static final Duration HEARTBEAT = Duration.ofMinutes(5);

    private TestWorkflowEnvironment env;
    private GitHubActivities gitHub;
    private PollActivities poll;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        gitHub = mock(GitHubActivities.class, withSettings().withoutAnnotations());
        poll = mock(PollActivities.class, withSettings().withoutAnnotations());
        Worker worker = env.newWorker(ActivityStubs.WORKFLOW_QUEUE);
        worker.registerWorkflowImplementationTypes(PollWorkflowImpl.class);
        worker.registerActivitiesImplementations(gitHub, poll);
        env.start();
        when(poll.settings()).thenReturn(new PollSettings(List.of("mike"), true, 0.9, RUN, HEARTBEAT));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void routesEachEligibilityKind() {
        Candidate eligible = candidate(1);
        Candidate blocked = candidate(2);
        Candidate capped = candidate(3);
        Candidate notOptedIn = candidate(4);
        IssueRef blocker = new IssueRef("mikeciav", "sandbox", 99);
        when(gitHub.findCandidates("mike")).thenReturn(List.of(eligible, blocked, capped, notOptedIn));
        when(gitHub.checkEligibility(eligible)).thenReturn(new Eligibility(Kind.ELIGIBLE, List.of(), 2));
        when(gitHub.checkEligibility(blocked)).thenReturn(new Eligibility(Kind.BLOCKED, List.of(blocker), 0));
        when(gitHub.checkEligibility(capped)).thenReturn(new Eligibility(Kind.CAP_REACHED, List.of(), 3));
        when(gitHub.checkEligibility(notOptedIn)).thenReturn(new Eligibility(Kind.NOT_OPTED_IN, List.of(), 0));

        runPoll();

        verify(poll).startIssueWorkflow(new IssueWorkflowInput(eligible, 2, true, 0.9, RUN, HEARTBEAT));
        verify(poll, times(1)).startIssueWorkflow(any());
        verify(gitHub).postWaitingOnOnce(blocked.issue(), "mike", List.of(blocker));
        verify(gitHub, times(1)).postWaitingOnOnce(any(), any(), any());
        verify(gitHub).markCapReached(capped);
        verify(gitHub, times(1)).markCapReached(any());
    }

    @Test
    void oneFailingCandidateDoesNotStopOthers() {
        Candidate bad = candidate(1);
        Candidate good = candidate(2);
        when(gitHub.findCandidates("mike")).thenReturn(List.of(bad, good));
        when(gitHub.checkEligibility(bad)).thenThrow(
                ApplicationFailure.newNonRetryableFailure("boom", "GitHubRejected"));
        when(gitHub.checkEligibility(good)).thenReturn(new Eligibility(Kind.ELIGIBLE, List.of(), 0));

        runPoll();

        verify(poll).startIssueWorkflow(new IssueWorkflowInput(good, 0, true, 0.9, RUN, HEARTBEAT));
        verify(poll, never()).startIssueWorkflow(eq(new IssueWorkflowInput(bad, 0, true, 0.9, RUN, HEARTBEAT)));
    }

    @Test
    void findCandidatesFailureForOneAccountStillPollsTheOther() {
        when(poll.settings()).thenReturn(new PollSettings(List.of("mike", "work"), true, 0.9, RUN, HEARTBEAT));
        Candidate good = new Candidate(new IssueRef("acme", "app", 5), "work", Set.of(TriggerSignal.LABEL));
        when(gitHub.findCandidates("mike")).thenThrow(
                ApplicationFailure.newNonRetryableFailure("boom", "GitHubRejected"));
        when(gitHub.findCandidates("work")).thenReturn(List.of(good));
        when(gitHub.checkEligibility(good)).thenReturn(new Eligibility(Kind.ELIGIBLE, List.of(), 0));

        runPoll();

        verify(poll).startIssueWorkflow(new IssueWorkflowInput(good, 0, true, 0.9, RUN, HEARTBEAT));
    }

    private void runPoll() {
        PollWorkflow workflow = env.getWorkflowClient().newWorkflowStub(PollWorkflow.class,
                WorkflowOptions.newBuilder().setTaskQueue(ActivityStubs.WORKFLOW_QUEUE).build());
        workflow.poll();
    }

    private static Candidate candidate(int number) {
        return new Candidate(new IssueRef("mikeciav", "sandbox", number), "mike", Set.of(TriggerSignal.LABEL));
    }
}
