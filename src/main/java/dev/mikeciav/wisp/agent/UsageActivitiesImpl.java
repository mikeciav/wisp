package dev.mikeciav.wisp.agent;

import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class UsageActivitiesImpl implements UsageActivities {

    private final UsageTracker tracker;
    private final Clock clock;

    @Autowired
    public UsageActivitiesImpl(UsageTracker tracker) {
        this(tracker, Clock.systemUTC());
    }

    UsageActivitiesImpl(UsageTracker tracker, Clock clock) {
        this.tracker = tracker;
        this.clock = clock;
    }

    @Override
    public Instant usageGate(String account, double threshold) {
        return tracker.latest(account)
                .filter(s -> s.over(threshold))
                .map(s -> s.resumeAt(threshold))
                .filter(r -> r != null && r.isAfter(clock.instant()))
                .orElse(null);
    }
}
