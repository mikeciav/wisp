package dev.mikeciav.wisp.model;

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

    /** Latest reset among windows over the threshold (both windows if rejected); null if none apply. */
    public Instant resumeAt(double threshold) {
        Instant latest = null;
        if (rejected || fiveHour >= threshold) {
            latest = later(latest, fiveHourResetsAt);
        }
        if (rejected || sevenDay >= threshold) {
            latest = later(latest, sevenDayResetsAt);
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
