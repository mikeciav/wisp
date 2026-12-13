package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.agent.AgentActivities;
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
import dev.mikeciav.wisp.model.RepoConfig;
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

    private final GitHubActivities gitHub = ActivityStubs.gitHub();
    private final GitActivities git = ActivityStubs.git();
    private final UsageActivities usage = ActivityStubs.usage();
    private final NotifyActivities notifier = ActivityStubs.notifier();
    private final GitHubActivities patientGitHub = ActivityStubs.patientGitHub();

    private IssueWorkflowInput input;
    private IssueRef issue;
    private String account;
    private Workspace workspace;
    /** Set once the DONE path has pushed, so a later failure can say where the work is. */
    private String pushedBranch;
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
                SearchAttrs.PHASE.valueSet(SearchAttrs.CLAIMING));
        try {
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

            step = "checking usage";
            Instant resumeAt = usage.usageGate(account, input.usagePauseAt());
            if (resumeAt != null) {
                Duration wait = Duration.between(Instant.ofEpochMilli(Workflow.currentTimeMillis()), resumeAt);
                if (wait.isPositive()) {
                    Workflow.sleep(wait);
                }
            }

            phase(SearchAttrs.PREPARING);
            step = "preparing the workspace";
            workspace = git.prepareWorkspace(issue, account);
            if (config.setup() != null && !config.setup().isBlank()) {
                step = "running setup";
                ActivityStubs.runSetup(input.runTimeout(), input.heartbeatTimeout())
                        .runSetup(account, workspace.path(), config.setup());
            }

            step = "loading the issue";
            IssueContext context = gitHub.loadIssueContext(issue, account, null);
            String prompt = PromptBuilder.build(context, workspace);

            phase(SearchAttrs.RUNNING);
            step = "running the agent";
            AgentActivities agent = ActivityStubs.runAgent(input.runTimeout(), input.heartbeatTimeout());
            AgentOutcome outcome = agent.runAgent(
                    new AgentRequest(account, workspace.path(), prompt, input.usagePauseAt()));

            return switch (outcome.status()) {
                case DONE -> done(outcome);
                case BLOCKED -> blocked(outcome, context);
                // Pausing at the usage limit is not handled by this workflow yet; give the issue back instead.
                case PAUSED -> infraHandBack("What broke: running the agent\n\n"
                        + "The run stopped at the usage limit before the agent finished.");
            };
        } catch (ActivityFailure | CanceledFailure e) {
            if (cancelRequested()) {
                // The hand-back runs detached, so it still happens; the workflow then ends as cancelled.
                infraHandBack(CANCELLED);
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
        Workflow.newDetachedCancellationScope(() -> afterPrOpened(pr)).run();
        return IssueResult.PR_OPENED;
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
            log.warn("Could not send the '{}' notification for {}", title, issue, e);
        }
    }

    private void removeWorkspaceQuietly() {
        if (workspace == null) {
            return;
        }
        try {
            git.removeWorkspace(workspace);
        } catch (ActivityFailure e) {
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
