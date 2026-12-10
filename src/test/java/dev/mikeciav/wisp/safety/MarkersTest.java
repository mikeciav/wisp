package dev.mikeciav.wisp.safety;

import static org.assertj.core.api.Assertions.assertThat;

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
}
