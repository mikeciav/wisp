package dev.mikeciav.wisp.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("wisp")
public record WispProperties(
        @DefaultValue("2m") Duration pollInterval,
        Map<String, AccountProperties> accounts,
        @DefaultValue Agent agent,
        @DefaultValue Retries retries,
        @DefaultValue Ntfy ntfy,
        @DefaultValue Paths paths,
        @DefaultValue Filter filter) {

    @ConstructorBinding
    public WispProperties {
        accounts = accounts == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(accounts));
        filter = filter == null ? Filter.NONE : filter;
    }

    public WispProperties(Duration pollInterval, Map<String, AccountProperties> accounts, Agent agent,
                          Retries retries, Ntfy ntfy, Paths paths) {
        this(pollInterval, accounts, agent, retries, ntfy, paths, Filter.NONE);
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

    public record Filter(
            @DefaultValue("") String requiredLabel,
            List<String> excludedLabels) {

        public static final Filter NONE = new Filter("", List.of());

        public Filter {
            requiredLabel = requiredLabel == null ? "" : requiredLabel.strip();
            List<String> cleaned = excludedLabels == null
                    ? List.of()
                    : excludedLabels.stream()
                            .filter(s -> s != null && !s.isBlank())
                            .map(String::strip)
                            .toList();
            excludedLabels = List.copyOf(cleaned);
            if (!requiredLabel.isEmpty()) {
                for (String excluded : excludedLabels) {
                    if (excluded.equalsIgnoreCase(requiredLabel)) {
                        throw new IllegalArgumentException(
                                "wisp.filter.required-label '" + requiredLabel
                                        + "' cannot also appear in wisp.filter.excluded-labels");
                    }
                }
            }
        }

        public boolean isActive() {
            return !requiredLabel.isEmpty() || !excludedLabels.isEmpty();
        }

        public boolean matches(Set<String> issueLabels) {
            if (!isActive()) {
                return true;
            }
            Set<String> labels = issueLabels == null ? Set.of() : issueLabels;
            if (!requiredLabel.isEmpty() && labels.stream().noneMatch(l -> l.equalsIgnoreCase(requiredLabel))) {
                return false;
            }
            for (String excluded : excludedLabels) {
                if (labels.stream().anyMatch(l -> l.equalsIgnoreCase(excluded))) {
                    return false;
                }
            }
            return true;
        }
    }
}
