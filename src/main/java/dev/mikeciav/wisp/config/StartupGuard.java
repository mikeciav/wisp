package dev.mikeciav.wisp.config;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Validates configuration during context refresh (from {@code @PostConstruct}), so it runs before any
 * ApplicationRunner or ApplicationReadyEvent listener.
 */
@Component
public class StartupGuard {

    private static final Logger log = LoggerFactory.getLogger(StartupGuard.class);

    private static final Set<PosixFilePermission> GROUP_OR_OTHER = EnumSet.of(
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);

    private final WispProperties props;
    private final Map<String, String> env;

    public StartupGuard(WispProperties props, ObjectProvider<GuardEnv> env) {
        this.props = props;
        this.env = env.getIfAvailable(GuardEnv::system).vars();
    }

    @PostConstruct
    void validate() {
        check(env, props);
        if (props.filter().isActive()) {
            log.info("issue label filter active required='{}' excluded={}",
                    props.filter().requiredLabel(), props.filter().excludedLabels());
        }
    }

    public static void check(Map<String, String> env, WispProperties props) {
        if (env.containsKey("ANTHROPIC_API_KEY")) {
            throw new IllegalStateException(
                    "ANTHROPIC_API_KEY is set; Wisp must run on subscription tokens, so unset it");
        }
        boolean strictPerms = props.agent() == null || "setpriv".equals(props.agent().sandbox());
        Map<String, String> repoOwner = new HashMap<>();
        props.accounts().forEach((name, account) -> {
            requireToken(name, "github-token-file", account.githubTokenFile(), strictPerms);
            requireToken(name, "claude-token-file", account.claudeTokenFile(), strictPerms);
            ProjectProperties project = account.project();
            if (project != null) {
                if (project.owner() == null || project.owner().isBlank()) {
                    throw new IllegalStateException("Account '" + name + "': project.owner is blank");
                }
                if (project.number() <= 0) {
                    throw new IllegalStateException(
                            "Account '" + name + "': project.number must be positive, was " + project.number());
                }
            }
            for (String repo : account.repos()) {
                String key = repo.toLowerCase(Locale.ROOT);
                String previous = repoOwner.putIfAbsent(key, name);
                if (previous != null && !previous.equals(name)) {
                    throw new IllegalStateException("Repo " + key + " is listed under both accounts '"
                            + previous + "' and '" + name + "'");
                }
            }
        });
    }

    private static void requireToken(String account, String key, Path file, boolean strictPerms) {
        if (file == null || !Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IllegalStateException(
                    "Account '" + account + "': " + key + " is missing or unreadable: " + file);
        }
        if (strictPerms) {
            try {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
                if (perms.stream().anyMatch(GROUP_OR_OTHER::contains)) {
                    throw new IllegalStateException("Account '" + account + "': " + key
                            + " must not be group- or world-accessible (chmod 600): " + file);
                }
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem.
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Account '" + account + "': cannot inspect permissions of " + key + ": " + file);
            }
        }
        String content;
        try {
            content = Files.readString(file).trim();
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Account '" + account + "': " + key + " is missing or unreadable: " + file);
        }
        if (content.length() < AccountRegistry.MIN_SECRET_LENGTH) {
            throw new IllegalStateException("Account '" + account + "': " + key + " content is shorter than "
                    + AccountRegistry.MIN_SECRET_LENGTH + " characters, so it cannot be a real token");
        }
    }
}
