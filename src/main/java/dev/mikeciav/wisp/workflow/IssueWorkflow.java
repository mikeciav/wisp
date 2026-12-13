package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.model.IssueResult;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/** One run per issue: claim it, run the agent, then open a pull request or hand the issue back to a human. */
@WorkflowInterface
public interface IssueWorkflow {

    @WorkflowMethod
    IssueResult run(IssueWorkflowInput input);
}
