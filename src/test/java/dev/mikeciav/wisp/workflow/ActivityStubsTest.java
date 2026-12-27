package dev.mikeciav.wisp.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.git.GitCli;
import io.temporal.activity.ActivityCancellationType;
import io.temporal.activity.ActivityOptions;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class ActivityStubsTest {

    @Test
    void agentRunGetsFiveMinutesMoreThanTheRunTimeout() {
        ActivityOptions options = ActivityStubs.runAgentOptions(Duration.ofMinutes(90), Duration.ofMinutes(5));

        assertThat(options.getTaskQueue()).isEqualTo("wisp-agent");
        assertThat(options.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(95));
        assertThat(options.getHeartbeatTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(options.getRetryOptions().getMaximumAttempts()).isEqualTo(1);
        assertThat(options.getCancellationType()).isEqualTo(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED);
    }

    @Test
    void setupRetriesIoFailureButNotSetupFailed() {
        ActivityOptions options = ActivityStubs.runSetupOptions(Duration.ofMinutes(90), Duration.ofMinutes(5));

        assertThat(options.getTaskQueue()).isEqualTo("wisp-agent");
        assertThat(options.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(95));
        assertThat(options.getRetryOptions().getMaximumAttempts()).isEqualTo(2);
        assertThat(options.getRetryOptions().getDoNotRetry()).containsExactly("SetupFailed");
        assertThat(options.getCancellationType()).isEqualTo(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED);
    }

    @Test
    void gitHubRetriesFiveTimesExceptPermanentFailures() {
        ActivityOptions options = ActivityStubs.gitHubOptions();

        assertThat(options.getTaskQueue()).isNull();
        assertThat(options.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(1));
        assertThat(options.getRetryOptions().getMaximumAttempts()).isEqualTo(5);
        assertThat(options.getRetryOptions().getDoNotRetry())
                .containsExactlyInAnyOrder("SecretLeak", "GitHubRejected", "InvalidRepoConfig",
                        "java.lang.IllegalArgumentException");
    }

    @Test
    void patientGitHubRetriesForADayWithCappedBackoff() {
        ActivityOptions options = ActivityStubs.patientGitHubOptions();

        assertThat(options.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(1));
        assertThat(options.getScheduleToCloseTimeout()).isEqualTo(Duration.ofHours(24));
        assertThat(options.getRetryOptions().getMaximumAttempts()).isZero();
        assertThat(options.getRetryOptions().getInitialInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(options.getRetryOptions().getBackoffCoefficient()).isEqualTo(2.0);
        assertThat(options.getRetryOptions().getMaximumInterval()).isEqualTo(Duration.ofMinutes(10));
        assertThat(options.getRetryOptions().getDoNotRetry())
                .containsExactlyInAnyOrder("SecretLeak", "GitHubRejected", "java.lang.IllegalArgumentException");
    }

    @Test
    void gitAndSummaryOptions() {
        Duration gitStartToClose = ActivityStubs.gitOptions().getStartToCloseTimeout();
        assertThat(gitStartToClose).isEqualTo(Duration.ofMinutes(10));
        assertThat(Duration.ofMinutes(GitCli.TIMEOUT_MINUTES)).isLessThan(gitStartToClose);
        assertThat(ActivityStubs.gitOptions().getRetryOptions().getMaximumAttempts()).isEqualTo(3);
        ActivityOptions summary = ActivityStubs.summarizeOptions(Duration.ofMinutes(2));
        assertThat(summary.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(summary.getRetryOptions().getMaximumAttempts()).isEqualTo(1);
        assertThat(summary.getHeartbeatTimeout()).isEqualTo(Duration.ofMinutes(2));
        assertThat(summary.getCancellationType()).isEqualTo(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED);
        assertThat(summary.getTaskQueue()).isEqualTo(ActivityStubs.AGENT_QUEUE);
    }

    @Test
    void patientWaitOptionsArePatientAndWaitOnCancel() {
        ActivityOptions patient = ActivityStubs.patientGitHubOptions();
        ActivityOptions waiting = ActivityStubs.patientGitHubWaitOptions();
        assertThat(waiting.getCancellationType()).isEqualTo(ActivityCancellationType.WAIT_CANCELLATION_COMPLETED);
        assertThat(waiting.getRetryOptions()).isEqualTo(patient.getRetryOptions());
        assertThat(waiting.getScheduleToCloseTimeout()).isEqualTo(patient.getScheduleToCloseTimeout());
        assertThat(waiting.getStartToCloseTimeout()).isEqualTo(patient.getStartToCloseTimeout());
    }
}
