package dev.mikeciav.wisp.model;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record IssueRef(String owner, String repo, int number) {

    private static final Pattern FORMAT = Pattern.compile("([^/#\\s]+)/([^/#\\s]+)#(\\d+)");

    public String repoFullName() {
        return owner + "/" + repo;
    }

    public String workflowId() {
        return "issue:" + owner + "/" + repo + "#" + number;
    }

    public static IssueRef parse(String text) {
        Matcher m = FORMAT.matcher(text == null ? "" : text);
        if (!m.matches()) {
            throw new IllegalArgumentException("Not an issue reference (owner/repo#n): " + text);
        }
        return new IssueRef(m.group(1), m.group(2), Integer.parseInt(m.group(3)));
    }
}
