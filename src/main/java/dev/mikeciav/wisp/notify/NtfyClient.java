package dev.mikeciav.wisp.notify;

import dev.mikeciav.wisp.agent.ClaudeCliRunner.Redactor;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Posts notifications to a self-hosted ntfy server, one topic per account. Failures are logged and swallowed. */
@Component
public class NtfyClient {

    private static final Logger log = LoggerFactory.getLogger(NtfyClient.class);
    private static final Pattern VALID_TOPIC = Pattern.compile("^[-_A-Za-z0-9]{1,64}$");

    private final WispProperties props;
    private final AccountRegistry accounts;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public NtfyClient(WispProperties props, AccountRegistry accounts) {
        this.props = props;
        this.accounts = accounts;
    }

    public void send(String account, String title, String message, String clickUrl) {
        try {
            WispProperties.Ntfy ntfy = props.ntfy();
            String base = ntfy == null ? null : ntfy.baseUrl();
            if (base == null || base.isBlank()) {
                log.debug("Notification skipped: wisp.ntfy.base-url is blank");
                return;
            }
            String topic;
            try {
                topic = accounts.get(account).ntfyTopic();
            } catch (IllegalArgumentException e) {
                log.warn("Notification skipped: unknown account {}", account);
                return;
            }
            if (topic == null || topic.isBlank()) {
                log.debug("Notification skipped: account {} has no ntfy topic", account);
                return;
            }
            String trimmedTopic = topic.trim();
            if (!VALID_TOPIC.matcher(trimmedTopic).matches()) {
                log.warn("Notification skipped: account {} has invalid ntfy topic", account);
                return;
            }
            Redactor redactor = new Redactor(new ArrayList<>(accounts.namedSecretValues().values()));
            HttpRequest.Builder req = HttpRequest.newBuilder(topicUri(base, trimmedTopic))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(redactor.apply(message), StandardCharsets.UTF_8));
            String titleHeader = headerValue(redactor.apply(title));
            if (!titleHeader.isEmpty()) {
                req.header("Title", titleHeader);
            }
            String clickHeader = clickUrl == null ? "" : headerValue(redactor.apply(clickUrl));
            if (!clickHeader.isEmpty()) {
                req.header("Click", clickHeader);
            }
            HttpResponse<Void> res = http.send(req.build(), HttpResponse.BodyHandlers.discarding());
            if (res.statusCode() / 100 != 2) {
                log.warn("ntfy notification for {} was rejected with status {}", account, res.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("ntfy notification for {} was interrupted", account);
        } catch (Exception e) {
            log.warn("ntfy notification for {} failed: {}", account, e.getClass().getSimpleName());
        }
    }

    private static URI topicUri(String baseUrl, String topic) {
        String base = baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + "/" + topic);
    }

    private static String plainHeader(String value) {
        return value.replaceAll("\\p{Cc}", "").trim();
    }

    /** Header text without control characters; RFC 2047-encoded when it is not plain ASCII. */
    static String headerValue(String value) {
        String clean = plainHeader(value == null ? "" : value);
        if (clean.chars().allMatch(c -> c < 0x80)) {
            return clean;
        }
        return "=?UTF-8?B?" + Base64.getEncoder().encodeToString(clean.getBytes(StandardCharsets.UTF_8)) + "?=";
    }
}
