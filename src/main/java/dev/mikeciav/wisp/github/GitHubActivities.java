package dev.mikeciav.wisp.github;

import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.Eligibility;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.PrState;
import dev.mikeciav.wisp.model.RepoConfig;
import dev.mikeciav.wisp.model.TriggerSignal;
import dev.mikeciav.wisp.model.WorkStatus;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.safety.Marker;
import io.temporal.activity.ActivityInterface;
import java.util.List;
import java.util.Set;

/**
 * Every GitHub read and write the workflow makes. Text the agent wrote is untrusted: {@link #postComment} and
 * {@link #publishPullRequest} neutralize {@code @mentions} (and, in pull requests, closing keywords), cap the
 * body and scan for secrets before posting. A GitHub 4xx that retrying cannot fix surfaces as a non-retryable
 * {@code GitHubRejected} failure; rate limits, 5xx and other transient errors stay retryable.
 */
@ActivityInterface
public interface GitHubActivities {

    /** The pull request {@link #publishPullRequest} opened or updated, and whether it is a draft now. */
    record PublishedPr(int number, boolean draft) {}

    /**
     * Open {@code claude:auto} issues in each allowlisted repo, plus open board issues in the READY status when the
     * account has a project, merged into one candidate per issue. Issues outside the allowlist are dropped.
     */
    List<Candidate> findCandidates(String account);

    /** NOT_OPTED_IN without {@code .wisp.yml}, then CAP_REACHED, then BLOCKED by open blockers, else ELIGIBLE. */
    Eligibility checkEligibility(Candidate c);

    /** Posts one {@code waiting-on} comment per blocker that does not already have one from this account. */
    void postWaitingOnOnce(IssueRef issue, String account, List<IssueRef> blockers);

    /** Posts {@code limit-reached} unless this account already did, then moves the issue to NEEDS_HUMAN. */
    void markCapReached(Candidate c);

    /** Updates the labels (LABEL) and the board card (PROJECT) for the given signals. */
    void setStatus(IssueRef issue, String account, Set<TriggerSignal> signals, WorkStatus status);

    /** Adds or removes {@code claude:paused}. */
    void setPaused(IssueRef issue, String account, boolean paused);

    /** The issue is open and has {@code claude:paused}; with PROJECT, its card is also still IN_PROGRESS. */
    boolean stillPaused(IssueRef issue, String account, Set<TriggerSignal> signals);

    List<IssueRef> openBlockers(IssueRef issue, String account);

    /** The parsed {@code .wisp.yml}, or null when the repo has none. */
    RepoConfig readRepoConfig(IssueRef issue, String account);

    /** The issue with comments from people who have write access only; the body is always kept. */
    IssueContext loadIssueContext(IssueRef issue, String account, String pauseSummary);

    /** Posts {@code marker} plus {@code text}. Throws a {@code SecretLeak} failure, posting nothing, on a secret. */
    void postComment(IssueRef issue, String account, Marker marker, String text);

    /**
     * Opens or updates the pull request for {@code ws.branch()}. The body gets {@code Closes #n}; the title gets
     * an {@code [In Progress] } prefix when {@code inProgress}. Throws a {@code SecretLeak} failure, sending
     * nothing, on a secret.
     */
    PublishedPr publishPullRequest(IssueRef issue, String account, Workspace ws, String title, String body,
                                   boolean inProgress);

    /** Fetches the current lifecycle and head commit of an open/merged/closed pull request. */
    PrState fetchPrState(IssueRef issue, String account, int prNumber);
}
