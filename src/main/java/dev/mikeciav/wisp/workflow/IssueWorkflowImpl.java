package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.agent.AgentActivities;
import dev.mikeciav.wisp.agent.AgentActivitiesImpl;
import dev.mikeciav.wisp.agent.PromptBuilder;
import dev.mikeciav.wisp.agent.UsageActivities;
import dev.mikeciav.wisp.git.GitActivities;
import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.github.GitHubActivities.PublishedPr;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
import dev.mikeciav.wisp.model.AgentOutcome;
import dev.mikeciav.wisp.model.AgentRequest;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.IssueResult;
import dev.mikeciav.wisp.model.IssueWorkflowInput;
import dev.mikeciav.wisp.model.PrLifecycle;
import dev.mikeciav.wisp.model.PrState;
import dev.mikeciav.wisp.model.RepoConfig;
import dev.mikeciav.wisp.model.ReviewLoopState;
import dev.mikeciav.wisp.model.WorkStatus;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.notify.NotifyActivities;
import dev.mikeciav.wisp.safety.Marker;
import dev.mikeciav.wisp.safety.MarkerType;
import dev.mikeciav.wisp.safety.SecretLeak;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.failure.TimeoutFailure;
import io.temporal.workflow.CancellationScope;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;

/**
 * Claims the issue, runs the agent and turns its outcome into a pull request or a hand-back. Every failure of an
 * outward step ends in a hand-back, so the issue never sits "In progress" with nobody told.
 */
public class IssueWorkflowImpl implements IssueWorkflow {

    private static final Logger log = Workflow.getLogger(IssueWorkflowImpl.class);

    static final String NO_CONFIG = "No .wisp.yml found.";
    static final String NEEDS_M3 = "This repo's .wisp.yml needs features that arrive in milestone 3 (secrets/compose).";
    static final String NO_CHANGES = "The agent reported done but made no changes.";
    static final String CANCELLED = "The run was cancelled.";
    /** How long after the usage reset a paused run resumes, so the reset has surely landed. */
    static final Duration RESUME_MARGIN = Duration.ofMinutes(2);
    /** A run that pauses more often than this in a row is handed back instead of pausing again. */
    static final int MAX_CONSECUTIVE_PAUSES = 5;
    /** At most two agent attempts per run cycle so a retry after a crash/reboot starts from a fresh worktree. */
    static final int MAX_AGENT_ATTEMPTS = 2;
    static final String TOO_MANY_PAUSES =
            "Paused " + (MAX_CONSECUTIVE_PAUSES + 1) + " times in a row at the usage limit.";
    /** The wait after the first pause whose run reported no reset time; it doubles with each pause after it. */
    static final Duration FALLBACK_WAIT = Duration.ofMinutes(30);
    static final Duration MAX_FALLBACK_WAIT = Duration.ofHours(4);
    /** How often the review loop checks an open PR for merge, close, or new feedback. */
    static final Duration REVIEW_POLL_INTERVAL = Duration.ofMinutes(2);
    /** Bounds history growth even before Temporal's own continue-as-new hint triggers. */
    static final int MAX_POLLS_BEFORE_CONTINUE = 200;

    private final GitHubActivities gitHub = ActivityStubs.gitHub();
    private final GitActivities git = ActivityStubs.git();
    private final UsageActivities usage = ActivityStubs.usage();
    private final NotifyActivities notifier = ActivityStubs.notifier();
    private final GitHubActivities patientGitHub = ActivityStubs.patientGitHub();
    private final GitHubActivities patientGitHubWaitingOnCancel = ActivityStubs.patientGitHubWaitingOnCancel();

    private IssueWorkflowInput input;
    private IssueRef issue;
    private String account;
    private Workspace workspace;
    /** Set once the branch has been pushed, so a later failure can say where the work is. */
    private String pushedBranch;
    /** Whether this run has labelled the issue {@code claude:paused} and not yet removed the label. */
    private boolean pausedLabel;
    /** True once the ready PR is open and the workflow is watching it in the review loop. */
    private boolean inReview;
    /** The step in progress, named for a human reading an infra hand-back. */
    private String step = "claiming the issue";

    @Override
    public IssueResult run(IssueWorkflowInput input) {
        this.input = input;
        Candidate candidate = input.candidate();
        this.issue = candidate.issue();
        this.account = candidate.account();
        Workflow.upsertTypedSearchAttributes(
                SearchAttrs.REPO.valueSet(issue.repoFullName()),
                SearchAttrs.ISSUE.valueSet((long) issue.number()),
                SearchAttrs.PHASE.valueSet(input.review() != null ? SearchAttrs.IN_REVIEW : SearchAttrs.CLAIMING));
        try {
            if (input.review() != null) {
                return reviewLoop(input.review());
            }
            gitHub.setStatus(issue, account, candidate.signals(), WorkStatus.IN_PROGRESS);

            step = "checking blockers";
            List<IssueRef> blockers = gitHub.openBlockers(issue, account);
            if (blockers != null && !blockers.isEmpty()) {
                return unclaim(blockers);
            }

            step = "reading .wisp.yml";
            RepoConfig config;
            try {
                config = gitHub.readRepoConfig(issue, account);
            } catch (ActivityFailure e) {
                if (hasType(e, GitHubActivitiesImpl.INVALID_REPO_CONFIG)) {
                    return infraHandBack("This repo's .wisp.yml couldn't be parsed.\n\n" + fenced(causeMessage(e)));
                }
                throw e;
            }
            if (config == null) {
                return infraHandBack(NO_CONFIG);
            }
            if (config.needsMilestone3()) {
                return infraHandBack(NEEDS_M3);
            }

            String pauseSummary = null;
            int pauses = 0;
            int agentAttempts = 0;
            while (true) {
                waitForUsage();

                phase(SearchAttrs.PREPARING);
                step = "preparing the workspace";
                workspace = git.prepareWorkspace(issue, account);
                if (config.setup() != null && !config.setup().isBlank()) {
                    step = "running setup";
                    ActivityStubs.runSetup(input.runTimeout(), input.heartbeatTimeout())
                            .runSetup(account, workspace.path(), config.setup());
                }

                step = "loading the issue";
                IssueContext context = gitHub.loadIssueContext(issue, account, pauseSummary);
                String prompt = PromptBuilder.build(context, workspace);

                phase(SearchAttrs.RUNNING);
                step = "running the agent";
                agentAttempts++;
                AgentActivities agent = ActivityStubs.runAgent(input.runTimeout(), input.heartbeatTimeout());
                AgentOutcome outcome;
                try {
                    outcome = agent.runAgent(
                            new AgentRequest(account, workspace.path(), prompt, input.usagePauseAt()));
                } catch (ActivityFailure e) {
                    if (!cancelRequested() && agentAttempts < MAX_AGENT_ATTEMPTS && isRetryableAgentFailure(e)) {
                        log.warn("Agent attempt {}/{} failed for {}; retrying with a fresh worktree: {}",
                                agentAttempts, MAX_AGENT_ATTEMPTS, issue, causeMessage(e));
                        continue;
                    }
                    throw e;
                }

                switch (outcome.status()) {
                    case DONE -> {
                        return done(outcome);
                    }
                    case BLOCKED -> {
                        return blocked(outcome, context);
                    }
                    case PAUSED -> {
                        pauses++;
                        if (pauses > MAX_CONSECUTIVE_PAUSES) {
                            cleanupRunLogQuietly(outcome.streamLogPath());
                            // Keep this run's work too; a failure here gets the usual hand-back for it.
                            step = "committing the paused work";
                            git.commitAll(workspace.path(), "WIP: paused at usage limit");
                            step = "pushing the paused work";
                            git.push(workspace, account);
                            pushedBranch = workspace.branch();
                            return infraHandBack(TOO_MANY_PAUSES + (pushedBranch == null ? ""
                                    : "\n\nThe work is on branch " + pushedBranch + "."));
                        }
                        Instant resetsAt = resetsAt(outcome, pauses);
                        pauseSummary = pause(outcome, resetsAt);
                        IssueResult ended = waitForReset(resetsAt);
                        if (ended != null) {
                            return ended;
                        }
                        agentAttempts = 0;
                    }
                }
            }
        } catch (ActivityFailure | CanceledFailure e) {
            if (inReview && (cancelRequested() || e instanceof CanceledFailure)) {
                // Clean up any local workspace without posting a hand-back or touching the open PR.
                Workflow.newDetachedCancellationScope(this::removeWorkspaceQuietly).run();
                throw canceledFailure(e);
            }
            if (cancelRequested()) {
                // The hand-back runs detached, so it still happens; the workflow then ends as cancelled.
                infraHandBack(pushedBranch == null ? CANCELLED
                        : CANCELLED + "\n\nThe work is on branch " + pushedBranch + ".");
                throw canceledFailure(e);
            }
            if (e instanceof CanceledFailure cancelled) {
                throw cancelled;
            }
            String branchLine = pushedBranch == null ? "" : "\n\nThe work is on branch " + pushedBranch + ".";
            List<String> leaked = leakedNames(e);
            if (leaked != null) {
                return infraHandBack(leakText(leaked) + branchLine);
            }
            return infraHandBack("What broke: " + step + "\n\n" + fenced(causeMessage((ActivityFailure) e))
                    + branchLine);
        }
    }

    /** Sleeps until the usage gate says the account has headroom again. */
    private void waitForUsage() {
        step = "checking usage";
        Instant resumeAt = usage.usageGate(account, input.usagePauseAt());
        if (resumeAt != null) {
            sleepUntil(resumeAt);
        }
    }

    private static void sleepUntil(Instant when) {
        Duration wait = Duration.between(Instant.ofEpochMilli(Workflow.currentTimeMillis()), when);
        if (wait.isPositive()) {
            Workflow.sleep(wait);
        }
    }

    /**
     * When the usage window resets. When the run didn't say, a guess from now that doubles with each pause in this
     * workflow: 30m, 1h, 2h, then 4h at most.
     */
    private static Instant resetsAt(AgentOutcome outcome, int pauses) {
        if (outcome.resumeAt() != null) {
            return outcome.resumeAt();
        }
        return Instant.ofEpochMilli(Workflow.currentTimeMillis()).plus(fallbackWait(pauses));
    }

    /** {@link #FALLBACK_WAIT} doubled for each pause after the first, capped at {@link #MAX_FALLBACK_WAIT}. */
    static Duration fallbackWait(int pauses) {
        Duration wait = FALLBACK_WAIT;
        for (int i = 1; i < pauses && wait.compareTo(MAX_FALLBACK_WAIT) < 0; i++) {
            wait = wait.multipliedBy(2);
        }
        return wait.compareTo(MAX_FALLBACK_WAIT) < 0 ? wait : MAX_FALLBACK_WAIT;
    }

    /**
     * Saves the paused run: summarizes it, pushes the work as a WIP commit, tells the issue where it is and when
     * the run resumes, labels it {@code claude:paused} and frees the workspace. Returns the summary for the next
     * run's prompt. A pause never counts as a hand-back.
     */
    private String pause(AgentOutcome outcome, Instant resetsAt) {
        phase(SearchAttrs.PAUSING);
        step = "summarizing the paused run";
        String summary = ActivityStubs.summarize(input.heartbeatTimeout()).summarizeProgress(account,
                workspace.path(), outcome.sessionId(), outcome.streamLogPath());

        step = "committing the paused work";
        git.commitAll(workspace.path(), "WIP: paused at usage limit");
        step = "pushing the paused work";
        git.push(workspace, account);
        pushedBranch = workspace.branch();

        step = "posting the pause comment";
        Marker marker = new Marker(MarkerType.PAUSED, Map.of("resets", resetsAt.toString()));
        String resume = input.autoResume()
                ? "The usage limit resets at " + resetsAt + ". Wisp expects to resume at "
                        + resetsAt.plus(RESUME_MARGIN) + "."
                : "The usage limit resets at " + resetsAt + ". Auto-resume is off, so re-trigger the issue to "
                        + "continue.";
        String footer = "Work so far: " + branchUrl() + "\n\n" + resume;
        try {
            patientGitHub.postComment(issue, account, marker,
                    "Paused at the usage limit.\n\n" + orDefault(summary, "(no summary)") + "\n\n" + footer);
        } catch (ActivityFailure e) {
            List<String> leaked = leakedNames(e);
            if (leaked == null) {
                throw e;
            }
            // The summary may be what leaked, so none of it is posted.
            patientGitHub.postComment(issue, account, marker,
                    "Paused at the usage limit.\n\n" + leakText(leaked) + "\n\n" + footer);
            summary = null;
        }

        step = "labelling the issue paused";
        pausedLabel = true;
        // Waits out a cancel, so the hand-back's label removal can't be overtaken by a late add.
        patientGitHubWaitingOnCancel.setPaused(issue, account, true);
        notifyQuietly("Paused at usage limit", issue.repoFullName() + "#" + issue.number() + " paused until "
                + resetsAt + ".", issueUrl());
        removeWorkspaceQuietly();
        return summary;
    }

    /**
     * With auto-resume, sleeps until just after the reset, then resumes only when nobody has touched the pause.
     * Returns the workflow's result when it ends here, or null to run the agent again.
     */
    private IssueResult waitForReset(Instant resetsAt) {
        phase(SearchAttrs.PAUSED);
        if (!input.autoResume()) {
            return IssueResult.PAUSED_WAITING_FOR_HUMAN;
        }
        step = "waiting for the usage limit to reset";
        sleepUntil(resetsAt.plus(RESUME_MARGIN));

        step = "checking the pause";
        if (!patientGitHub.stillPaused(issue, account, input.candidate().signals())) {
            // A human took over: the label, card and branch are theirs now.
            pausedLabel = false;
            return IssueResult.HUMAN_TOOK_OVER;
        }
        step = "resuming";
        patientGitHub.setPaused(issue, account, false);
        pausedLabel = false;
        notifyQuietly("Resuming", issue.repoFullName() + "#" + issue.number() + " is running again.", issueUrl());
        return null;
    }

    private static boolean cancelRequested() {
        return CancellationScope.current().isCancelRequested();
    }

    /** The CanceledFailure in the chain, so the workflow ends as cancelled rather than failed. */
    private static CanceledFailure canceledFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CanceledFailure cancelled) {
                return cancelled;
            }
        }
        return new CanceledFailure(CANCELLED);
    }

    private IssueResult unclaim(List<IssueRef> blockers) {
        step = "un-claiming the issue";
        gitHub.setStatus(issue, account, input.candidate().signals(), WorkStatus.READY);
        gitHub.postWaitingOnOnce(issue, account, blockers);
        phase(SearchAttrs.UNCLAIMED);
        return IssueResult.UNCLAIMED;
    }

    private IssueResult done(AgentOutcome outcome) {
        step = "committing the changes";
        boolean committed = git.commitAll(workspace.path(), orDefault(outcome.commitMessage(),
                "Work on #" + issue.number()));
        if (!committed && !git.hasCommitsAhead(workspace)) {
            return agentHandBack(NO_CHANGES);
        }
        step = "pushing the branch";
        git.push(workspace, account);
        pushedBranch = workspace.branch();
        step = "opening the pull request";
        // On a continued branch this updates the hand-back draft and marks it ready, so the issue keeps one PR.
        PublishedPr pr = gitHub.publishPullRequest(issue, account, workspace,
                orDefault(outcome.prTitle(), "Resolve #" + issue.number()), outcome.summary(), false);
        // The work is done once the PR is open, so nothing after this point hands the issue back, and the rest
        // runs detached so a cancellation can't strand the issue between "PR open" and "In review".
        String branch = workspace.branch();
        Workflow.newDetachedCancellationScope(() -> afterPrOpened(pr)).run();
        inReview = true;
        if (cancelRequested()) {
            throw new CanceledFailure(CANCELLED);
        }
        return reviewLoop(new ReviewLoopState(pr.number(), branch, Set.of(), null));
    }

    private IssueResult reviewLoop(ReviewLoopState state) {
        inReview = true;
        phase(SearchAttrs.IN_REVIEW);
        int polls = 0;
        while (true) {
            if (cancelRequested()) {
                throw new CanceledFailure(CANCELLED);
            }
            if (polls > 0 && shouldContinueAsNew(polls)) {
                Workflow.continueAsNew(input.withReview(state));
                return null;
            }
            step = "waiting for PR updates";
            Workflow.sleep(REVIEW_POLL_INTERVAL);
            polls++;

            step = "checking pull request #" + state.prNumber();
            PrState pr;
            try {
                pr = gitHub.fetchPrState(issue, account, state.prNumber());
            } catch (ActivityFailure e) {
                if (cancelRequested() || isPermanentPrFetchFailure(e)) {
                    throw e;
                }
                log.warn("Could not fetch state for {} PR #{}: {}", issue, state.prNumber(), causeMessage(e));
                continue;
            }
            if (pr.lifecycle() == PrLifecycle.MERGED || pr.lifecycle() == PrLifecycle.CLOSED) {
                Workflow.newDetachedCancellationScope(() -> finishReview(state)).run();
                return pr.lifecycle() == PrLifecycle.MERGED ? IssueResult.PR_MERGED : IssueResult.PR_CLOSED;
            }
        }
    }

    private static boolean isPermanentPrFetchFailure(ActivityFailure e) {
        return hasType(e, GitHubActivitiesImpl.GITHUB_REJECTED) || hasType(e, ActivityStubs.MISCONFIGURED);
    }

    private void finishReview(ReviewLoopState state) {
        phase(SearchAttrs.DONE);
        try {
            patientGitHub.setStatus(issue, account, input.candidate().signals(), WorkStatus.DONE);
        } catch (ActivityFailure e) {
            log.error("Could not move {} to Done after PR #{} closed: {}", issue, state.prNumber(), causeMessage(e));
        }
        try {
            git.deleteBranch(issue, state.branch(), account);
        } catch (ActivityFailure e) {
            log.warn("Could not delete branch {} for {}: {}", state.branch(), issue, causeMessage(e));
        }
        workspace = null;
    }

    private static boolean shouldContinueAsNew(int polls) {
        return polls >= MAX_POLLS_BEFORE_CONTINUE || Workflow.getInfo().isContinueAsNewSuggested();
    }

    private void afterPrOpened(PublishedPr pr) {
        phase(SearchAttrs.IN_REVIEW);
        try {
            patientGitHub.setStatus(issue, account, input.candidate().signals(), WorkStatus.IN_REVIEW);
        } catch (ActivityFailure e) {
            log.error("PR #{} is open, but {} could not be moved to In review: {}", pr.number(), issue,
                    causeMessage(e));
        }
        notifyQuietly("PR opened", issue.repoFullName() + "#" + issue.number() + ": PR #" + pr.number()
                + " is ready for review.", prUrl(pr.number()));
        removeWorkspaceQuietly();
    }

    /**
     * Publishing the work so far is best-effort: whatever fails, the agent's explanation is still posted, with a
     * line saying what happened to the work instead of the PR link.
     */
    private IssueResult blocked(AgentOutcome outcome, IssueContext context) {
        String handback = orDefault(outcome.handback(), "The agent stopped without explaining what's in its way.");
        String workLine = null;
        boolean pushed = false;
        try {
            step = "committing the work so far";
            git.commitAll(workspace.path(), orDefault(outcome.commitMessage(),
                    "WIP on #" + issue.number() + ": waiting on a human"));
            if (git.hasCommitsAhead(workspace)) {
                step = "pushing the work so far";
                git.push(workspace, account);
                pushed = true;
                step = "opening the draft pull request";
                PublishedPr pr = gitHub.publishPullRequest(issue, account, workspace, context.title(), handback,
                        true);
                workLine = "Work so far is in " + (pr.draft() ? "draft PR #" : "PR #") + pr.number() + ".";
            }
        } catch (ActivityFailure e) {
            if (cancelRequested()) {
                throw e;
            }
            String branchLine = pushed ? " It's on branch " + workspace.branch() + "." : "";
            List<String> leaked = leakedNames(e);
            if (leaked != null) {
                // The hand-back text may be what leaked, so none of it is posted.
                return agentHandBack(leakText(leaked) + (pushed ? "\n\n" + branchLine.strip() : ""));
            }
            workLine = "Couldn't publish the work so far: " + sentence(causeMessage(e)) + branchLine;
        }
        return agentHandBack(workLine == null ? handback : handback + "\n\n" + workLine);
    }

    private IssueResult agentHandBack(String text) {
        Marker marker = new Marker(MarkerType.HANDBACK,
                Map.of("attempt", Integer.toString(input.priorHandbacks() + 1)));
        return handBack(marker, text);
    }

    /** Never opens or touches a pull request: the agent didn't decide anything. */
    private IssueResult infraHandBack(String text) {
        return handBack(new Marker(MarkerType.INFRA_FAILURE, Map.of()), text);
    }

    /**
     * Runs detached, so a cancellation can't interrupt it halfway. The comment and the status move use the patient
     * stub, so a GitHub outage delays them rather than dropping them. Each step is still attempted when an earlier
     * one ultimately fails, so the issue lands in NEEDS_HUMAN even when the comment can't be posted. A comment
     * rejected for a secret is replaced with the generic secret-leak text.
     */
    private IssueResult handBack(Marker marker, String text) {
        Workflow.newDetachedCancellationScope(() -> {
            phase(SearchAttrs.HANDED_BACK);
            if (pausedLabel) {
                try {
                    patientGitHub.setPaused(issue, account, false);
                    pausedLabel = false;
                } catch (ActivityFailure e) {
                    log.error("Could not remove claude:paused from {}: {}", issue, causeMessage(e));
                }
            }
            try {
                patientGitHub.postComment(issue, account, marker, text);
            } catch (ActivityFailure e) {
                List<String> leaked = leakedNames(e);
                if (leaked != null) {
                    try {
                        patientGitHub.postComment(issue, account, marker, leakText(leaked));
                    } catch (ActivityFailure again) {
                        log.error("Could not post the hand-back comment on {}: {}", issue, causeMessage(again));
                    }
                } else {
                    log.error("Could not post the hand-back comment on {}: {}", issue, causeMessage(e));
                }
            }
            // Notify before the status move, so a human hears about it even while the move is still retrying.
            notifyQuietly("Handed back", issue.repoFullName() + "#" + issue.number() + " needs a human.",
                    issueUrl());
            try {
                patientGitHub.setStatus(issue, account, input.candidate().signals(), WorkStatus.NEEDS_HUMAN);
            } catch (ActivityFailure e) {
                log.error("Could not move {} to needs-human: {}", issue, causeMessage(e));
            }
            removeWorkspaceQuietly();
        }).run();
        return IssueResult.HANDED_BACK;
    }

    private void notifyQuietly(String title, String message, String url) {
        try {
            notifier.notify(account, title, message, url);
        } catch (ActivityFailure e) {
            if (cancelRequested()) {
                // Cancelled mid-step: stop here and let the hand-back run.
                throw e;
            }
            log.warn("Could not send the '{}' notification for {}", title, issue, e);
        }
    }

    private void cleanupRunLogQuietly(String streamLogPath) {
        if (streamLogPath == null || streamLogPath.isBlank()) {
            return;
        }
        try {
            ActivityStubs.summarize(input.heartbeatTimeout()).cleanupRunLog(streamLogPath);
        } catch (ActivityFailure e) {
            if (cancelRequested()) {
                throw e;
            }
            log.warn("Could not clean up stream log for {}", issue, e);
        }
    }

    private void removeWorkspaceQuietly() {
        if (workspace == null) {
            return;
        }
        try {
            git.removeWorkspace(workspace);
        } catch (ActivityFailure e) {
            if (cancelRequested()) {
                // The hand-back's own detached removal takes care of it.
                throw e;
            }
            log.warn("Could not remove the workspace for {}", issue, e);
        }
        workspace = null;
    }

    private void phase(String phase) {
        Workflow.upsertTypedSearchAttributes(SearchAttrs.PHASE.valueSet(phase));
    }

    private String issueUrl() {
        return "https://github.com/" + issue.repoFullName() + "/issues/" + issue.number();
    }

    private String branchUrl() {
        return "https://github.com/" + issue.repoFullName() + "/tree/" + workspace.branch();
    }

    private String prUrl(int number) {
        return "https://github.com/" + issue.repoFullName() + "/pull/" + number;
    }

    static String leakText(List<String> names) {
        return "Blocked: outgoing text contained " + String.join(", ", names) + ". That text was not posted.";
    }

    /** The secret names when a SecretLeak failure is anywhere in the chain, else null. */
    static List<String> leakedNames(Throwable e) {
        ApplicationFailure leak = findType(e, SecretLeak.TYPE);
        if (leak == null) {
            return null;
        }
        try {
            List<?> names = leak.getDetails().get(0, List.class);
            if (names != null && !names.isEmpty()) {
                return names.stream().map(String::valueOf).toList();
            }
        } catch (RuntimeException ignored) {
            // Fall back to the message, which lists the same names.
        }
        String message = leak.getOriginalMessage();
        int colon = message == null ? -1 : message.indexOf(':');
        return List.of(colon < 0 ? "a secret" : message.substring(colon + 1).strip());
    }

    private static boolean isRetryableAgentFailure(ActivityFailure e) {
        return leakedNames(e) == null && !hasType(e, AgentActivitiesImpl.AGENT_TIMED_OUT);
    }

    private static boolean hasType(Throwable e, String type) {
        return findType(e, type) != null;
    }

    private static ApplicationFailure findType(Throwable e, String type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ApplicationFailure af && type.equals(af.getType())) {
                return af;
            }
        }
        return null;
    }

    /** The message of what failed inside the activity, or {@code (no details)} when there is none. */
    static String causeMessage(ActivityFailure e) {
        String message = rawCauseMessage(e);
        return message == null || message.isBlank() ? "(no details)" : message;
    }

    /** The activity's own failure text, or what timed out. */
    private static String rawCauseMessage(ActivityFailure e) {
        Throwable cause = e.getCause();
        if (cause instanceof ApplicationFailure af) {
            return af.getOriginalMessage();
        }
        if (cause instanceof TimeoutFailure tf) {
            String detail = tf.getCause() instanceof ApplicationFailure af ? ": " + af.getOriginalMessage() : "";
            return "Timed out (" + tf.getTimeoutType() + ")" + detail;
        }
        return cause == null ? e.getMessage() : cause.getMessage();
    }

    /** A Markdown code block whose fence is longer than any backtick run in the text. */
    static String fenced(String text) {
        String body = text == null ? "" : text.strip();
        int longest = 0;
        int run = 0;
        for (int i = 0; i < body.length(); i++) {
            run = body.charAt(i) == '`' ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        String fence = "`".repeat(Math.max(3, longest + 1));
        return fence + "\n" + body + "\n" + fence;
    }

    /** The text as one sentence: stripped, ending in a period. */
    private static String sentence(String text) {
        String s = text == null || text.isBlank() ? "unknown error" : text.strip();
        return s.endsWith(".") ? s : s + ".";
    }

    private static String orDefault(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }
}
