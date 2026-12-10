package dev.mikeciav.wisp.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StartupGuard implements ApplicationRunner {

    private final WispProperties props;

    public StartupGuard(WispProperties props) {
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        check(System.getenv(), props);
    }

    public static void check(Map<String, String> env, WispProperties props) {
        if (env.containsKey("ANTHROPIC_API_KEY")) {
            throw new IllegalStateException(
                    "ANTHROPIC_API_KEY is set; Wisp must run on subscription tokens, so unset it");
        }
        Map<String, String> repoOwner = new HashMap<>();
        props.accounts().forEach((name, account) -> {
            requireReadable(name, "github-token-file", account.githubTokenFile());
            requireReadable(name, "claude-token-file", account.claudeTokenFile());
            for (String repo : account.repos()) {
                String previous = repoOwner.putIfAbsent(repo, name);
                if (previous != null && !previous.equals(name)) {
                    throw new IllegalStateException("Repo " + repo + " is listed under both accounts '"
                            + previous + "' and '" + name + "'");
                }
            }
        });
    }

    private static void requireReadable(String account, String key, Path file) {
        if (file == null || !Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IllegalStateException(
                    "Account '" + account + "': " + key + " is missing or unreadable: " + file);
        }
    }
}
