package com.stastyle.gptwatchbridge;

import java.util.Locale;

/**
 * One parsed bridge command (action, target headset, timeout).
 * Pure Java: no Android types, so it is unit-tested on the JVM.
 */
public final class BridgeRequest {

    public enum Action { START, STOP, STATUS }

    public static final String EXTRA_ACTION = "action";
    public static final String EXTRA_ADDRESS = "address";
    public static final String EXTRA_TIMEOUT_MS = "timeout_ms";

    public static final int DEFAULT_TIMEOUT_MS = 4000;
    public static final int MIN_TIMEOUT_MS = 500;
    public static final int MAX_TIMEOUT_MS = 20000;

    public final Action action;
    /** Upper-case, colon-separated Bluetooth address, or null for "pick a connected headset". */
    public final String address;
    /** How long to wait for the SCO link to come up, per attempt. */
    public final int timeoutMs;

    BridgeRequest(Action action, String address, int timeoutMs) {
        this.action = action;
        this.address = address;
        this.timeoutMs = timeoutMs;
    }

    /**
     * @param action  start | stop | status (case-insensitive; null or empty means status)
     * @param address optional Bluetooth address in any common spelling
     * @param timeout optional per-attempt timeout in ms (clamped to [500, 20000])
     * @throws IllegalArgumentException for an unknown action, a malformed address or a non-numeric timeout
     */
    public static BridgeRequest parse(String action, String address, String timeout) {
        Action a;
        if (action == null || action.trim().isEmpty()) {
            a = Action.STATUS;
        } else {
            switch (action.trim().toLowerCase(Locale.ROOT)) {
                case "start": case "on": case "connect":
                    a = Action.START; break;
                case "stop": case "off": case "disconnect":
                    a = Action.STOP; break;
                case "status": case "state":
                    a = Action.STATUS; break;
                default:
                    throw new IllegalArgumentException("unknown action: " + action);
            }
        }
        String addr = normalizeAddress(address);
        int t = DEFAULT_TIMEOUT_MS;
        if (timeout != null && !timeout.trim().isEmpty()) {
            try {
                t = Integer.parseInt(timeout.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("timeout_ms is not a number: " + timeout);
            }
            t = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, t));
        }
        return new BridgeRequest(a, addr, t);
    }

    /**
     * Accepts "aa:bb:cc:dd:ee:ff", "AA-BB-CC-DD-EE-FF" or "AABBCCDDEEFF" and returns
     * "AA:BB:CC:DD:EE:FF". Null or blank gives null.
     */
    public static String normalizeAddress(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toUpperCase(Locale.ROOT).replace("-", ":");
        if (s.isEmpty()) return null;
        if (s.matches("[0-9A-F]{12}")) {
            StringBuilder b = new StringBuilder(17);
            for (int i = 0; i < 12; i += 2) {
                if (i > 0) b.append(":");
                b.append(s, i, i + 2);
            }
            s = b.toString();
        }
        if (!s.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}")) {
            throw new IllegalArgumentException("bad bluetooth address: " + raw);
        }
        return s;
    }

    public String actionName() {
        return action.name().toLowerCase(Locale.ROOT);
    }
}
