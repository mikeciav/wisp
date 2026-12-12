package dev.mikeciav.wisp.safety;

import static org.assertj.core.api.Assertions.assertThat;

import io.temporal.failure.ApplicationFailure;
import java.util.List;
import org.junit.jupiter.api.Test;

class SecretLeakTest {

    @Test
    void failureIsNonRetryableTypedAndCarriesNamesAsDetails() {
        List<String> names = List.of("mike github token", "stacey claude token");
        ApplicationFailure f = SecretLeak.of(names);

        assertThat(f.isNonRetryable()).isTrue();
        assertThat(f.getType()).isEqualTo("SecretLeak");
        assertThat(f.getDetails().get(0, List.class)).isEqualTo(names);
        assertThat(f.getMessage()).contains("mike github token");
    }

    @Test
    void failureNeverContainsValues() {
        String value = "ghp_0123456789";
        var scanner = new SecretScanner(java.util.Map.of("mike github token", value));
        ApplicationFailure f = SecretLeak.of(scanner.leakedNames("oops " + value));

        assertThat(f.getMessage()).doesNotContain(value);
        assertThat(f.getDetails().get(0, List.class)).containsExactly("mike github token");
        assertThat(String.valueOf(f.getDetails().get(0, List.class))).doesNotContain(value);
    }
}
