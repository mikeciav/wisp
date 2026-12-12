package dev.mikeciav.wisp.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Builds the process that runs agent-side commands. The environment is always replaced, never inherited. */
public interface Sandbox {

    ProcessBuilder wrap(List<String> command, Path workDir, Map<String, String> env);

    /**
     * True when {@link #wrap} starts the command in its own session (via setsid), so the process's pid is also
     * its process group id and the whole group can be signalled with {@code kill -SIG -- -<pid>}.
     */
    boolean ownProcessGroup();

    /** Picks the sandbox for {@code wisp.agent.sandbox}: "setpriv" or "none". */
    static Sandbox forMode(String mode) {
        return switch (mode) {
            case "setpriv" -> new SetprivSandbox();
            case "none" -> new NoSandbox();
            default -> throw new IllegalArgumentException("Unknown wisp.agent.sandbox: " + mode);
        };
    }

    /** Absolute path of the setsid binary, or null when there is none (macOS). */
    static String findSetsid() {
        for (String candidate : List.of("/usr/bin/setsid", "/bin/setsid")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * A builder for {@code command} in {@code workDir} whose environment is exactly {@code env}. With a setsid
     * path the command is prefixed with it; setsid execs (the JVM's child is not a group leader), so the pid stays
     * the same and becomes the group leader.
     */
    static ProcessBuilder isolated(String setsid, List<String> command, Path workDir, Map<String, String> env) {
        List<String> full = new ArrayList<>();
        if (setsid != null) {
            full.add(setsid);
        }
        full.addAll(command);
        ProcessBuilder pb = new ProcessBuilder(full);
        pb.directory(workDir.toFile());
        pb.environment().clear();
        pb.environment().putAll(env);
        return pb;
    }
}
