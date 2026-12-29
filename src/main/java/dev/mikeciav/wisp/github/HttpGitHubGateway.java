package dev.mikeciav.wisp.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueRef;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class HttpGitHubGateway implements GitHubGateway {

    public static final String DEFAULT_BASE_URL = "https://api.github.com";

    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]*)>\\s*;\\s*rel=\"next\"");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public HttpGitHubGateway() {
        this(DEFAULT_BASE_URL);
    }

    public HttpGitHubGateway(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    @Override
    public String viewerLogin(String token) {
        return json(send(token, "GET", "/user", null, null)).path("login").asText();
    }

    @Override
    public String defaultBranch(String token, String repoFullName) {
        return json(send(token, "GET", "/repos/" + repoFullName, null, null)).path("default_branch").asText();
    }

    @Override
    public List<IssueRef> openIssuesWithLabel(String token, String repoFullName, String label) {
        ref(repoFullName, 0); // fail on a malformed name before any request
        String first = baseUrl + "/repos/" + repoFullName + "/issues?labels=" + enc(label)
                + "&state=open&per_page=100";
        List<IssueRef> result = new ArrayList<>();
        for (JsonNode item : paginate(token, first)) {
            if (item.has("pull_request")) {
                continue;
            }
            result.add(ref(repoFullName, item.path("number").asInt()));
        }
        return result;
    }

    @Override
    public Issue getIssue(String token, IssueRef issue) {
        JsonNode n = json(send(token, "GET", issuePath(issue), null, null));
        Set<String> labels = new LinkedHashSet<>();
        for (JsonNode l : n.path("labels")) {
            labels.add(l.isTextual() ? l.asText() : l.path("name").asText());
        }
        return new Issue(issue, n.path("title").asText(""), n.path("body").isNull() ? "" : n.path("body").asText(""),
                "open".equals(n.path("state").asText()), labels);
    }

    @Override
    public List<IssueComment> listComments(String token, IssueRef issue) {
        List<IssueComment> result = new ArrayList<>();
        for (JsonNode c : paginate(token, baseUrl + issuePath(issue) + "/comments?per_page=100")) {
            result.add(new IssueComment(c.path("id").asLong(), c.path("user").path("login").asText(),
                    c.path("body").asText(""), Instant.parse(c.path("created_at").asText())));
        }
        return result;
    }

    @Override
    public long postComment(String token, IssueRef issue, String body) {
        return json(send(token, "POST", issuePath(issue) + "/comments", Map.of("body", body), null))
                .path("id").asLong();
    }

    @Override
    public List<Blocker> blockedBy(String token, IssueRef issue) {
        List<Blocker> result = new ArrayList<>();
        for (JsonNode b : paginate(token, baseUrl + issuePath(issue) + "/dependencies/blocked_by?per_page=100")) {
            String repoUrl = b.path("repository_url").asText("");
            String repo = issue.repoFullName();
            String[] parts = repoUrl.split("/");
            if (parts.length >= 2 && !repoUrl.isEmpty()) {
                repo = parts[parts.length - 2] + "/" + parts[parts.length - 1];
            }
            JsonNode reason = b.path("state_reason");
            result.add(new Blocker(ref(repo, b.path("number").asInt()),
                    "open".equals(b.path("state").asText()),
                    reason.isNull() || reason.isMissingNode() ? null : reason.asText(),
                    textOrNull(b.path("title")),
                    textOrNull(b.path("body"))));
        }
        return result;
    }

    private static String textOrNull(JsonNode node) {
        return node.isNull() || node.isMissingNode() ? null : node.asText();
    }

    @Override
    public boolean hasWriteAccess(String token, String repoFullName, String login) {
        HttpResponse<String> r = raw(token, "GET",
                "/repos/" + repoFullName + "/collaborators/" + enc(login) + "/permission", null, null);
        if (r.statusCode() == 404) {
            return false;
        }
        String permission = json(check(token, r)).path("permission").asText();
        return permission.equals("admin") || permission.equals("write");
    }

    @Override
    public Optional<String> fileContent(String token, String repoFullName, String path) {
        String encodedPath = Arrays.stream(path.split("/"))
                .map(seg -> enc(seg).replace("+", "%20"))
                .collect(Collectors.joining("/"));
        HttpResponse<String> r = raw(token, "GET", "/repos/" + repoFullName + "/contents/" + encodedPath, null,
                "application/vnd.github.raw+json");
        if (r.statusCode() == 404) {
            return Optional.empty();
        }
        return Optional.of(check(token, r));
    }

    @Override
    public void addLabel(String token, IssueRef issue, String label) {
        send(token, "POST", issuePath(issue) + "/labels", Map.of("labels", List.of(label)), null);
    }

    @Override
    public void removeLabel(String token, IssueRef issue, String label) {
        HttpResponse<String> r = raw(token, "DELETE",
                issuePath(issue) + "/labels/" + enc(label).replace("+", "%20"), null, null);
        if (r.statusCode() != 404) {
            check(token, r);
        }
    }

    @Override
    public void ensureLabel(String token, String repoFullName, String name, String color) {
        HttpResponse<String> r = raw(token, "POST", "/repos/" + repoFullName + "/labels",
                Map.of("name", name, "color", color), null);
        if (r.statusCode() == 422 && r.body().contains("already_exists")) {
            return;
        }
        check(token, r);
    }

    @Override
    public int openPullRequest(String token, String repoFullName, String head, String base, String title,
                               String body, boolean draft) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("head", head);
        payload.put("base", base);
        payload.put("body", body);
        payload.put("draft", draft);
        return json(send(token, "POST", "/repos/" + repoFullName + "/pulls", payload, null)).path("number").asInt();
    }

    @Override
    public PullRequestDetails getPullRequest(String token, String repoFullName, int number) {
        JsonNode pr = json(send(token, "GET", "/repos/" + repoFullName + "/pulls/" + number, null, null));
        JsonNode head = pr.path("head");
        return new PullRequestDetails(
                pr.path("number").asInt(number),
                pr.path("state").asText(""),
                pr.path("merged").asBoolean(false),
                pr.path("draft").asBoolean(false),
                head.path("sha").asText(""),
                head.path("ref").asText(""));
    }

    @Override
    public Optional<PullRequest> openPullRequestForBranch(String token, String repoFullName, String branch) {
        String owner = ref(repoFullName, 0).owner();
        JsonNode list = json(send(token, "GET", "/repos/" + repoFullName + "/pulls?state=open&head="
                + enc(owner + ":" + branch), null, null));
        if (!list.isArray() || list.isEmpty()) {
            return Optional.empty();
        }
        JsonNode pr = list.get(0);
        return Optional.of(new PullRequest(pr.path("number").asInt(), pr.path("node_id").asText(),
                pr.path("draft").asBoolean(false), pr.path("title").asText("")));
    }

    @Override
    public void updatePullRequest(String token, String repoFullName, int number, String title, String body) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("body", body);
        send(token, "PATCH", "/repos/" + repoFullName + "/pulls/" + number, payload, null);
    }

    @Override
    public void markReadyForReview(String token, String pullRequestNodeId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", "mutation($id:ID!){markPullRequestReadyForReview(input:{pullRequestId:$id})"
                + "{pullRequest{isDraft}}}");
        payload.put("variables", Map.of("id", pullRequestNodeId));
        HttpResponse<String> r = raw(token, "POST", "/graphql", payload, null);
        JsonNode result = json(check(token, r));
        JsonNode errors = result.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            List<String> messages = new ArrayList<>();
            boolean rateLimited = false;
            for (JsonNode e : errors) {
                messages.add(e.path("message").asText("unknown error"));
                rateLimited |= "RATE_LIMITED".equals(e.path("type").asText());
            }
            throw graphqlFailure(token, r, String.join("; ", messages), rateLimited);
        }
        JsonNode isDraft = result.path("data").path("markPullRequestReadyForReview").path("pullRequest")
                .path("isDraft");
        if (!isDraft.isBoolean() || isDraft.asBoolean()) {
            throw graphqlFailure(token, r, "pull request is still a draft", false);
        }
    }

    private static GitHubException graphqlFailure(String token, HttpResponse<String> r, String text,
                                                  boolean rateLimited) {
        String message = "GraphQL markPullRequestReadyForReview failed: " + text;
        if (token != null && !token.isEmpty()) {
            message = message.replace(token, "[redacted]");
        }
        // GraphQL reports rate limiting inside a 200; surface it as 429 so isRateLimited() holds.
        return new GitHubException(rateLimited ? 429 : r.statusCode(), message,
                r.headers().firstValue("Retry-After").orElse(null),
                r.headers().firstValue("x-ratelimit-remaining").orElse(null),
                r.headers().firstValue("x-ratelimit-reset").orElse(null));
    }

    @Override
    public ProjectMeta projectMeta(String token, String owner, int number, String statusField) {
        for (JsonNode f : paginate(token, baseUrl + projectPath(owner, number) + "/fields?per_page=100")) {
            if (!"single_select".equals(f.path("data_type").asText()) || !ProjectMeta.sameName(statusField, f.path("name").asText())) {
                continue;
            }
            Map<String, String> options = new LinkedHashMap<>();
            for (JsonNode o : f.path("options")) {
                options.put(o.path("name").path("raw").asText(), o.path("id").asText());
            }
            return new ProjectMeta(owner, number, f.path("id").asLong(), options);
        }
        throw new IllegalArgumentException("Project " + owner + "/" + number
                + " has no single-select field named '" + statusField + "'");
    }

    @Override
    public List<ProjectItem> projectItems(String token, ProjectMeta meta) {
        List<ProjectItem> result = new ArrayList<>();
        for (JsonNode item : paginate(token, baseUrl + projectPath(meta.owner(), meta.number())
                + "/items?fields=" + meta.statusFieldId() + "&per_page=100")) {
            if (!"Issue".equals(item.path("content_type").asText())) {
                continue;
            }
            JsonNode content = item.path("content");
            String repo = repoFullNameOf(content);
            if (repo == null) {
                continue;
            }
            result.add(new ProjectItem(item.path("id").asLong(), ref(repo, content.path("number").asInt()),
                    "open".equals(content.path("state").asText()), statusOf(item, meta)));
        }
        return result;
    }

    @Override
    public List<IssueRef> projectIssuesWithStatus(String token, ProjectMeta meta, String statusName) {
        return projectItems(token, meta).stream()
                .filter(i -> i.open() && ProjectMeta.sameName(statusName, i.status()))
                .map(ProjectItem::issue)
                .toList();
    }

    @Override
    public Optional<Long> projectItemId(String token, ProjectMeta meta, IssueRef issue) {
        IssueRef wanted = ref(issue.repoFullName(), issue.number());
        return projectItems(token, meta).stream()
                .filter(i -> i.issue().equals(wanted))
                .map(ProjectItem::itemId)
                .findFirst();
    }

    @Override
    public void setProjectStatus(String token, ProjectMeta meta, long itemId, String statusName) {
        String optionId = meta.optionId(statusName).orElse(null);
        if (optionId == null) {
            throw new IllegalArgumentException("Project " + meta.owner() + "/" + meta.number()
                    + " has no Status option named '" + statusName + "'");
        }
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("id", meta.statusFieldId());
        field.put("value", optionId);
        send(token, "PATCH", projectPath(meta.owner(), meta.number()) + "/items/" + itemId,
                Map.of("fields", List.of(field)), null);
    }

    private static String projectPath(String owner, int number) {
        return "/users/" + enc(owner) + "/projectsV2/" + number;
    }

    /** repository_url is {@code …/repos/{owner}/{repo}}; returns {@code owner/repo} or null. */
    private static String repoFullNameOf(JsonNode content) {
        String[] parts = content.path("repository_url").asText("").split("/");
        return parts.length >= 2 && !parts[parts.length - 1].isEmpty()
                ? parts[parts.length - 2] + "/" + parts[parts.length - 1] : null;
    }

    private static String statusOf(JsonNode item, ProjectMeta meta) {
        for (JsonNode f : item.path("fields")) {
            if (f.path("id").asLong() == meta.statusFieldId()) {
                JsonNode v = f.path("value");
                return v.isNull() || v.isMissingNode() ? null : v.path("name").path("raw").asText(null);
            }
        }
        return null;
    }

    // ---- plumbing ----

    private static IssueRef ref(String repoFullName, int number) {
        int slash = repoFullName.indexOf('/');
        if (slash <= 0 || slash == repoFullName.length() - 1) {
            throw new IllegalArgumentException("Not an owner/repo name: " + repoFullName);
        }
        return new IssueRef(repoFullName.substring(0, slash).toLowerCase(Locale.ROOT),
                repoFullName.substring(slash + 1).toLowerCase(Locale.ROOT), number);
    }

    private static String issuePath(IssueRef i) {
        return "/repos/" + i.repoFullName() + "/issues/" + i.number();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static JsonNode json(String body) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("Unparseable GitHub response", e);
        }
    }

    private List<JsonNode> paginate(String token, String firstUrl) {
        List<JsonNode> items = new ArrayList<>();
        String url = firstUrl;
        int pages = 0;
        while (url != null) {
            if (++pages > MAX_PAGES) {
                throw new IllegalStateException("pagination exceeded " + MAX_PAGES + " pages");
            }
            URI uri = URI.create(url);
            HttpResponse<String> r = exchange(token, "GET", uri, null, null);
            JsonNode page = json(check(token, r));
            if (!page.isArray()) {
                throw new IllegalStateException("expected a JSON array from " + uri.getPath());
            }
            for (JsonNode n : page) {
                items.add(n);
            }
            url = r.headers().firstValue("Link").map(HttpGitHubGateway::nextLink).orElse(null);
            if (url != null && !sameHost(url)) {
                throw new IllegalStateException("refusing to follow pagination link to another host");
            }
        }
        return items;
    }

    private boolean sameHost(String url) {
        try {
            return sameOrigin(URI.create(url));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean sameOrigin(URI next) {
        return sameOrigin(URI.create(baseUrl), next);
    }

    static boolean sameOrigin(URI base, URI next) {
        return base.getScheme().equalsIgnoreCase(next.getScheme() == null ? "" : next.getScheme())
                && base.getHost().equalsIgnoreCase(next.getHost() == null ? "" : next.getHost())
                && effectivePort(base) == effectivePort(next);
    }

    private static int effectivePort(URI u) {
        return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private static String nextLink(String header) {
        Matcher m = NEXT_LINK.matcher(header);
        return m.find() ? m.group(1) : null;
    }

    private String send(String token, String method, String path, Object body, String accept) {
        return check(token, raw(token, method, path, body, accept));
    }

    private HttpResponse<String> raw(String token, String method, String path, Object body, String accept) {
        return exchange(token, method, URI.create(baseUrl + path), body, accept);
    }

    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_PAGES = 50;

    private HttpResponse<String> exchange(String token, String method, URI uri, Object body, String accept) {
        URI current = uri;
        boolean sendAuth = true;
        for (int hop = 0; ; hop++) {
            HttpResponse<String> r = exchangeOnce(sendAuth ? token : null, method, current, body, accept);
            int status = r.statusCode();
            if (status != 301 && status != 302 && status != 307 && status != 308) {
                return r;
            }
            String location = r.headers().firstValue("Location").orElse(null);
            if (location == null) {
                return r;
            }
            if (hop >= MAX_REDIRECTS) {
                throw new IllegalStateException("too many redirects");
            }
            URI next;
            try {
                next = current.resolve(location);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("invalid redirect location");
            }
            switch (decideRedirect(method, current, next, URI.create(baseUrl))) {
                case REFUSE_INSECURE -> throw new IllegalStateException("refusing to follow redirect to insecure URL");
                case REFUSE_CROSS_HOST_METHOD ->
                        throw new IllegalStateException("refusing to follow cross-host redirect for " + method);
                case FOLLOW_NO_AUTH -> sendAuth = false;
                case FOLLOW_WITH_AUTH -> { }
            }
            current = next;
        }
    }

    enum RedirectDecision { FOLLOW_WITH_AUTH, FOLLOW_NO_AUTH, REFUSE_INSECURE, REFUSE_CROSS_HOST_METHOD }

    /**
     * What to do with a redirect from {@code current} to {@code next}. Cross-origin (relative to
     * {@code base}) redirects are followed for GET and HEAD only, and without credentials.
     */
    static RedirectDecision decideRedirect(String method, URI current, URI next, URI base) {
        if ("https".equalsIgnoreCase(current.getScheme()) && !"https".equalsIgnoreCase(next.getScheme())) {
            return RedirectDecision.REFUSE_INSECURE;
        }
        if (sameOrigin(base, next)) {
            return RedirectDecision.FOLLOW_WITH_AUTH;
        }
        return method.equals("GET") || method.equals("HEAD")
                ? RedirectDecision.FOLLOW_NO_AUTH : RedirectDecision.REFUSE_CROSS_HOST_METHOD;
    }

    private HttpResponse<String> exchangeOnce(String token, String method, URI uri, Object body, String accept) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(30))
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "wisp")
                    .header("Accept", accept == null ? "application/vnd.github+json" : accept);
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            if (body != null) {
                b.header("Content-Type", "application/json");
                b.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("GitHub request failed: " + method + " " + uri.getPath(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted: " + method + " " + uri.getPath(), e);
        }
    }

    private static String check(String token, HttpResponse<String> r) {
        if (r.statusCode() / 100 != 2) {
            String body = r.body() == null ? "" : r.body();
            if (token != null && !token.isEmpty()) {
                body = body.replace(token, "[redacted]");
            }
            throw new GitHubException(r.statusCode(), body,
                    r.headers().firstValue("Retry-After").orElse(null),
                    r.headers().firstValue("x-ratelimit-remaining").orElse(null),
                    r.headers().firstValue("x-ratelimit-reset").orElse(null));
        }
        return r.body();
    }
}
