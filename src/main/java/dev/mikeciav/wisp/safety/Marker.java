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
            attrs.forEach((k, v) -> {
                requireValid("key", k, true);
                requireValid("value", v, false);
                copy.put(k, v);
            });
        }
        attrs = Map.copyOf(copy);
    }

    private static void requireValid(String what, String s, boolean isKey) {
        if (s == null || s.isEmpty()) {
            throw new IllegalArgumentException("Marker attribute " + what + " must not be empty");
        }
        if (WHITESPACE.matcher(s).find() || s.contains("--") || (isKey && s.contains("="))) {
            throw new IllegalArgumentException(
                    "Marker attribute " + what + " contains a forbidden character sequence: " + s);
        }
    }
}
