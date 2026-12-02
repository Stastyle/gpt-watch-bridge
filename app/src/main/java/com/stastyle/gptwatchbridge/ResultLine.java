package com.stastyle.gptwatchbridge;

/**
 * The one-line, grep-friendly result the bridge writes to logcat (tag GptWatchBridge) and to
 * files/last_result.txt, e.g.
 * {@code RESULT action=start ok=true method=voice_recognition device=AA:BB:CC:DD:EE:FF name="Galaxy Watch" sco_on=true}
 * Values with spaces or special characters are double-quoted; null values are skipped.
 */
public final class ResultLine {

    private final StringBuilder sb = new StringBuilder("RESULT");

    private ResultLine() {}

    public static ResultLine of(String action, boolean ok) {
        return new ResultLine().put("action", action).put("ok", ok);
    }

    public ResultLine put(String key, Object value) {
        if (value == null) return this;
        sb.append(" ").append(key).append("=").append(quote(String.valueOf(value)));
        return this;
    }

    static String quote(String v) {
        if (!v.isEmpty() && v.matches("[A-Za-z0-9_.:;|/\\-]+")) return v;
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"";
    }

    @Override
    public String toString() {
        return sb.toString();
    }
}
