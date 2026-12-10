package dev.mikeciav.wisp.safety;

public enum MarkerType {
    HANDBACK, WAITING_ON, LIMIT_REACHED, INFRA_FAILURE, PAUSED, REPLY;

    public String wireName() {
        return name().toLowerCase().replace('_', '-');
    }

    public static MarkerType fromWireName(String wire) {
        for (MarkerType t : values()) {
            if (t.wireName().equals(wire)) {
                return t;
            }
        }
        return null;
    }
}
