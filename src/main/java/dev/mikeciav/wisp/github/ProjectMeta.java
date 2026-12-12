package dev.mikeciav.wisp.github;

import java.util.Map;

/** A user-owned Projects v2 board: its Status field ID and the option IDs by name. */
public record ProjectMeta(String owner, int number, long statusFieldId, Map<String, String> optionIdsByName) {
    public ProjectMeta {
        optionIdsByName = Map.copyOf(optionIdsByName);
    }
}
