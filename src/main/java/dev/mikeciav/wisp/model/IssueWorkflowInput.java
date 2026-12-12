package dev.mikeciav.wisp.model;

import java.time.Duration;

/** Workflows cannot read Spring config, so the poller passes these in. */
public record IssueWorkflowInput(
        Candidate candidate,
        int priorHandbacks,
        boolean autoResume,
        double usagePauseAt,
        Duration runTimeout,
        Duration heartbeatTimeout) {}
