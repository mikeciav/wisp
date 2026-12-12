package dev.mikeciav.wisp.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("wisp")
public record WispProperties(
        @DefaultValue("2m") Duration pollInterval,
        Map<String, AccountProperties> accounts,
        @DefaultValue Agent agent,
        @DefaultValue Retries retries,
        @DefaultValue Ntfy ntfy,
        @DefaultValue Paths paths) {

    public WispProperties {
        accounts = accounts == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(accounts));
    }

    public record Agent(
            @DefaultValue("2") int maxConcurrent,
            @DefaultValue("90m") Duration runTimeout,
            @DefaultValue("5m") Duration heartbeatTimeout,
            @DefaultValue("0.90") double usagePauseAt,
            @DefaultValue("true") boolean autoResume,
            @DefaultValue("setpriv") String sandbox, // "setpriv" | "none"
            @DefaultValue("claude") String claudeBinary) {
    }

    public record Retries(@DefaultValue("3") int maxHandbacks) {
    }

    public record Ntfy(@DefaultValue("http://ntfy") String baseUrl) {
    }

    public record Paths(
            @DefaultValue("/srv/wisp/repos") Path repos,
            @DefaultValue("/srv/wisp/work") Path work,
            @DefaultValue("/srv/wisp/agent-homes") Path agentHomes) {
    }
}
