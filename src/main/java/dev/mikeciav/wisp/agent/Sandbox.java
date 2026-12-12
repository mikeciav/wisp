package dev.mikeciav.wisp.agent;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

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
        return forMode(mode, Sandbox::onPath);
    }

    /**
     * As {@link #forMode(String)}, finding binaries with {@code lookup} (name to absolute path, or null).
     * "setpriv" refuses to build without {@code setsid} and {@code kill}: without them the agent's background
     * processes would outlive a run. "none" (dev) falls back to the pid and its descendants.
     */
    static Sandbox forMode(String mode, Function<String, String> lookup) {
        return switch (mode) {
            case "setpriv" -> {
                List<String> missing = Stream.of("setsid", "kill").filter(b -> lookup.apply(b) == null).toList();
                if (!missing.isEmpty()) {
                    throw new IllegalStateException("wisp.agent.sandbox=setpriv needs " + String.join(" and ", missing)
                            + " on the PATH (install util-linux and procps)");
                }
                yield new SetprivSandbox(lookup.apply("setsid"));
            }
            case "none" -> new NoSandbox(lookup.apply("setsid"));
            default -> throw new IllegalArgumentException("Unknown wisp.agent.sandbox: " + mode);
        };
    }

    /** Absolute path of the setsid binary on Wisp's PATH, or null when there is none (macOS). */
    static String findSetsid() {
        return onPath("setsid");
    }

    /** Absolute path of an executable named {@code name} on Wisp's own PATH (the one used to launch), or null. */
    static String onPath(String name) {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String dir : path.split(File.pathSeparator)) {
            if (!dir.isEmpty()) {
                Path candidate = Path.of(dir, name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.toAbsolutePath().toString();
                }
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
