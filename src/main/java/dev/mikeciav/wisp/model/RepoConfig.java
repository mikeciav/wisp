package dev.mikeciav.wisp.model;

import java.util.Map;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** setup is nullable. */
public record RepoConfig(String setup, boolean needsMilestone3) {

    /**
     * Parses a .wisp.yml. An empty document is valid. Only {@code setup} is honored in M1;
     * {@code secrets} or {@code compose} mark the repo as needing milestone 3.
     *
     * @throws IllegalArgumentException if the YAML is malformed or has the wrong shape
     */
    public static RepoConfig parse(String yaml) {
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Malformed .wisp.yml: " + e.getMessage(), e);
        }
        if (doc == null) {
            return new RepoConfig(null, false);
        }
        if (!(doc instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Malformed .wisp.yml: top level must be a mapping");
        }
        Object setup = map.get("setup");
        if (setup != null && !(setup instanceof String)) {
            throw new IllegalArgumentException("Malformed .wisp.yml: 'setup' must be a string");
        }
        boolean needsM3 = map.get("secrets") != null || map.get("compose") != null;
        return new RepoConfig((String) setup, needsM3);
    }
}
