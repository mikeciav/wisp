package dev.mikeciav.wisp.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class AccountRegistry {

    /** Shortest token we accept; SecretScanner uses the same bound so a scanned value is never trivially short. */
    public static final int MIN_SECRET_LENGTH = 8;

    private final WispProperties props;

    public AccountRegistry(WispProperties props) {
        this.props = props;
    }

    public String accountFor(String repoFullName) {
        String wanted = repoFullName == null ? null : repoFullName.toLowerCase(Locale.ROOT);
        return props.accounts().entrySet().stream()
                .filter(e -> e.getValue().repos().contains(wanted))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Repo is not in any account's allowlist: " + repoFullName));
    }

    public List<String> accountNames() {
        return List.copyOf(props.accounts().keySet());
    }

    public AccountProperties get(String account) {
        AccountProperties p = props.accounts().get(account);
        if (p == null) {
            throw new IllegalArgumentException("Unknown account: " + account);
        }
        return p;
    }

    public String githubToken(String account) {
        return read(get(account).githubTokenFile());
    }

    public String claudeToken(String account) {
        return read(get(account).claudeTokenFile());
    }

    /** Secret values keyed by a human-readable name, e.g. "mike github token". Names are safe to log; values are not. */
    public Map<String, String> namedSecretValues() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String account : props.accounts().keySet()) {
            out.put(account + " github token", githubToken(account));
            out.put(account + " claude token", claudeToken(account));
        }
        return out;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file).trim();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read token file " + file, e);
        }
    }
}
