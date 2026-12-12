package dev.mikeciav.wisp.safety;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class Markers {

    private static final Pattern LINE = Pattern.compile("<!-- wisp:([a-z-]+)((?: [^\\s=]+=\\S+)*) -->");

    private Markers() {}

    public static String render(Marker marker) {
        // sorted for deterministic output
        String attrs = new TreeMap<>(marker.attrs()).entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(" "));
        return "<!-- wisp:" + marker.type().wireName() + (attrs.isEmpty() ? "" : " " + attrs) + " -->";
    }

    public static String withMarker(Marker marker, String text) {
        return render(marker) + "\n" + text;
    }

    /** Reads the first line only. */
    public static Optional<Marker> parse(String body) {
        if (body == null) {
            return Optional.empty();
        }
        int nl = body.indexOf('\n');
        String first = (nl < 0 ? body : body.substring(0, nl)).strip();
        Matcher m = LINE.matcher(first);
        if (!m.matches()) {
            return Optional.empty();
        }
        MarkerType type = MarkerType.fromWireName(m.group(1));
        if (type == null) {
            return Optional.empty();
        }
        Map<String, String> attrs = new LinkedHashMap<>();
        String rest = m.group(2).strip();
        if (!rest.isEmpty()) {
            for (String pair : rest.split(" ")) {
                int eq = pair.indexOf('=');
                attrs.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        try {
            return Optional.of(new Marker(type, attrs));
        } catch (IllegalArgumentException e) {
            return Optional.empty(); // untrusted text with an invalid attribute is not one of our markers
        }
    }
}
