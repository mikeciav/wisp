package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.Eligibility;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import dev.mikeciav.wisp.workflow.PollActivities.PollSettings;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;

/**
 * A failure for one candidate or one account is logged and skipped, so one bad issue or token never stops the rest
 * of the poll. The next scheduled poll retries whatever was skipped.
 */
public class PollWorkflowImpl implements PollWorkflow {

    private static final Logger log = Workflow.getLogger(PollWorkflowImpl.class);

    private final PollActivities poll = Workflow.newActivityStub(PollActivities.class, ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(30))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
            .build());
    private final GitHubActivities gitHub = ActivityStubs.gitHub();

    @Override
    public void poll() {
        PollSettings settings = poll.settings();
        for (String account : settings.accounts()) {
            List<Candidate> candidates;
            try {
                candidates = gitHub.findCandidates(account);
            } catch (ActivityFailure e) {
                log.warn("Finding candidates failed for account {}: {}", account, failureType(e));
                continue;
            }
            for (Candidate candidate : candidates) {
                try {
                    handle(candidate, settings);
                } catch (ActivityFailure e) {
                    log.warn("Polling {} failed: {}", candidate.issue().workflowId(), failureType(e));
                }
            }
        }
    }

    private void handle(Candidate candidate, PollSettings settings) {
        Eligibility eligibility = gitHub.checkEligibility(candidate);
        switch (eligibility.kind()) {
            case ELIGIBLE -> poll.startIssueWorkflow(new IssueWorkflowInput(candidate, eligibility.handbacks(),
                    settings.autoResume(), settings.usagePauseAt(), settings.runTimeout(),
                    settings.heartbeatTimeout()));
            case BLOCKED -> gitHub.postWaitingOnOnce(candidate.issue(), candidate.account(),
                    eligibility.openBlockers());
            case CAP_REACHED -> gitHub.markCapReached(candidate);
            case NOT_OPTED_IN -> { }
        }
    }

    private static String failureType(ActivityFailure e) {
        return e.getCause() instanceof ApplicationFailure app ? app.getType() : e.getClass().getSimpleName();
    }
}
