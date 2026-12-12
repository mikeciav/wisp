package dev.mikeciav.wisp.agent;

import io.temporal.activity.ActivityInterface;
import java.time.Instant;

@ActivityInterface
public interface UsageActivities {

    /**
     * Null when it is fine to start a run. Otherwise the time to wait until: the latest snapshot is over the
     * threshold and its resume time is still in the future.
     */
    Instant usageGate(String account, double threshold);
}
