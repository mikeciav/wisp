package dev.mikeciav.wisp.model;

import java.time.Duration;

/** Workflows cannot read Spring config, so the poller passes these in. {@code review} is set on continue-as-new. */
public record IssueWorkflowInput(
        Candidate candidate,
        int priorHandbacks,
        boolean autoResume,
        double usagePauseAt,
        Duration runTimeout,
        Duration heartbeatTimeout,
        ReviewLoopState review) {

    public IssueWorkflowInput(Candidate candidate, int priorHandbacks, boolean autoResume,
                              double usagePauseAt, Duration runTimeout, Duration heartbeatTimeout) {
        this(candidate, priorHandbacks, autoResume, usagePauseAt, runTimeout, heartbeatTimeout, null);
    }

    public IssueWorkflowInput withReview(ReviewLoopState nextReview) {
        return new IssueWorkflowInput(candidate, priorHandbacks, autoResume, usagePauseAt, runTimeout,
                heartbeatTimeout, nextReview);
    }
}
