package dev.mikeciav.wisp.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class UsageSnapshotTest {

    private static final Instant FIVE = Instant.parse("2026-12-09T15:00:00Z");
    private static final Instant SEVEN = Instant.parse("2026-12-12T00:00:00Z");

    @Test
    void onlySevenDayOverResumesAtSevenDayReset() {
        var s = new UsageSnapshot(0.5, FIVE, 0.93, SEVEN, false, Instant.now());
        assertThat(s.over(0.9)).isTrue();
        assertThat(s.resumeAt(0.9)).isEqualTo(SEVEN);
    }

    @Test
    void rejectedIsOverRegardless() {
        var s = new UsageSnapshot(0.1, FIVE, 0.1, SEVEN, true, Instant.now());
        assertThat(s.over(0.9)).isTrue();
        assertThat(s.resumeAt(0.9)).isEqualTo(SEVEN);
    }

    @Test
    void rejectedWithNoResetTimesFallsBackToThirtyMinutesAfterObservation() {
        Instant observed = Instant.parse("2026-12-09T10:00:00Z");
        var s = new UsageSnapshot(0.1, null, 0.1, null, true, observed);
        assertThat(s.over(0.9)).isTrue();
        assertThat(s.knownResetsAt(0.9)).isNull();
        assertThat(s.resumeAt(0.9)).isEqualTo(observed.plus(Duration.ofMinutes(30)));
    }

    @Test
    void notOverHasNoResumeTime() {
        var s = new UsageSnapshot(0.1, FIVE, 0.1, SEVEN, false, Instant.now());
        assertThat(s.resumeAt(0.9)).isNull();
    }
}
