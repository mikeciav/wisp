package dev.mikeciav.wisp.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.IssueResult;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import dev.mikeciav.wisp.model.TriggerSignal;
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowFailedException;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PollActivitiesImplTest {

    private static final IssueRef ISSUE = new IssueRef("mikeciav", "sandbox", 7);

    /** Stays open until cancelled. */
    public static class BlockingIssueWorkflow implements IssueWorkflow {
        @Override
        public IssueResult run(IssueWorkflowInput input) {
            Workflow.await(() -> false);
            return IssueResult.PR_OPENED;
        }
    }

    private TestWorkflowEnvironment env;
    private PollActivitiesImpl activities;

    @BeforeEach
    void setUp() {
        env = TestWorkflowEnvironment.newInstance();
        env.registerSearchAttribute("WispRepo", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
        env.registerSearchAttribute("WispIssue", IndexedValueType.INDEXED_VALUE_TYPE_INT);
        Worker worker = env.newWorker(ActivityStubs.WORKFLOW_QUEUE);
        worker.registerWorkflowImplementationTypes(BlockingIssueWorkflow.class);
        env.start();
        WispProperties props = new WispProperties(null, null, null, null, null, null);
        activities = new PollActivitiesImpl(env.getWorkflowClient(), props, new AccountRegistry(props));
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void alreadyRunningIsSwallowed() {
        activities.startIssueWorkflow(input());
        String firstRun = runId();

        activities.startIssueWorkflow(input());

        assertThat(runId()).isEqualTo(firstRun);
    }

    @Test
    void closedRunCanBeStartedAgain() {
        activities.startIssueWorkflow(input());
        String firstRun = runId();
        WorkflowStub stub = env.getWorkflowClient().newUntypedWorkflowStub(ISSUE.workflowId());
        stub.cancel();
        assertThatThrownBy(() -> stub.getResult(IssueResult.class)).isInstanceOf(WorkflowFailedException.class);

        activities.startIssueWorkflow(input());

        assertThat(runId()).isNotEqualTo(firstRun);
    }

    private String runId() {
        return env.getWorkflowClient().newUntypedWorkflowStub(ISSUE.workflowId())
                .describe().getExecution().getRunId();
    }

    private static IssueWorkflowInput input() {
        return new IssueWorkflowInput(new Candidate(ISSUE, "mike", Set.of(TriggerSignal.LABEL)), 0, true, 0.9,
                Duration.ofMinutes(90), Duration.ofMinutes(5));
    }
}
