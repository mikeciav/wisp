package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.common.SearchAttributes;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class PollActivitiesImpl implements PollActivities {

    private final WorkflowClient client;
    private final WispProperties props;
    private final AccountRegistry accounts;

    @Autowired
    public PollActivitiesImpl(WorkflowClient client, WispProperties props, AccountRegistry accounts) {
        this.client = client;
        this.props = props;
        this.accounts = accounts;
    }

    @Override
    public PollSettings settings() {
        WispProperties.Agent agent = props.agent();
        // Same properties the agent activities enforce internally; the issue workflow sizes its timeouts from them.
        return new PollSettings(accounts.accountNames(), agent.autoResume(), agent.usagePauseAt(),
                agent.runTimeout(), agent.heartbeatTimeout());
    }

    @Override
    public void startIssueWorkflow(IssueWorkflowInput input) {
        IssueRef issue = input.candidate().issue();
        IssueWorkflow workflow = client.newWorkflowStub(IssueWorkflow.class, WorkflowOptions.newBuilder()
                .setTaskQueue(ActivityStubs.WORKFLOW_QUEUE)
                .setWorkflowId(issue.workflowId())
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setTypedSearchAttributes(SearchAttributes.newBuilder()
                        .set(SearchAttrs.REPO, issue.repoFullName())
                        .set(SearchAttrs.ISSUE, (long) issue.number())
                        .build())
                .build());
        try {
            WorkflowClient.start(workflow::run, input);
        } catch (WorkflowExecutionAlreadyStarted alreadyRunning) {
            // An open run owns this issue; the next poll looks again after it closes.
        }
    }
}
