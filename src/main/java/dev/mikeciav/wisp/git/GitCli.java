package dev.mikeciav.wisp.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Thin wrapper over the git binary. Credentials travel in the environment only, never in argv. */
public final class GitCli {

    public record GitResult(int exit, String out, String err) {}

    static final int STDERR_TAIL = 2_000;
    /** Strictly shorter than ActivityStubs.gitOptions() startToCloseTimeout (10m) so repoLocks release before retry. */
    public static final long TIMEOUT_MINUTES = 8;
    private static final int MIN_REDACT_LENGTH = 8;

    /** Blocking stream reads get their own virtual threads, off the common pool. */
    private static final ExecutorService DRAINERS = Executors.newVirtualThreadPerTaskExecutor();

    private GitCli() {}

    /** The git subcommand, skipping leading "-c key=value" pairs. */
    static String subcommand(String[] args) {
        int i = 0;
        while (i + 1 < args.length && args[i].equals("-c")) {
            i += 2;
        }
        return i < args.length ? args[i] : "";
    }

    /** Env entries that make git send the token as a basic-auth header to github.com. */
    public static Map<String, String> authEnv(String token) {
        String basic = Base64.getEncoder().encodeToString(("x-access-token:" + token).getBytes(StandardCharsets.UTF_8));
        Map<String, String> env = new LinkedHashMap<>();
        env.put("GIT_CONFIG_COUNT", "1");
        env.put("GIT_CONFIG_KEY_0", "http.https://github.com/.extraheader");
        env.put("GIT_CONFIG_VALUE_0", "AUTHORIZATION: basic " + basic);
        return env;
    }

    /** The full argv for a git invocation. */
    public static List<String> command(String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        return cmd;
    }

    /** Runs git and throws {@link GitException} on a non-zero exit. */
    public static GitResult run(Path dir, Map<String, String> extraEnv, String... args) {
        GitResult result = exec(dir, extraEnv, args);
        if (result.exit() != 0) {
            throw new GitException("git " + subcommand(args) + " failed (exit " + result.exit() + "): " + tail(result.err()));
        }
        return result;
    }

    /** Runs git and returns the result whatever the exit code. */
    public static GitResult exec(Path dir, Map<String, String> extraEnv, String... args) {
        ProcessBuilder pb = new ProcessBuilder(command(args));
        if (dir != null) {
            pb.directory(dir.toFile());
        }
        applyEnv(pb.environment(), extraEnv);
        try {
            Process p = pb.start();
            p.getOutputStream().close();
            CompletableFuture<String> err = CompletableFuture.supplyAsync(() -> read(p.getErrorStream()), DRAINERS);
            CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> read(p.getInputStream()), DRAINERS);
            if (!p.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new GitException("git " + subcommand(args) + " timed out");
            }
            return new GitResult(p.exitValue(), out.join(), redact(err.join(), extraEnv));
        } catch (IOException e) {
            throw new GitException("git " + subcommand(args) + " could not start", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitException("git " + subcommand(args) + " interrupted", e);
        }
    }

    private static void applyEnv(Map<String, String> env, Map<String, String> extra) {
        env.put("GIT_TERMINAL_PROMPT", "0");
        int count = 0;
        Map<String, String> rest = new LinkedHashMap<>();
        if (extra != null) {
            extra.forEach((k, v) -> {
                if (!k.startsWith("GIT_CONFIG_COUNT") && !k.startsWith("GIT_CONFIG_KEY_") && !k.startsWith("GIT_CONFIG_VALUE_")) {
                    rest.put(k, v);
                }
            });
            count = extra.containsKey("GIT_CONFIG_COUNT") ? Integer.parseInt(extra.get("GIT_CONFIG_COUNT")) : 0;
            for (int i = 0; i < count; i++) {
                env.put("GIT_CONFIG_KEY_" + i, extra.get("GIT_CONFIG_KEY_" + i));
                env.put("GIT_CONFIG_VALUE_" + i, extra.get("GIT_CONFIG_VALUE_" + i));
            }
        }
        env.putAll(rest);
        env.put("GIT_CONFIG_KEY_" + count, "safe.directory");
        env.put("GIT_CONFIG_VALUE_" + count, "*");
        env.put("GIT_CONFIG_COUNT", String.valueOf(count + 1));
    }

    private static String read(java.io.InputStream in) {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String redact(String text, Map<String, String> env) {
        String result = text;
        if (env != null) {
            for (String value : env.values()) {
                if (value != null && value.length() >= MIN_REDACT_LENGTH) {
                    result = result.replace(value, "***");
                    int space = value.lastIndexOf(' ');
                    if (space >= 0 && value.length() - space - 1 >= MIN_REDACT_LENGTH) {
                        result = result.replace(value.substring(space + 1), "***");
                    }
                }
            }
        }
        return result;
    }

    private static String tail(String text) {
        String t = text.strip();
        return t.length() <= STDERR_TAIL ? t : t.substring(t.length() - STDERR_TAIL);
    }
}
