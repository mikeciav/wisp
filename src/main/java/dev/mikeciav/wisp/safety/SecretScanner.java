package dev.mikeciav.wisp.safety;

import dev.mikeciav.wisp.config.AccountRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Finds known secret values in text. Reports names only, never values. */
public final class SecretScanner {

    static final int MIN_LENGTH = AccountRegistry.MIN_SECRET_LENGTH;

    private final Map<String, String> namedValues;

    public SecretScanner(Map<String, String> namedValues) {
        Map<String, String> usable = new LinkedHashMap<>();
        namedValues.forEach((name, value) -> {
            if (value != null && value.length() >= MIN_LENGTH) {
                usable.put(name, value);
            }
        });
        this.namedValues = usable;
    }

    public List<String> leakedNames(String text) {
        List<String> leaked = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return leaked;
        }
        namedValues.forEach((name, value) -> {
            if (text.contains(value)) {
                leaked.add(name);
            }
        });
        return leaked;
    }
}
