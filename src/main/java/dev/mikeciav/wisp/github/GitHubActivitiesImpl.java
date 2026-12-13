package dev.mikeciav.wisp.github;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.ProjectProperties;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.github.GitHubGateway.Issue;
import dev.mikeciav.wisp.github.GitHubGateway.ProjectItem;
import dev.mikeciav.wisp.github.GitHubGateway.PullRequest;
import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.Candidate;
import dev.mikeciav.wisp.model.Eligibility;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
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
    private static final List<String> STATUS_LABELS = List.of(LABEL_AUTO, LABEL_WORKING, LABEL_NEEDS_HUMAN);
    private static final Map<String, String> LABEL_COLORS = Map.of(
            LABEL_AUTO, "1d76db",
            LABEL_WORKING, "fbca04",
            LABEL_NEEDS_HUMAN, "d93f0b",
            LABEL_PAUSED, "c5def5");

    static final String REPO_CONFIG_PATH = ".wisp.yml";
    static final String IN_PROGRESS_PREFIX = "[In Progress] ";

    /** GitHub caps comment and PR bodies at 65,536 characters; this leaves headroom. */
    static final int MAX_BODY_CHARS = 60_000;
    static final String TRUNCATED_NOTICE = "\n\n(truncated)";

    static final Duration WRITE_ACCESS_TTL = Duration.ofHours(24);

    /** An {@code @} that would start a user or team mention; emails such as a@b.com are left alone. */
    private static final Pattern MENTION = Pattern.compile("(?<![\\w@])@(?=[A-Za-z0-9])");
    private static final String ZERO_WIDTH_SPACE = "​";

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
                if (item.open() && ready.equals(item.status())) {
                    found.computeIfAbsent(item.issue(), r -> EnumSet.noneOf(TriggerSignal.class));
                }
            }
            found.forEach((ref, signals) -> {
                if (onBoard.contains(ref)) {
                    signals.add(TriggerSignal.PROJECT);
                }
            });
        }

        List<Candidate> out = new ArrayList<>();
        found.forEach((ref, signals) -> out.add(new Candidate(ref, account, signals)));
        return out;
    }

    @Override
    public Eligibility checkEligibility(Candidate c) {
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
    }

    @Override
    public void postWaitingOnOnce(IssueRef issue, String account, List<IssueRef> blockers) {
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
                post(token, issue, new Marker(MarkerType.WAITING_ON, Map.of("blocker", key)),
                        "Waiting on " + key + ". Work on this issue starts once it is closed.");
            }
        }
    }

    @Override
    public void markCapReached(Candidate c) {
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
    }

    // ---- status ----

    @Override
    public void setStatus(IssueRef issue, String account, Set<TriggerSignal> signals, WorkStatus status) {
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
    }

    @Override
    public void setPaused(IssueRef issue, String account, boolean paused) {
        String token = accounts.githubToken(account);
        if (paused) {
            addLabel(token, issue, LABEL_PAUSED);
        } else {
            gh.removeLabel(token, issue, LABEL_PAUSED);
        }
    }

    @Override
    public boolean stillPaused(IssueRef issue, String account, Set<TriggerSignal> signals) {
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
                    .map(i -> inProgress.equals(i.status()))
                    .orElse(false);
        }
        return true;
    }

    // ---- reads ----

    @Override
    public List<IssueRef> openBlockers(IssueRef issue, String account) {
        return openBlockers(accounts.githubToken(account), issue);
    }

    @Override
    public RepoConfig readRepoConfig(IssueRef issue, String account) {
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
    }

    @Override
    public IssueContext loadIssueContext(IssueRef issue, String account, String pauseSummary) {
        String token = accounts.githubToken(account);
        Issue current = gh.getIssue(token, issue);
        List<IssueComment> trusted = gh.listComments(token, issue).stream()
                .filter(cm -> cm.authorLogin() != null && hasWriteAccess(token, issue.repoFullName(), cm.authorLogin()))
                .toList();
        List<Blocker> notPlanned = gh.blockedBy(token, issue).stream()
                .filter(b -> !b.open() && "not_planned".equals(b.stateReason()))
                .toList();
        return new IssueContext(issue, current.title(), current.body(), trusted, notPlanned, pauseSummary);
    }

    // ---- writes with agent text ----

    @Override
    public void postComment(IssueRef issue, String account, Marker marker, String text) {
        post(accounts.githubToken(account), issue, marker, text);
    }

    @Override
    public PublishedPr publishPullRequest(IssueRef issue, String account, Workspace ws, String title, String body,
                                          boolean inProgress) {
        String safeTitle = neutralizeMentions(title == null ? "" : title.strip());
        String finalTitle = inProgress ? IN_PROGRESS_PREFIX + safeTitle : safeTitle;
        String suffix = "\n\nCloses #" + issue.number();
        String finalBody = fit(neutralizeMentions(body == null ? "" : body), MAX_BODY_CHARS - suffix.length()) + suffix;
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

    /** {@code text} cut to at most {@code budget} characters, ending with a notice when cut. */
    static String fit(String text, int budget) {
        if (text.length() <= budget) {
            return text;
        }
        int end = Math.max(0, budget - TRUNCATED_NOTICE.length());
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + TRUNCATED_NOTICE;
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
