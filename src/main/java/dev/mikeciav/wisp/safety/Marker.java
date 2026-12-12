package dev.mikeciav.wisp.safety;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Attribute keys and values must be non-empty, contain no whitespace and no {@code --} (which would end the
 * HTML comment); keys also cannot contain {@code =}.
 */
public record Marker(MarkerType type, Map<String, String> attrs) {

    private static final Pattern WHITESPACE = Pattern.compile("\\s");

    public Marker {
        Objects.requireNonNull(type, "type");
        Map<String, String> copy = new LinkedHashMap<>();
        if (attrs != null) {
            int index = 0;
            for (Map.Entry<String, String> e : attrs.entrySet()) {
                index++;
                requireValid("key", e.getKey(), index, true);
                requireValid("value", e.getValue(), index, false);
                copy.put(e.getKey(), e.getValue());
            }
        }
        attrs = Map.copyOf(copy);
    }

    /** Messages name the problem and the attribute position only, never the rejected text. */
    private static void requireValid(String what, String s, int index, boolean isKey) {
        String where = "Marker attribute " + what + " #" + index;
        if (s == null || s.isEmpty()) {
            throw new IllegalArgumentException(where + " is empty");
        }
        if (WHITESPACE.matcher(s).find()) {
            throw new IllegalArgumentException(where + " contains whitespace");
        }
        if (s.contains("--")) {
            throw new IllegalArgumentException(where + " contains '--'");
        }
        if (isKey && s.contains("=")) {
            throw new IllegalArgumentException(where + " contains '='");
        }
    }
}
