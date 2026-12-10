package dev.mikeciav.wisp.safety;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class SecretScannerTest {

    @Test
    void findsValueByName() {
        var scanner = new SecretScanner(Map.of("mike github token", "ghp_0123456789"));
        assertThat(scanner.leakedNames("x ghp_0123456789 y")).containsExactly("mike github token");
    }

    @Test
    void cleanTextHasNoLeaks() {
        var scanner = new SecretScanner(Map.of("mike github token", "ghp_0123456789"));
        assertThat(scanner.leakedNames("nothing to see")).isEmpty();
    }

    @Test
    void shortValuesIgnored() {
        var scanner = new SecretScanner(Map.of("short", "abc", "blank", ""));
        assertThat(scanner.leakedNames("abc and more abc")).isEmpty();
    }
}
