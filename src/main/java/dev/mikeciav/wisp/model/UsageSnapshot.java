package dev.mikeciav.wisp.model;

import java.time.Duration;
import java.time.Instant;

public record UsageSnapshot(
        double fiveHour,
        Instant fiveHourResetsAt,
        double sevenDay,
        Instant sevenDayResetsAt,
        boolean rejected,
        Instant observedAt) {

    public boolean over(double threshold) {
        return rejected || fiveHour >= threshold || sevenDay >= threshold;
    }

    /**
     * Latest known reset among windows over the threshold (both windows if rejected), or null when no reset
     * timestamp was reported (or not over the threshold).
     */
    public Instant knownResetsAt(double threshold) {
        Instant latest = null;
        if (rejected || fiveHour >= threshold) {
            latest = later(latest, fiveHourResetsAt);
        }
        if (rejected || sevenDay >= threshold) {
            latest = later(latest, sevenDayResetsAt);
        }
        return latest;
    }

    /**
     * Latest reset among windows over the threshold (both windows if rejected). When over the threshold but no
     * reset time is known, falls back to {@code observedAt + 30m}. Null only when not over the threshold.
     */
    public Instant resumeAt(double threshold) {
        Instant latest = knownResetsAt(threshold);
        if (latest == null && over(threshold)) {
            latest = observedAt.plus(Duration.ofMinutes(30));
        }
        return latest;
    }

    private static Instant later(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return b.isAfter(a) ? b : a;
    }
}
