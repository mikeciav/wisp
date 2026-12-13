package dev.mikeciav.wisp.agent;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueContext;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.Workspace;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class PromptBuilderTest {

    private static final IssueRef ISSUE = new IssueRef("acme", "app", 7);
    private static final Workspace WS = new Workspace("/srv/wisp/work/acme/app/7", "wisp/issue-7", "main", false);

    private static IssueContext ctx(List<IssueComment> comments, List<Blocker> notPlanned, String pauseSummary) {
        return new IssueContext(ISSUE, "Add retry to sync", "The sync job fails on {{title}} blips.", comments,
                notPlanned, pauseSummary);
    }

    @Test
    void includesTrustedCommentsAndNotPlannedNote() {
        var comments = List.of(
                new IssueComment(1, "mike", "Use exponential backoff.", Instant.parse("2026-12-01T10:00:00Z")),
                new IssueComment(2, "sam", "Cap it at 5 tries.", Instant.parse("2026-12-02T11:30:00Z")));
        var blockers = List.of(
                new Blocker(new IssueRef("acme", "app", 3), false, "not_planned"),
                new Blocker(new IssueRef("acme", "lib", 9), false, "not_planned"));

        String prompt = PromptBuilder.build(ctx(comments, blockers, null), WS);

        assertThat(prompt).contains("Add retry to sync");
        // Placeholder-like text inside the issue is left as written.
        assertThat(prompt).contains("The sync job fails on {{title}} blips.");
        assertThat(prompt).contains("**@mike** (2026-12-01):\nUse exponential backoff.");
        assertThat(prompt).contains("**@sam** (2026-12-02):\nCap it at 5 tries.");
        assertThat(prompt).contains("Note: #3 was closed as not planned, so its work never landed.");
        assertThat(prompt).contains("Note: acme/lib#9 was closed as not planned, so its work never landed.");
        assertThat(prompt).doesNotContain("{{issueRef}}", "{{comments}}", "{{blockerNotes}}", "{{resumeSection}}");
    }

    @Test
    void includesPauseSectionOnlyWhenResuming() {
        String fresh = PromptBuilder.build(ctx(List.of(), List.of(), null), WS);
        assertThat(fresh).doesNotContain("Where the last run left off");
        assertThat(fresh).doesNotContain("The branch already contains work in progress");

        String resumed = PromptBuilder.build(ctx(List.of(), List.of(), "Added RetryPolicy; tests remain."),
                new Workspace(WS.path(), WS.branch(), WS.baseBranch(), true));
        assertThat(resumed).contains("Where the last run left off");
        assertThat(resumed).contains("Added RetryPolicy; tests remain.");
        assertThat(resumed).contains("The branch already contains work in progress");
    }

    @Test
    void statesNoCommitNoPushRule() {
        String prompt = PromptBuilder.build(ctx(List.of(), List.of(), null), WS);

        assertThat(prompt).contains("Do not commit.").contains("Do not push.").contains("Do not call GitHub")
                .contains("`gh`");
        assertThat(prompt).contains("$WISP_RESULT");
        for (String field : List.of("status", "summary", "prTitle", "commitMessage", "handback")) {
            assertThat(prompt).contains("`" + field + "`");
        }
        assertThat(prompt).contains("\"done\"").contains("\"blocked\"");
        assertThat(prompt).contains("wisp/issue-7");
    }
}
