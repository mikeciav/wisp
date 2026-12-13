package dev.mikeciav.wisp.safety;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MarkersTest {

    @Test
    void roundTrip() {
        Marker m = new Marker(MarkerType.HANDBACK, Map.of("attempt", "2"));
        assertThat(Markers.parse(Markers.withMarker(m, "text"))).contains(m);
    }

    @Test
    void renderFormat() {
        assertThat(Markers.render(new Marker(MarkerType.WAITING_ON, Map.of("blocker", "o/r#41"))))
                .isEqualTo("<!-- wisp:waiting-on blocker=o/r#41 -->");
    }

    @Test
    void ignoresMarkerNotOnFirstLine() {
        String body = "hello\n<!-- wisp:handback attempt=1 -->";
        assertThat(Markers.parse(body)).isEqualTo(Optional.empty());
    }

    @Test
    void multiAttributeRoundTrip() {
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("attempt", "2");
        attrs.put("blocker", "o/r#41");
        attrs.put("until", "2026-12-09T10:00:00Z");
        Marker m = new Marker(MarkerType.LIMIT_REACHED, attrs);
        assertThat(Markers.parse(Markers.withMarker(m, "body\nmore"))).contains(m);
    }

    @Test
    void noAttributeMarker() {
        Marker m = new Marker(MarkerType.PAUSED, Map.of());
        assertThat(Markers.render(m)).isEqualTo("<!-- wisp:paused -->");
        assertThat(Markers.parse(Markers.render(m))).contains(m);
        assertThat(new Marker(MarkerType.PAUSED, null).attrs()).isEmpty();
    }

    @Test
    void unknownTypeParsesToEmpty() {
        assertThat(Markers.parse("<!-- wisp:bogus a=b -->")).isEmpty();
    }

    @Test
    void invalidAttributesAreRejected() {
        for (Map<String, String> bad : List.of(
                Map.of("", "v"),
                Map.of("a b", "v"),
                Map.of("a=b", "v"),
                Map.of("a--b", "v"),
                Map.of("k", ""),
                Map.of("k", "a b"),
                Map.of("k", "a\tb"))) {
            assertThatThrownBy(() -> new Marker(MarkerType.REPLY, bad))
                    .as(bad.toString()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void valuesWithDashesArePercentEncodedAndRoundTrip() {
        Marker m = new Marker(MarkerType.WAITING_ON, Map.of("blocker", "owner/my--repo#4"));
        String rendered = Markers.render(m);

        assertThat(rendered).isEqualTo("<!-- wisp:waiting-on blocker=owner/my-%2Drepo#4 -->");
        assertThat(rendered.substring(4, rendered.length() - 3)).doesNotContain("--");
        assertThat(Markers.parse(rendered)).contains(m);
        for (String value : List.of("x-->", "100%", "%2D", "a%25-b", "---", "-a-", "caf\u00e9%C3%A9")) {
            Marker odd = new Marker(MarkerType.REPLY, Map.of("k", value));
            assertThat(Markers.parse(Markers.render(odd))).as(value).contains(odd);
        }
    }

    @Test
    void singleDashesStayRawSoSpecExamplesHold() {
        Marker paused = new Marker(MarkerType.PAUSED, Map.of("resets", "2026-12-10T08:30:00Z"));
        assertThat(Markers.render(paused)).isEqualTo("<!-- wisp:paused resets=2026-12-10T08:30:00Z -->");
        assertThat(Markers.parse("<!-- wisp:paused resets=2026-12-10T08:30:00Z -->")).contains(paused);
        assertThat(Markers.render(new Marker(MarkerType.REPLY, Map.of("k", "a---b"))))
                .isEqualTo("<!-- wisp:reply k=a-%2D%2Db -->");
    }

    @Test
    void valueMayContainEquals() {
        Marker m = new Marker(MarkerType.REPLY, Map.of("k", "a=b"));
        assertThat(Markers.parse(Markers.render(m))).contains(m);
    }

    @Test
    void attrsAreDefensivelyCopied() {
        Map<String, String> src = new LinkedHashMap<>(Map.of("a", "1"));
        Marker m = new Marker(MarkerType.REPLY, src);
        src.put("b", "2");
        assertThat(m.attrs()).containsOnlyKeys("a");
    }

    @Test
    void parseOfInvalidAttributeLineIsEmptyNotAnException() {
        assertThat(Markers.parse("<!-- wisp:reply a--b=c -->")).isEmpty();
    }

    @Test
    void validationMessagesDoNotEchoRejectedText() {
        assertThatThrownBy(() -> new Marker(MarkerType.REPLY, Map.of("k", "ghp_secret value")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Marker attribute value #1 contains whitespace");
        assertThatThrownBy(() -> new Marker(MarkerType.REPLY, Map.of("ghp_sec--ret", "v")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("ghp_sec")
                .hasMessageContaining("key #1");
    }
}
