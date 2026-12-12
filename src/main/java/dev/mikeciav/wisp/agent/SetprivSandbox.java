package dev.mikeciav.wisp.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runs the command as the unprivileged {@code agent} user via setpriv. setpriv execs the command, so the
 * process's pid is the command's own pid (signals reach it directly).
 */
public final class SetprivSandbox implements Sandbox {

    static final List<String> PREFIX = List.of("setpriv", "--reuid=agent", "--regid=agent", "--init-groups", "--");

    @Override
    public ProcessBuilder wrap(List<String> command, Path workDir, Map<String, String> env) {
        List<String> full = new ArrayList<>(PREFIX);
        full.addAll(command);
        return Sandbox.isolated(full, workDir, env);
    }
}
