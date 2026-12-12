package dev.mikeciav.wisp.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Dev and tests only: runs the command as Wisp's own user, with the environment replaced. */
public final class NoSandbox implements Sandbox {

    @Override
    public ProcessBuilder wrap(List<String> command, Path workDir, Map<String, String> env) {
        return Sandbox.isolated(command, workDir, env);
    }
}
