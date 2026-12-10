package dev.mikeciav.wisp.model;

import java.time.Instant;

public record IssueComment(long id, String authorLogin, String body, Instant createdAt) {}
