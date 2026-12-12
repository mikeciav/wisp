package dev.mikeciav.wisp.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Builds the process that runs agent-side commands. The environment is always replaced, never inherited. */
public interface Sandbox {

    ProcessBuilder wrap(List<String> command, Path workDir, Map<String, String> env);

    /** Picks the sandbox for {@code wisp.agent.sandbox}: "setpriv" or "none". */
    static Sandbox forMode(String mode) {
        return switch (mode) {
            case "setpriv" -> new SetprivSandbox();
            case "none" -> new NoSandbox();
            default -> throw new IllegalArgumentException("Unknown wisp.agent.sandbox: " + mode);
        };
    }

    /** A builder for {@code command} in {@code workDir} whose environment is exactly {@code env}. */
    static ProcessBuilder isolated(List<String> command, Path workDir, Map<String, String> env) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        pb.environment().clear();
        pb.environment().putAll(env);
        return pb;
    }
}
