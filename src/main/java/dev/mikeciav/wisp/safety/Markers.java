package dev.mikeciav.wisp.safety;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class Markers {

    private static final Pattern LINE = Pattern.compile("<!-- wisp:([a-z-]+)((?: [^\\s=]+=\\S+)*) -->");

    private static final Pattern ENCODED = Pattern.compile("(?:%[0-9A-Fa-f]{2})+");

    private Markers() {}

    public static String render(Marker marker) {
        // sorted for deterministic output
        String attrs = new TreeMap<>(marker.attrs()).entrySet().stream()
                .map(e -> e.getKey() + "=" + encode(e.getValue()))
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
                attrs.put(pair.substring(0, eq), decode(pair.substring(eq + 1)));
            }
        }
        try {
            return Optional.of(new Marker(type, attrs));
        } catch (IllegalArgumentException e) {
            return Optional.empty(); // untrusted text with an invalid attribute is not one of our markers
        }
    }

    /**
     * Percent-encodes {@code %}, and each {@code -} that follows another {@code -}, so a value can never put
     * {@code --} into the HTML comment: {@code a--b} renders as {@code a-%2Db}, while a date keeps its dashes.
     */
    static String encode(String value) {
        return value.replace("%", "%25").replaceAll("(?<=-)-", "%2D");
    }

    /** Percent-decodes the value (runs of {@code %XX} as UTF-8), which reverses {@link #encode}. */
    static String decode(String value) {
        return ENCODED.matcher(value).replaceAll(m -> {
            String run = m.group();
            byte[] bytes = new byte[run.length() / 3];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) Integer.parseInt(run.substring(3 * i + 1, 3 * i + 3), 16);
            }
            return Matcher.quoteReplacement(new String(bytes, StandardCharsets.UTF_8));
        });
    }
}
