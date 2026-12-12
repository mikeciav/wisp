package dev.mikeciav.wisp.agent;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Dev and tests only: runs the command as Wisp's own user, with the environment replaced. */
public final class NoSandbox implements Sandbox {

    private final String setsid;

    public NoSandbox() {
        this(Sandbox.findSetsid());
    }

    /** {@code setsid} is the setsid binary's path, or null to run without a session of its own. */
    NoSandbox(String setsid) {
        this.setsid = setsid;
    }

    @Override
    public ProcessBuilder wrap(List<String> command, Path workDir, Map<String, String> env) {
        return Sandbox.isolated(setsid, command, workDir, env);
    }

    @Override
    public boolean ownProcessGroup() {
        return setsid != null;
    }
}
