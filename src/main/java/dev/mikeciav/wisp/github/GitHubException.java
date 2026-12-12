package dev.mikeciav.wisp.github;

/** A non-2xx GitHub response. Never carries a token. */
public class GitHubException extends RuntimeException {

    static final int MAX_MESSAGE_BODY = 500;

    private final int status;
    private final String body;
    private final String retryAfter;
    private final String rateLimitRemaining;
    private final String rateLimitReset;

    public GitHubException(int status, String body) {
        this(status, body, null, null, null);
    }

    /** The message holds at most 500 characters of the body; {@link #body()} keeps all of it. */
    public GitHubException(int status, String body, String retryAfter, String rateLimitRemaining,
                           String rateLimitReset) {
        super("GitHub returned " + status + ": " + truncate(body));
        this.status = status;
        this.body = body;
        this.retryAfter = retryAfter;
        this.rateLimitRemaining = rateLimitRemaining;
        this.rateLimitReset = rateLimitReset;
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= MAX_MESSAGE_BODY ? s : s.substring(0, MAX_MESSAGE_BODY) + "...";
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }

    /** The {@code Retry-After} header, or null. */
    public String retryAfter() {
        return retryAfter;
    }

    /** The {@code x-ratelimit-remaining} header, or null. */
    public String rateLimitRemaining() {
        return rateLimitRemaining;
    }

    /** The {@code x-ratelimit-reset} header (epoch seconds), or null. */
    public String rateLimitReset() {
        return rateLimitReset;
    }

    /** True for 429, or for 403 when {@code x-ratelimit-remaining} is 0. */
    public boolean isRateLimited() {
        return status == 429 || (status == 403 && "0".equals(rateLimitRemaining == null ? null : rateLimitRemaining.trim()));
    }
}
