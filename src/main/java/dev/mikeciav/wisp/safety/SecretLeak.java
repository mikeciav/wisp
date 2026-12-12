package dev.mikeciav.wisp.safety;

import io.temporal.failure.ApplicationFailure;
import java.util.List;

public final class SecretLeak {

    public static final String TYPE = "SecretLeak";

    private SecretLeak() {}

    public static ApplicationFailure of(List<String> names) {
        return ApplicationFailure.newNonRetryableFailure(
                "Secret value(s) found in output: " + String.join(", ", names), TYPE, List.copyOf(names));
    }
}
