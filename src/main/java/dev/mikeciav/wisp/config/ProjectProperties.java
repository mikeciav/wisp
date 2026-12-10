package dev.mikeciav.wisp.config;

import dev.mikeciav.wisp.model.WorkStatus;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.boot.context.properties.bind.DefaultValue;

public record ProjectProperties(
        String owner,
        int number,
        @DefaultValue("Status") String statusField,
        Map<WorkStatus, String> statuses) {

    private static final Map<WorkStatus, String> DEFAULT_STATUSES = Map.of(
            WorkStatus.READY, "Ready for Claude",
            WorkStatus.IN_PROGRESS, "In progress",
            WorkStatus.IN_REVIEW, "In review",
            WorkStatus.NEEDS_HUMAN, "Needs human",
            WorkStatus.DONE, "Done");

    public ProjectProperties {
        if (statusField == null || statusField.isBlank()) {
            statusField = "Status";
        }
        Map<WorkStatus, String> merged = new EnumMap<>(WorkStatus.class);
        merged.putAll(DEFAULT_STATUSES);
        if (statuses != null) {
            merged.putAll(statuses);
        }
        statuses = Map.copyOf(merged);
    }

    public String nameFor(WorkStatus status) {
        return statuses.get(status);
    }
}
