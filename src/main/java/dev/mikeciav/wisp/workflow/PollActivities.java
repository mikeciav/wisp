package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.model.IssueWorkflowInput;
import io.temporal.activity.ActivityInterface;
import java.time.Duration;
import java.util.List;

/** What the poll needs from outside the workflow sandbox: configuration, and a way to start issue workflows. */
@ActivityInterface
public interface PollActivities {

    /** The configuration a poll copies into each {@link IssueWorkflowInput}; workflows cannot read Spring config. */
    record PollSettings(List<String> accounts, boolean autoResume, double usagePauseAt, Duration runTimeout,
                        Duration heartbeatTimeout) {}

    PollSettings settings();

    /**
     * Starts {@link IssueWorkflow} under the issue's workflow ID. Returns normally when a run with that ID is
     * already open; a closed run does not prevent a new one.
     */
    void startIssueWorkflow(IssueWorkflowInput input);
}
