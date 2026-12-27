package dev.mikeciav.wisp.workflow;

import dev.mikeciav.wisp.agent.AgentActivities;
import dev.mikeciav.wisp.agent.AgentActivitiesImpl;
import dev.mikeciav.wisp.agent.UsageActivities;
import dev.mikeciav.wisp.git.GitActivities;
import dev.mikeciav.wisp.github.GitHubActivities;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
import dev.mikeciav.wisp.notify.NotifyActivities;
import dev.mikeciav.wisp.safety.SecretLeak;
import io.temporal.activity.ActivityCancellationType;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;
import java.time.Duration;

/**
 * Activity options for each interface, and stub factories that must be called from workflow code.
 *
 * <p>The agent and setup activities enforce their own run timeout and then spend up to about 50 seconds killing
 * and sweeping the process group. Temporal's start-to-close timeout is set {@link #AGENT_MARGIN} later, so the
 * activity's own {@code AgentTimedOut}/{@code SetupFailed} reason reaches the workflow instead of a bare
 * Temporal timeout.
 */
public final class ActivityStubs {

    /** Workflows, GitHub, git, usage and notify activities. */
    public static final String WORKFLOW_QUEUE = "wisp";
    /** Agent activities only, so the worker's concurrency cap limits agent runs and nothing else. */
    public static final String AGENT_QUEUE = "wisp-agent";

    /**
     * The failure type Temporal reports for an {@link IllegalArgumentException} thrown by an activity. The GitHub
     * gateway throws it for configuration that a retry can't fix, such as a board without the configured Status
     * field or option.
     */
    static final String MISCONFIGURED = IllegalArgumentException.class.getName();

    static final Duration AGENT_MARGIN = Duration.ofMinutes(5);
    /** The summary activity gives Claude 5 minutes; this leaves the same margin on top. */
    static final Duration SUMMARY_TIMEOUT = Duration.ofMinutes(10);

    private ActivityStubs() {}

    static ActivityOptions gitHubOptions() {
        return ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .setRetryOptions(retry(5, SecretLeak.TYPE, GitHubActivitiesImpl.GITHUB_REJECTED,
                        GitHubActivitiesImpl.INVALID_REPO_CONFIG, MISCONFIGURED))
                .build();
    }

    /**
     * For calls that must eventually land, such as the hand-back comment and status moves: a GitHub outage delays
     * them instead of leaving the issue "In progress" with nobody told. Retries for up to a day, backing off to
     * one attempt every 10 minutes.
     */
    static ActivityOptions patientGitHubOptions() {
        return ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .setScheduleToCloseTimeout(Duration.ofHours(24))
                .setRetryOptions(RetryOptions.newBuilder()
                        .setMaximumAttempts(0)
                        .setInitialInterval(Duration.ofSeconds(5))
                        .setBackoffCoefficient(2)
                        .setMaximumInterval(Duration.ofMinutes(10))
                        .setDoNotRetry(SecretLeak.TYPE, GitHubActivitiesImpl.GITHUB_REJECTED, MISCONFIGURED)
                        .build())
                .build();
    }

    /**
     * {@link #patientGitHubOptions} that, on cancel, wait for the call to finish. For adding
     * {@code claude:paused}: a hand-back after a cancel removes the label, and must not race a late add.
     */
    static ActivityOptions patientGitHubWaitOptions() {
        return ActivityOptions.newBuilder(patientGitHubOptions())
                .setCancellationType(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED)
                .build();
    }

    static ActivityOptions shortOptions() {
        return ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(1))
                .setRetryOptions(retry(5, SecretLeak.TYPE))
                .build();
    }

    static ActivityOptions gitOptions() {
        return ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofMinutes(10))
                .setRetryOptions(retry(3, SecretLeak.TYPE))
                .build();
    }

    /**
     * {@code runTimeout} MUST equal {@code wisp.agent.run-timeout}: the activity enforces that property itself,
     * and whoever builds the workflow input fills it from the same property. Retries are handled in the workflow
     * loop so a second attempt always starts from a freshly prepared worktree.
     */
    static ActivityOptions runAgentOptions(Duration runTimeout, Duration heartbeatTimeout) {
        return ActivityOptions.newBuilder()
                .setTaskQueue(AGENT_QUEUE)
                .setStartToCloseTimeout(runTimeout.plus(AGENT_MARGIN))
                .setHeartbeatTimeout(heartbeatTimeout)
                // On cancel, wait until the activity has killed the process, so nothing removes the worktree
                // while the agent still runs in it.
                .setCancellationType(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED)
                .setRetryOptions(retry(1))
                .build();
    }

    /** Same rule as {@link #runAgentOptions}: {@code runTimeout} MUST equal {@code wisp.agent.run-timeout}. */
    static ActivityOptions runSetupOptions(Duration runTimeout, Duration heartbeatTimeout) {
        return ActivityOptions.newBuilder()
                .setTaskQueue(AGENT_QUEUE)
                .setStartToCloseTimeout(runTimeout.plus(AGENT_MARGIN))
                .setHeartbeatTimeout(heartbeatTimeout)
                .setCancellationType(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED)
                .setRetryOptions(retry(2, AgentActivitiesImpl.SETUP_FAILED))
                .build();
    }

    /**
     * The summary resumes the Claude session in the worktree, so on cancel it waits until the activity has
     * killed {@code claude}, like {@link #runAgentOptions}; the heartbeat is what delivers the cancel.
     */
    static ActivityOptions summarizeOptions(Duration heartbeatTimeout) {
        return ActivityOptions.newBuilder()
                .setTaskQueue(AGENT_QUEUE)
                .setStartToCloseTimeout(SUMMARY_TIMEOUT)
                .setHeartbeatTimeout(heartbeatTimeout)
                .setCancellationType(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED)
                .setRetryOptions(retry(1))
                .build();
    }

    public static GitHubActivities gitHub() {
        return Workflow.newActivityStub(GitHubActivities.class, gitHubOptions());
    }

    /** See {@link #patientGitHubOptions}. */
    public static GitHubActivities patientGitHub() {
        return Workflow.newActivityStub(GitHubActivities.class, patientGitHubOptions());
    }

    /** See {@link #patientGitHubWaitOptions}. */
    public static GitHubActivities patientGitHubWaitingOnCancel() {
        return Workflow.newActivityStub(GitHubActivities.class, patientGitHubWaitOptions());
    }

    public static GitActivities git() {
        return Workflow.newActivityStub(GitActivities.class, gitOptions());
    }

    public static UsageActivities usage() {
        return Workflow.newActivityStub(UsageActivities.class, shortOptions());
    }

    public static NotifyActivities notifier() {
        return Workflow.newActivityStub(NotifyActivities.class, shortOptions());
    }

    public static AgentActivities runAgent(Duration runTimeout, Duration heartbeatTimeout) {
        return Workflow.newActivityStub(AgentActivities.class, runAgentOptions(runTimeout, heartbeatTimeout));
    }

    public static AgentActivities runSetup(Duration runTimeout, Duration heartbeatTimeout) {
        return Workflow.newActivityStub(AgentActivities.class, runSetupOptions(runTimeout, heartbeatTimeout));
    }

    public static AgentActivities summarize(Duration heartbeatTimeout) {
        return Workflow.newActivityStub(AgentActivities.class, summarizeOptions(heartbeatTimeout));
    }

    private static RetryOptions retry(int maxAttempts, String... nonRetryable) {
        return RetryOptions.newBuilder()
                .setMaximumAttempts(maxAttempts)
                .setDoNotRetry(nonRetryable)
                .build();
    }
}
