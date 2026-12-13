package dev.mikeciav.wisp.workflow;

import static org.assertj.core.api.Assertions.assertThat;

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
        assertThat(options.getRetryOptions().getMaximumAttempts()).isEqualTo(2);
        assertThat(options.getRetryOptions().getDoNotRetry()).containsExactlyInAnyOrder("AgentTimedOut", "SecretLeak");
    }

    @Test
    void setupRunsOnceWithTheSameMargin() {
        ActivityOptions options = ActivityStubs.runSetupOptions(Duration.ofMinutes(90), Duration.ofMinutes(5));

        assertThat(options.getTaskQueue()).isEqualTo("wisp-agent");
        assertThat(options.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(95));
        assertThat(options.getRetryOptions().getMaximumAttempts()).isEqualTo(1);
    }

    @Test
    void gitHubRetriesFiveTimesExceptPermanentFailures() {
        ActivityOptions options = ActivityStubs.gitHubOptions();

        assertThat(options.getTaskQueue()).isNull();
        assertThat(options.getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(1));
        assertThat(options.getRetryOptions().getMaximumAttempts()).isEqualTo(5);
        assertThat(options.getRetryOptions().getDoNotRetry())
                .containsExactlyInAnyOrder("SecretLeak", "GitHubRejected", "InvalidRepoConfig");
    }

    @Test
    void gitAndSummaryOptions() {
        assertThat(ActivityStubs.gitOptions().getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(ActivityStubs.gitOptions().getRetryOptions().getMaximumAttempts()).isEqualTo(3);
        assertThat(ActivityStubs.summarizeOptions().getStartToCloseTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(ActivityStubs.summarizeOptions().getRetryOptions().getMaximumAttempts()).isEqualTo(1);
    }
}
