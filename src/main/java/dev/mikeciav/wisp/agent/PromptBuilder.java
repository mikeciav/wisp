package dev.mikeciav.wisp.agent;

import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.Workspace;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Builds the agent's prompt from {@code prompts/issue.md}. Pure: the same inputs always give the same prompt,
 * so a workflow can call it directly.
 */
public final class PromptBuilder {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(\\w+)}}");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);
    private static final String TEMPLATE = load();
    /** A {@code <} that would open or close one of the tags that fence GitHub text, with or without spaces. */
    private static final Pattern FENCE_TAG = Pattern.compile(
            "<(?=\\s*/?\\s*(?:issue-title|issue-body|comment|previous-run-summary)(?=[\\s/>]))",
            Pattern.CASE_INSENSITIVE);

    private PromptBuilder() {}

    public static String build(IssueContext ctx, Workspace ws) {
        Map<String, String> values = Map.of(
                "issueRef", ctx.issue().repoFullName() + "#" + ctx.issue().number(),
                "branch", ws.branch(),
                "title", untrusted(nullToEmpty(ctx.title()).strip()),
                "body", isBlank(ctx.body()) ? "(The issue has no description.)" : untrusted(ctx.body().strip()),
                "comments", comments(ctx),
                "blockerNotes", blockerNotes(ctx),
                "resumeSection", resumeSection(ctx));
        // One pass, so placeholder-like text inside the issue or comments is never substituted.
        Matcher m = PLACEHOLDER.matcher(TEMPLATE);
        return m.replaceAll(r -> {
            String value = values.get(r.group(1));
            if (value == null) {
                throw new IllegalStateException("prompts/issue.md has an unknown placeholder: " + r.group());
            }
            return Matcher.quoteReplacement(value);
        });
    }

    private static String comments(IssueContext ctx) {
        if (ctx.trustedComments().isEmpty()) {
            return "";
        }
        return ctx.trustedComments().stream()
                .map(PromptBuilder::comment)
                .collect(Collectors.joining("\n\n")) + "\n\n";
    }

    private static String comment(IssueComment c) {
        String date = c.createdAt() == null ? "unknown date" : DATE.format(c.createdAt());
        return "<comment author=\"" + attribute(c.authorLogin()) + "\" date=\"" + date + "\">\n"
                + untrusted(nullToEmpty(c.body()).strip()) + "\n</comment>";
    }

    private static String blockerNotes(IssueContext ctx) {
        if (ctx.notPlannedBlockers().isEmpty()) {
            return "";
        }
        return ctx.notPlannedBlockers().stream()
                .map(b -> "Note: " + shortRef(ctx.issue(), b) + " was closed as not planned, so its work never landed.")
                .collect(Collectors.joining("\n")) + "\n\n";
    }

    /** {@code #N} for a blocker in the same repo, {@code owner/repo#N} for one elsewhere. */
    private static String shortRef(IssueRef issue, Blocker b) {
        IssueRef ref = b.issue();
        boolean sameRepo = ref.repoFullName().equalsIgnoreCase(issue.repoFullName());
        return (sameRepo ? "" : ref.repoFullName()) + "#" + ref.number();
    }

    private static String resumeSection(IssueContext ctx) {
        if (isBlank(ctx.pauseSummary())) {
            return "";
        }
        return "## Where the last run left off\n\n<previous-run-summary>\n" + untrusted(ctx.pauseSummary().strip())
                + "\n</previous-run-summary>\n\n"
                + "The branch already contains work in progress from that run. Review it and continue from there "
                + "rather than starting over.\n\n";
    }

    /** GitHub text with every fence tag defused, so it cannot end its block early or open a fake one. */
    static String untrusted(String text) {
        return FENCE_TAG.matcher(text).replaceAll("&lt;");
    }

    private static String attribute(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String load() {
        try (InputStream in = PromptBuilder.class.getResourceAsStream("/prompts/issue.md")) {
            if (in == null) {
                throw new IllegalStateException("prompts/issue.md is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read prompts/issue.md", e);
        }
    }
}
