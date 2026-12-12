package dev.mikeciav.wisp.config;

import java.util.Map;

/** The environment the startup guard inspects. Defaults to the process environment; tests can override the bean. */
public record GuardEnv(Map<String, String> vars) {

    public GuardEnv {
        vars = Map.copyOf(vars);
    }

    public static GuardEnv system() {
        return new GuardEnv(System.getenv());
    }
}
