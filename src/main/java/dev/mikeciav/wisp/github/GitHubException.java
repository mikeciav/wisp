package dev.mikeciav.wisp.github;

/** A non-2xx GitHub response, or a GraphQL error. Never carries a token. */
public class GitHubException extends RuntimeException {

    private final int status;
    private final String body;

    public GitHubException(int status, String body) {
        super("GitHub returned " + status + ": " + body);
        this.status = status;
        this.body = body;
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }
}
