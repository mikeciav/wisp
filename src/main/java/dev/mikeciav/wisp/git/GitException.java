package dev.mikeciav.wisp.git;

/** A git command failed. The message carries only a redacted stderr tail, never credentials. */
public class GitException extends RuntimeException {

    public GitException(String message) {
        super(message);
    }

    public GitException(String message, Throwable cause) {
        super(message, cause);
    }
}
