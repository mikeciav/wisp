package dev.mikeciav.wisp.agent;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.model.UsageSnapshot;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class UsageTrackerTest {

    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    private final UsageTracker tracker = new UsageTracker();
    private final UsageActivitiesImpl gate = new UsageActivitiesImpl(tracker, Clock.fixed(NOW, ZoneOffset.UTC));

    private static UsageSnapshot snap(double five, Instant fiveReset, double seven, Instant sevenReset, boolean rej) {
        return new UsageSnapshot(five, fiveReset, seven, sevenReset, rej, NOW);
    }

    @Test
    void recordsAndReturnsLatestPerAccount() {
        var a = snap(0.1, null, 0.1, null, false);
        var b = snap(0.2, null, 0.2, null, false);
        tracker.record("a", a);
        tracker.record("a", b);
        assertThat(tracker.latest("a")).contains(b);
        assertThat(tracker.latest("other")).isEmpty();
    }

    @Test
    void gateOpenWithNoData() {
        assertThat(gate.usageGate("a", 0.90)).isNull();
    }

    @Test
    void gateOpenWhenUnderThreshold() {
        tracker.record("a", snap(0.5, NOW.plusSeconds(60), 0.5, NOW.plusSeconds(60), false));
        assertThat(gate.usageGate("a", 0.90)).isNull();
    }

    @Test
    void gateClosedUntilResetWhenOver() {
        Instant reset = NOW.plusSeconds(3600);
        tracker.record("a", snap(0.95, reset, 0.1, NOW.plusSeconds(99999), false));
        assertThat(gate.usageGate("a", 0.90)).isEqualTo(reset);
    }

    @Test
    void gateClosedWhenRejected() {
        Instant reset = NOW.plusSeconds(7200);
        tracker.record("a", snap(0.1, reset, 0.1, reset, true));
        assertThat(gate.usageGate("a", 0.90)).isEqualTo(reset);
    }

    @Test
    void gateOpenAfterResetPassed() {
        tracker.record("a", snap(0.95, NOW.minusSeconds(10), 0.1, null, false));
        assertThat(gate.usageGate("a", 0.90)).isNull();
    }

    @Test
    void gateIsPerAccount() {
        tracker.record("mike", snap(0.95, NOW.plusSeconds(3600), 0.1, null, false));
        assertThat(gate.usageGate("mike", 0.90)).isNotNull();
        assertThat(gate.usageGate("stacey", 0.90)).isNull();
    }

    @Test
    void overWithNullResetFallsBackToObservedPlus30m() {
        tracker.record("a", snap(0.95, null, 0.1, null, false));
        assertThat(gate.usageGate("a", 0.90)).isEqualTo(NOW.plus(java.time.Duration.ofMinutes(30)));
    }
}
