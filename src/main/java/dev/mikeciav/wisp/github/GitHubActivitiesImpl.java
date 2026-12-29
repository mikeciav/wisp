package dev.mikeciav.wisp.github;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.ProjectProperties;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.github.GitHubGateway.Issue;
import dev.mikeciav.wisp.github.GitHubGateway.ProjectItem;
import dev.mikeciav.wisp.github.GitHubGateway.PullRequest;
import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.ClosedBlocker;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.Eligibility;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.PrLifecycle;
import dev.mikeciav.wisp.model.PrState;
import dev.mikeciav.wisp.model.RepoConfig;
import dev.mikeciav.wisp.model.TriggerSignal;
import dev.mikeciav.wisp.model.WorkStatus;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.safety.Marker;
import dev.mikeciav.wisp.safety.MarkerType;
import dev.mikeciav.wisp.safety.Markers;
import dev.mikeciav.wisp.safety.SecretLeak;
import dev.mikeciav.wisp.safety.SecretScanner;
import io.temporal.failure.ApplicationFailure;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class GitHubActivitiesImpl implements GitHubActivities {

    private static final Logger log = LoggerFactory.getLogger(GitHubActivitiesImpl.class);

    public static final String INVALID_REPO_CONFIG = "InvalidRepoConfig";

    static final String LABEL_AUTO = "claude:auto";
    static final String LABEL_WORKING = "claude:working";
    static final String LABEL_NEEDS_HUMAN = "claude:needs-human";
    static final String LABEL_PAUSED = "claude:paused";
    private static final List<String> STATUS_LABELS = List.of(
            LABEL_AUTO, LABEL_WORKING, LABEL_NEEDS_HUMAN, LABEL_PAUSED);
    private static final Map<String, String> LABEL_COLORS = Map.of(
            LABEL_AUTO, "1d76db",
            LABEL_WORKING, "fbca04",
            LABEL_NEEDS_HUMAN, "d93f0b",
            LABEL_PAUSED, "c5def5");

    static final String REPO_CONFIG_PATH = ".wisp.yml";
    static final String IN_PROGRESS_PREFIX = "[In Progress] ";

    /** GitHub caps comment and PR bodies at 65,536 characters; this leaves headroom. */
    static final int MAX_BODY_CHARS = 60_000;
    /** Caps on blocker text, so the issue context stays far below Temporal's payload limit. */
    static final int MAX_BLOCKERS = 10;
    static final int MAX_BLOCKER_COMMENTS = 10;
    static final int MAX_BLOCKER_BODY = 10_000;
    static final int MAX_BLOCKER_COMMENT = 5_000;
    static final String TRUNCATED_NOTICE = "\n\n(truncated)";

    static final Duration WRITE_ACCESS_TTL = Duration.ofHours(24);

    /**
     * An {@code @} that would start a user or team mention: not after a word character, so emails such as
     * a@b.com are left alone, but after another {@code @}, so {@code @@login} is caught too.
     */
    private static final Pattern MENTION = Pattern.compile("(?<!\\w)@(?=[A-Za-z0-9])");

    /**
     * A GitHub closing keyword followed by an issue reference ({@code #N}, {@code owner/repo#N} or an issue or
     * pull request URL), which would close that issue when the pull request merges.
     */
    private static final Pattern CLOSING_KEYWORD = Pattern.compile(
            "\\b(close[sd]?|fix(?:e[sd])?|resolve[sd]?)(?=\\s*:?\\s*(?:[\\w.-]+/[\\w.-]+)?#\\d"
                    + "|\\s*:?\\s*https?://(?:www\\.)?github\\.com/[\\w.-]+/[\\w.-]+/(?:issues|pull)/\\d)",
            Pattern.CASE_INSENSITIVE);

    /** GitHub rejects pull request titles longer than this. */
    static final int MAX_TITLE_CHARS = 256;

    public static final String GITHUB_REJECTED = "GitHubRejected";
    private static final String ZERO_WIDTH_SPACE = "\u200B";

    private final GitHubGateway gh;
    private final AccountRegistry accounts;
    private final WispProperties props;
    private final Clock clock;

    private final Map<String, ProjectMeta> projectMetaByAccount = new ConcurrentHashMap<>();
    private final Map<String, String> viewerLoginByAccount = new ConcurrentHashMap<>();
    private final Map<String, CachedAccess> writeAccess = new ConcurrentHashMap<>();

    private record CachedAccess(boolean allowed, Instant fetchedAt) {}

    @Autowired
    public GitHubActivitiesImpl(GitHubGateway gh, AccountRegistry accounts, WispProperties props) {
        this(gh, accounts, props, Clock.systemUTC());
    }

    GitHubActivitiesImpl(GitHubGateway gh, AccountRegistry accounts, WispProperties props, Clock clock) {
        this.gh = gh;
        this.accounts = accounts;
        this.props = props;
        this.clock = clock;
    }

    // ---- polling ----

    @Override
    public List<Candidate> findCandidates(String account) {
        return guard(() -> {
            AccountProperties acct = accounts.get(account);
            String token = accounts.githubToken(account);
            Set<String> allowed = Set.copyOf(acct.repos());
            Map<IssueRef, EnumSet<TriggerSignal>> found = new LinkedHashMap<>();

            for (String repo : acct.repos()) {
                for (IssueRef ref : gh.openIssuesWithLabel(token, repo, LABEL_AUTO)) {
                    if (allowed.contains(ref.repoFullName())) {
                        found.computeIfAbsent(ref, r -> EnumSet.noneOf(TriggerSignal.class)).add(TriggerSignal.LABEL);
                    }
                }
            }

            ProjectProperties project = acct.project();
            if (project != null) {
                // One board pass serves both the READY list and the PROJECT signal.
                List<ProjectItem> items = gh.projectItems(token, projectMeta(account, token));
                String ready = project.nameFor(WorkStatus.READY);
                Set<IssueRef> onBoard = new HashSet<>();
                for (ProjectItem item : items) {
                    if (!allowed.contains(item.issue().repoFullName())) {
                        continue;
                    }
                    onBoard.add(item.issue());
                    if (item.open() && ProjectMeta.sameName(ready, item.status())) {
                        found.computeIfAbsent(item.issue(), r -> EnumSet.noneOf(TriggerSignal.class));
                    }
                }
                found.forEach((ref, signals) -> {
                    if (onBoard.contains(ref)) {
                        signals.add(TriggerSignal.PROJECT);
                    }
                });
            }

            WispProperties.Filter filter = props.filter();
            List<Candidate> out = new ArrayList<>();
            for (var entry : found.entrySet()) {
                IssueRef ref = entry.getKey();
                if (filter.isActive()) {
                    Issue issue = gh.getIssue(token, ref);
                    if (!issue.open() || !filter.matches(issue.labels())) {
                        continue;
                    }
                }
                out.add(new Candidate(ref, account, entry.getValue()));
            }
            return out;
        });
    }

    /**
     * Decides whether Wisp may start work on a candidate issue. The checks run in this order, and the first one
     * that applies wins:
     * <ol>
     *   <li>The repo has no {@code .wisp.yml}: the repo hasn't opted in ({@code NOT_OPTED_IN}).</li>
     *   <li>Wisp has already handed the issue back {@code wisp.retries.max-handbacks} times. Only this account's
     *       own hand-back comments count, not infra failures or anyone else's comments ({@code CAP_REACHED}).</li>
     *   <li>The issue is blocked by at least one open issue ({@code BLOCKED}, with the blockers).</li>
     *   <li>Otherwise the issue is ready to work on ({@code ELIGIBLE}).</li>
     * </ol>
     */
    @Override
    public Eligibility checkEligibility(Candidate c) {
        return guard(() -> {
            String token = accounts.githubToken(c.account());
            if (gh.fileContent(token, c.issue().repoFullName(), REPO_CONFIG_PATH).isEmpty()) {
                return new Eligibility(Eligibility.Kind.NOT_OPTED_IN, List.of(), 0);
            }
            String viewer = viewerLogin(c.account(), token);
            int handbacks = (int) gh.listComments(token, c.issue()).stream()
                    .filter(cm -> ownMarker(cm, viewer, MarkerType.HANDBACK).isPresent())
                    .count();
            if (handbacks >= props.retries().maxHandbacks()) {
                return new Eligibility(Eligibility.Kind.CAP_REACHED, List.of(), handbacks);
            }
            List<IssueRef> blockers = openBlockers(token, c.issue());
            if (!blockers.isEmpty()) {
                return new Eligibility(Eligibility.Kind.BLOCKED, blockers, handbacks);
            }
            return new Eligibility(Eligibility.Kind.ELIGIBLE, List.of(), handbacks);
        });
    }

    @Override
    public void postWaitingOnOnce(IssueRef issue, String account, List<IssueRef> blockers) {
        guardVoid(() -> {
            String token = accounts.githubToken(account);
            String viewer = viewerLogin(account, token);
            Set<String> alreadyPosted = new HashSet<>();
            for (IssueComment cm : gh.listComments(token, issue)) {
                ownMarker(cm, viewer, MarkerType.WAITING_ON)
                        .map(m -> m.attrs().get("blocker"))
                        .ifPresent(alreadyPosted::add);
            }
            for (IssueRef blocker : blockers) {
                String key = refText(blocker);
                if (alreadyPosted.add(key)) {
                    String shown = blocker.repoFullName().equalsIgnoreCase(issue.repoFullName())
                            ? "#" + blocker.number() : key;
                    post(token, issue, new Marker(MarkerType.WAITING_ON, Map.of("blocker", key)),
                            "Waiting on " + shown + ". Work on this issue starts once it is closed.");
                }
            }
        });
    }

    @Override
    public void markCapReached(Candidate c) {
        guardVoid(() -> {
            String token = accounts.githubToken(c.account());
            String viewer = viewerLogin(c.account(), token);
            boolean posted = gh.listComments(token, c.issue()).stream()
                    .anyMatch(cm -> ownMarker(cm, viewer, MarkerType.LIMIT_REACHED).isPresent());
            if (!posted) {
                int max = props.retries().maxHandbacks();
                post(token, c.issue(), new Marker(MarkerType.LIMIT_REACHED, Map.of()),
                        "This issue has been handed back " + max + " times, which is the limit, so Wisp will not "
                                + "pick it up again. Deleting an earlier hand-back comment allows another attempt.");
            }
            setStatus(c.issue(), c.account(), c.signals(), WorkStatus.NEEDS_HUMAN);
        });
    }

    // ---- status ----

    @Override
    public void setStatus(IssueRef issue, String account, Set<TriggerSignal> signals, WorkStatus status) {
        guardVoid(() -> {
            String token = accounts.githubToken(account);
            if (signals.contains(TriggerSignal.LABEL)) {
                String wanted = labelFor(status);
                for (String label : STATUS_LABELS) {
                    // The wanted label stays put, so the issue never briefly loses it.
                    if (!label.equals(wanted)) {
                        gh.removeLabel(token, issue, label);
                    }
                }
                if (wanted != null) {
                    addLabel(token, issue, wanted);
                }
            } else if (status == WorkStatus.IN_PROGRESS) {
                // Manual re-trigger of a board-only issue after auto-resume=false must also clear claude:paused.
                gh.removeLabel(token, issue, LABEL_PAUSED);
            }
            if (signals.contains(TriggerSignal.PROJECT)) {
                ProjectProperties project = accounts.get(account).project();
                if (project == null) {
                    log.warn("Skipping board update for {}: account {} has no project", refText(issue), account);
                    return;
                }
                ProjectMeta meta = projectMeta(account, token);
                Optional<ProjectItem> item = boardItem(token, meta, issue);
                if (item.isEmpty()) {
                    log.warn("Skipping board update for {}: the issue is not on the board", refText(issue));
                    return;
                }
                gh.setProjectStatus(token, meta, item.get().itemId(), project.nameFor(status));
            }
        });
    }

    @Override
    public void setPaused(IssueRef issue, String account, boolean paused) {
        guardVoid(() -> {
            String token = accounts.githubToken(account);
            if (paused) {
                addLabel(token, issue, LABEL_PAUSED);
            } else {
                gh.removeLabel(token, issue, LABEL_PAUSED);
            }
        });
    }

    @Override
    public boolean stillPaused(IssueRef issue, String account, Set<TriggerSignal> signals) {
        return guard(() -> {
            String token = accounts.githubToken(account);
            Issue current = gh.getIssue(token, issue);
            boolean labelled = current.labels().stream().anyMatch(LABEL_PAUSED::equalsIgnoreCase);
            if (!current.open() || !labelled) {
                return false;
            }
            if (signals.contains(TriggerSignal.PROJECT)) {
                ProjectProperties project = accounts.get(account).project();
                if (project == null) {
                    return true;
                }
                String inProgress = project.nameFor(WorkStatus.IN_PROGRESS);
                return boardItem(token, projectMeta(account, token), issue)
                        .map(i -> ProjectMeta.sameName(inProgress, i.status()))
                        .orElse(false);
            }
            return true;
        });
    }

    // ---- reads ----

    @Override
    public List<IssueRef> openBlockers(IssueRef issue, String account) {
        return guard(() -> {
            return openBlockers(accounts.githubToken(account), issue);
        });
    }

    @Override
    public RepoConfig readRepoConfig(IssueRef issue, String account) {
        return guard(() -> {
            String token = accounts.githubToken(account);
            Optional<String> yaml = gh.fileContent(token, issue.repoFullName(), REPO_CONFIG_PATH);
            if (yaml.isEmpty()) {
                return null;
            }
            try {
                return RepoConfig.parse(yaml.get());
            } catch (IllegalArgumentException e) {
                // A malformed file stays malformed on retry.
                throw ApplicationFailure.newNonRetryableFailure(e.getMessage(), INVALID_REPO_CONFIG);
            }
        });
    }

    @Override
    public IssueContext loadIssueContext(IssueRef issue, String account, String pauseSummary) {
        return guard(() -> {
            String token = accounts.githubToken(account);
            Issue current = gh.getIssue(token, issue);
            List<IssueComment> trusted = gh.listComments(token, issue).stream()
                    .filter(cm -> cm.authorLogin() != null
                            && hasWriteAccess(token, issue.repoFullName(), cm.authorLogin()))
                    .toList();
            List<ClosedBlocker> closed = gh.blockedBy(token, issue).stream()
                    .filter(b -> !b.open())
                    .limit(MAX_BLOCKERS)
                    .map(b -> new ClosedBlocker(boundedBlocker(b), trustedBlockerComments(token, b)))
                    .toList();
            return new IssueContext(issue, current.title(), current.body(), trusted, closed, pauseSummary);
        });
    }

    private static Blocker boundedBlocker(Blocker b) {
        String body = b.body() == null ? null : fit(b.body(), MAX_BLOCKER_BODY);
        return new Blocker(b.issue(), b.open(), b.stateReason(), b.title(), body);
    }

    /**
     * A blocker in a repo the account cannot read still shows up, just without comments. A rate-limited 403 is
     * not that, so it propagates and Temporal retries.
     */
    private List<IssueComment> trustedBlockerComments(String token, Blocker blocker) {
        String repo = blocker.issue().repoFullName();
        try {
            List<IssueComment> trusted = gh.listComments(token, blocker.issue()).stream()
                    .filter(cm -> cm.authorLogin() != null && hasWriteAccess(token, repo, cm.authorLogin()))
                    .toList();
            return trusted.subList(Math.max(0, trusted.size() - MAX_BLOCKER_COMMENTS), trusted.size()).stream()
                    .map(cm -> new IssueComment(cm.id(), cm.authorLogin(),
                            cm.body() == null ? null : fit(cm.body(), MAX_BLOCKER_COMMENT), cm.createdAt()))
                    .toList();
        } catch (GitHubException e) {
            if ((e.status() == 403 || e.status() == 404) && !retryable(e)) {
                return List.of();
            }
            throw e;
        }
    }

    // ---- writes with agent text ----

    @Override
    public void postComment(IssueRef issue, String account, Marker marker, String text) {
        guardVoid(() -> {
            post(accounts.githubToken(account), issue, marker, text);
        });
    }

    @Override
    public PublishedPr publishPullRequest(IssueRef issue, String account, Workspace ws, String title, String body,
                                          boolean inProgress) {
        return guard(() -> {
            String prefix = inProgress ? IN_PROGRESS_PREFIX : "";
            String finalTitle = prefix + cut(prTitleText(title), MAX_TITLE_CHARS - prefix.length());
            // Wisp's own closing line goes on after neutralizing, so it is the only one that closes an issue.
            String suffix = "\n\nCloses #" + issue.number();
            String finalBody = fit(neutralizeClosingKeywords(neutralizeMentions(body == null ? "" : body)),
                    MAX_BODY_CHARS - suffix.length()) + suffix;
            requireNoSecrets(title, body, finalTitle, finalBody);

            String token = accounts.githubToken(account);
            String repo = issue.repoFullName();
            Optional<PullRequest> existing = gh.openPullRequestForBranch(token, repo, ws.branch());
            if (existing.isPresent()) {
                PullRequest pr = existing.get();
                gh.updatePullRequest(token, repo, pr.number(), finalTitle, finalBody);
                if (pr.draft() && !inProgress) {
                    gh.markReadyForReview(token, pr.nodeId());
                }
                // A PR already out of draft is never turned back into one.
                return new PublishedPr(pr.number(), pr.draft() && inProgress);
            }
            if (!inProgress) {
                return new PublishedPr(gh.openPullRequest(token, repo, ws.branch(), ws.baseBranch(), finalTitle,
                        finalBody, false), false);
            }
            try {
                return new PublishedPr(gh.openPullRequest(token, repo, ws.branch(), ws.baseBranch(), finalTitle,
                        finalBody, true), true);
            } catch (GitHubException e) {
                if (!draftUnsupported(e)) {
                    throw e;
                }
                // Drafts are unavailable on private repos under GitHub Free; the [In Progress] title still says it.
                log.info("Draft pull requests are unavailable in {}; opening a normal one", repo);
                return new PublishedPr(gh.openPullRequest(token, repo, ws.branch(), ws.baseBranch(), finalTitle,
                        finalBody, false), false);
            }
        });
    }

    @Override
    public PrState fetchPrState(IssueRef issue, String account, int prNumber) {
        return guard(() -> {
            String token = accounts.githubToken(account);
            GitHubGateway.PullRequestDetails pr = gh.getPullRequest(token, issue.repoFullName(), prNumber);
            PrLifecycle lifecycle = pr.merged() ? PrLifecycle.MERGED
                    : "closed".equalsIgnoreCase(pr.state()) ? PrLifecycle.CLOSED
                    : PrLifecycle.OPEN;
            return new PrState(lifecycle, pr.headSha(), pr.headRef());
        });
    }

    private static boolean draftUnsupported(GitHubException e) {
        if (e.status() != 422) {
            return false;
        }
        String text = (e.body() == null ? "" : e.body()) + " " + (e.getMessage() == null ? "" : e.getMessage());
        return text.toLowerCase(Locale.ROOT).contains("draft");
    }

    private void post(String token, IssueRef issue, Marker marker, String text) {
        String prefix = Markers.render(marker) + "\n";
        String finalBody = prefix + fit(neutralizeMentions(text == null ? "" : text), MAX_BODY_CHARS - prefix.length());
        requireNoSecrets(text, finalBody);
        gh.postComment(token, issue, finalBody);
    }

    /** Scans the raw agent text and the text that would be posted; names only, never values, leave here. */
    private void requireNoSecrets(String... texts) {
        SecretScanner scanner = new SecretScanner(accounts.namedSecretValues());
        Set<String> leaked = new LinkedHashSet<>();
        for (String t : texts) {
            leaked.addAll(scanner.leakedNames(t));
        }
        if (!leaked.isEmpty()) {
            throw SecretLeak.of(List.copyOf(leaked));
        }
    }

    /** Puts a zero-width space after each mention {@code @}, so posting the text pings nobody. */
    static String neutralizeMentions(String text) {
        return MENTION.matcher(text).replaceAll("@" + ZERO_WIDTH_SPACE);
    }

    /** Breaks each closing keyword that precedes an issue reference with a zero-width space after its first letter. */
    static String neutralizeClosingKeywords(String text) {
        return CLOSING_KEYWORD.matcher(text).replaceAll(m -> {
            String keyword = m.group(1);
            return keyword.charAt(0) + ZERO_WIDTH_SPACE + keyword.substring(1);
        });
    }

    /** Neutralizes {@code @mentions} and GitHub closing keywords so agent-written text pings or closes nothing. */
    public static String neutralizeText(String text) {
        return text == null ? "" : neutralizeClosingKeywords(neutralizeMentions(text));
    }

    /** The agent's title on one line, with mentions and closing keywords neutralized. */
    static String prTitleText(String title) {
        String oneLine = title == null ? "" : title.replaceAll("\\s+", " ").strip();
        return neutralizeText(oneLine);
    }

    /** {@code text} cut to at most {@code budget} characters, ending with a notice when cut. */
    static String fit(String text, int budget) {
        if (text.length() <= budget) {
            return text;
        }
        return cut(text, Math.max(0, budget - TRUNCATED_NOTICE.length())) + TRUNCATED_NOTICE;
    }

    /** {@code text} cut to at most {@code max} characters, never between the two halves of a surrogate pair. */
    static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = max;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    // ---- GitHub rejections ----

    private <T> T guard(Supplier<T> body) {
        try {
            return body.get();
        } catch (GitHubException e) {
            throw asFailure(e);
        }
    }

    private void guardVoid(Runnable body) {
        guard(() -> {
            body.run();
            return null;
        });
    }

    /**
     * A GitHub error that retrying can fix (rate limits, 5xx, timeouts, conflicts) is rethrown as is, so Temporal
     * retries it. Any other 4xx, such as a 422 validation failure, fails the same way every time, so it becomes a
     * non-retryable {@code GitHubRejected} failure carrying the message with known secret values removed.
     */
    RuntimeException asFailure(GitHubException e) {
        if (retryable(e)) {
            return e;
        }
        String message = e.getMessage() == null ? "" : e.getMessage();
        for (String value : accounts.namedSecretValues().values()) {
            if (value != null && !value.isEmpty()) {
                message = message.replace(value, "[redacted]");
            }
        }
        return ApplicationFailure.newNonRetryableFailure(message, GITHUB_REJECTED, e.status());
    }

    static boolean retryable(GitHubException e) {
        int status = e.status();
        if (status < 400 || status >= 500 || e.isRateLimited()) {
            return true;
        }
        // Secondary rate limits are 403s that carry Retry-After or say so in the body.
        boolean secondaryLimit = status == 403 && (e.retryAfter() != null
                || (e.body() != null && e.body().toLowerCase(Locale.ROOT).contains("rate limit")));
        return secondaryLimit || status == 408 || status == 409 || status == 425 || status == 429;
    }

    // ---- helpers ----

    private void addLabel(String token, IssueRef issue, String label) {
        gh.ensureLabel(token, issue.repoFullName(), label, LABEL_COLORS.get(label));
        gh.addLabel(token, issue, label);
    }

    private static String labelFor(WorkStatus status) {
        return switch (status) {
            case READY -> LABEL_AUTO;
            case IN_PROGRESS, IN_REVIEW -> LABEL_WORKING;
            case NEEDS_HUMAN -> LABEL_NEEDS_HUMAN;
            case DONE -> null;
        };
    }

    private List<IssueRef> openBlockers(String token, IssueRef issue) {
        return gh.blockedBy(token, issue).stream().filter(Blocker::open).map(Blocker::issue).toList();
    }

    private Optional<ProjectItem> boardItem(String token, ProjectMeta meta, IssueRef issue) {
        IssueRef wanted = lower(issue);
        return gh.projectItems(token, meta).stream().filter(i -> i.issue().equals(wanted)).findFirst();
    }

    /** The comment's marker, when this account wrote it and it has the given type. */
    private static Optional<Marker> ownMarker(IssueComment cm, String viewer, MarkerType type) {
        if (cm.authorLogin() == null || !cm.authorLogin().equalsIgnoreCase(viewer)) {
            return Optional.empty();
        }
        return Markers.parse(cm.body()).filter(m -> m.type() == type);
    }

    private ProjectMeta projectMeta(String account, String token) {
        return projectMetaByAccount.computeIfAbsent(account, a -> {
            ProjectProperties p = accounts.get(a).project();
            return gh.projectMeta(token, p.owner(), p.number(), p.statusField());
        });
    }

    private String viewerLogin(String account, String token) {
        return viewerLoginByAccount.computeIfAbsent(account, a -> gh.viewerLogin(token));
    }

    private boolean hasWriteAccess(String token, String repo, String login) {
        String key = repo.toLowerCase(Locale.ROOT) + " " + login.toLowerCase(Locale.ROOT);
        Instant now = clock.instant();
        CachedAccess cached = writeAccess.get(key);
        if (cached != null && now.isBefore(cached.fetchedAt().plus(WRITE_ACCESS_TTL))) {
            return cached.allowed();
        }
        boolean allowed = gh.hasWriteAccess(token, repo, login);
        writeAccess.put(key, new CachedAccess(allowed, now));
        return allowed;
    }

    private static IssueRef lower(IssueRef ref) {
        return new IssueRef(ref.owner().toLowerCase(Locale.ROOT), ref.repo().toLowerCase(Locale.ROOT), ref.number());
    }

    private static String refText(IssueRef ref) {
        return ref.repoFullName() + "#" + ref.number();
    }
}
