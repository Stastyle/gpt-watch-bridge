package com.stastyle.gptwatchbridge;

import java.util.Locale;

/**
 * One parsed bridge command (action, target headset, timeout, options).
 * Pure Java: no Android types, so it is unit-tested on the JVM.
 */
public final class BridgeRequest {

    public enum Action { START, STOP, STATUS }

    public static final String EXTRA_ACTION = "action";
    public static final String EXTRA_ADDRESS = "address";
    public static final String EXTRA_TIMEOUT_MS = "timeout_ms";
    /** 0 = none, 1 = hold MODE_IN_COMMUNICATION + a silent voice track, 2 = also a voice recorder. */
    public static final String EXTRA_COMM_MODE = "comm_mode";
    /** After the link is up, inject KEYCODE_ASSIST (opens ChatGPT voice). */
    public static final String EXTRA_OPEN_CHATGPT = "open_chatgpt";

    public static final int DEFAULT_TIMEOUT_MS = 4000;
    public static final int MIN_TIMEOUT_MS = 500;
    public static final int MAX_TIMEOUT_MS = 20000;
    public static final int COMM_MODE_NONE = 0;
    public static final int COMM_MODE_TRACK = 1;
    public static final int COMM_MODE_TRACK_AND_RECORD = 2;
    public static final int DEFAULT_COMM_MODE = COMM_MODE_TRACK;
    public static final boolean DEFAULT_OPEN_CHATGPT = true;

    public final Action action;
    /** Upper-case, colon-separated Bluetooth address, or null for "pick a connected headset". */
    public final String address;
    /** How long to wait for the SCO link to come up, per attempt. */
    public final int timeoutMs;
    public final int commMode;
    public final boolean openChatgpt;

    BridgeRequest(Action action, String address, int timeoutMs, int commMode, boolean openChatgpt) {
        this.action = action;
        this.address = address;
        this.timeoutMs = timeoutMs;
        this.commMode = commMode;
        this.openChatgpt = openChatgpt;
    }

    /** Three-argument form: default communication mode, opens ChatGPT after start. */
    public static BridgeRequest parse(String action, String address, String timeout) {
        return parse(action, address, timeout, null, null);
    }

    /**
     * @param action      start | stop | status (case-insensitive; null or empty means status)
     * @param address     optional Bluetooth address in any common spelling
     * @param timeout     optional per-attempt timeout in ms (clamped to [500, 20000])
     * @param commMode    optional 0 | 1 | 2 (see {@link #EXTRA_COMM_MODE}); default 1
     * @param openChatgpt optional true | false; default true
     * @throws IllegalArgumentException for an unknown action, a malformed address or a bad number/boolean
     */
    public static BridgeRequest parse(String action, String address, String timeout, String commMode, String openChatgpt) {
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
            t = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, parseInt(timeout, EXTRA_TIMEOUT_MS)));
        }
        int cm = DEFAULT_COMM_MODE;
        if (commMode != null && !commMode.trim().isEmpty()) {
            cm = parseInt(commMode, EXTRA_COMM_MODE);
            if (cm < COMM_MODE_NONE || cm > COMM_MODE_TRACK_AND_RECORD) {
                throw new IllegalArgumentException(EXTRA_COMM_MODE + " must be 0, 1 or 2: " + commMode);
            }
        }
        boolean open = DEFAULT_OPEN_CHATGPT;
        if (openChatgpt != null && !openChatgpt.trim().isEmpty()) {
            switch (openChatgpt.trim().toLowerCase(Locale.ROOT)) {
                case "true": case "1": case "yes": open = true; break;
                case "false": case "0": case "no": open = false; break;
                default: throw new IllegalArgumentException(EXTRA_OPEN_CHATGPT + " must be true or false: " + openChatgpt);
            }
        }
        return new BridgeRequest(a, addr, t, cm, open);
    }

    private static int parseInt(String value, String name) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " is not a number: " + value);
        }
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
