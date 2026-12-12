package dev.mikeciav.wisp.agent;

import dev.mikeciav.wisp.model.UsageSnapshot;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** Remembers the latest usage snapshot seen per account (in memory). */
@Component
public class UsageTracker {

    private final Map<String, UsageSnapshot> latest = new ConcurrentHashMap<>();

    public void record(String account, UsageSnapshot s) {
        latest.put(account, s);
    }

    public Optional<UsageSnapshot> latest(String account) {
        return Optional.ofNullable(latest.get(account));
    }
}
