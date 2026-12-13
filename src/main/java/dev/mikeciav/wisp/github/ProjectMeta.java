package dev.mikeciav.wisp.github;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A user-owned Projects v2 board: its Status field ID and the option IDs by name, in board order. Status names
 * are matched case-insensitively, because the names on a real board rarely match the configured defaults in case.
 */
public record ProjectMeta(String owner, int number, long statusFieldId, Map<String, String> optionIdsByName) {
    public ProjectMeta {
        optionIdsByName = Collections.unmodifiableMap(new LinkedHashMap<>(optionIdsByName));
    }

    /** Whether two status names are the same option, ignoring case and surrounding whitespace. */
    public static boolean sameName(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }

    /** The first board option whose name matches {@code name}. */
    public Optional<String> boardName(String name) {
        return optionIdsByName.keySet().stream().filter(o -> sameName(o, name)).findFirst();
    }

    public Optional<String> optionId(String name) {
        return boardName(name).map(optionIdsByName::get);
    }
}
