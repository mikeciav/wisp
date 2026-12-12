package dev.mikeciav.wisp.agent;

import dev.mikeciav.wisp.model.UsageSnapshot;

public sealed interface StreamEvent {

    record Init(String sessionId) implements StreamEvent {}

    record RateLimit(UsageSnapshot usage) implements StreamEvent {}

    record Result(boolean isError, String text) implements StreamEvent {}

    record Other(String type) implements StreamEvent {}
}
