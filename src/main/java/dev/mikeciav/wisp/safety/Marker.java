package dev.mikeciav.wisp.safety;

import java.util.Map;

/** Attribute values never contain spaces. */
public record Marker(MarkerType type, Map<String, String> attrs) {}
