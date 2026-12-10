package dev.mikeciav.wisp.config;

import java.nio.file.Path;
import java.util.List;

public record AccountProperties(
        Path githubTokenFile,
        Path claudeTokenFile,
        String ntfyTopic,
        List<String> repos,
        ProjectProperties project) {

    public AccountProperties {
        repos = repos == null ? List.of() : List.copyOf(repos);
    }
}
