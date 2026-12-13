package dev.mikeciav.wisp.workflow;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * One poll over every configured account: starts an {@link IssueWorkflow} for each eligible issue, comments on
 * blocked ones and marks those that reached the hand-back cap. A Temporal Schedule starts it on the poll interval.
 */
@WorkflowInterface
public interface PollWorkflow {

    @WorkflowMethod
    void poll();
}
