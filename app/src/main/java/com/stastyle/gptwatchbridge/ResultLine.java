package com.stastyle.gptwatchbridge;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The one-line, grep-friendly result the bridge writes to logcat (tag GptWatchBridge) and to
 * files/last_result.txt, e.g.
 * {@code RESULT action=start ok=true method=voice_recognition device=AA:BB:CC:DD:EE:FF name="Galaxy Watch" sco_on=true}
 * Values with spaces or special characters are double-quoted; null values are skipped.
 * {@link #parse(String)} reads such a line back (used across the Shizuku user-service binder).
 */
public final class ResultLine {

    private final Map<String, String> values = new LinkedHashMap<>();

    private ResultLine() {}

    public static ResultLine of(String action, boolean ok) {
        return new ResultLine().put("action", action).put("ok", ok);
    }

    public ResultLine put(String key, Object value) {
        if (value == null) return this;
        values.put(key, String.valueOf(value));
        return this;
    }

    public String get(String key) {
        return values.get(key);
    }

    public boolean ok() {
        return "true".equals(values.get("ok"));
    }

    public String action() {
        return values.get("action");
    }

    /** Parses a line produced by {@link #toString()}; unknown text yields ok=false, reason=unparsable. */
    public static ResultLine parse(String line) {
        ResultLine r = new ResultLine();
        if (line == null || !line.startsWith("RESULT")) {
            return r.put("ok", false).put("reason", "unparsable").put("raw", line);
        }
        int i = "RESULT".length();
        int n = line.length();
        while (i < n) {
            while (i < n && line.charAt(i) == ' ') i++;
            int eq = line.indexOf('=', i);
            if (eq < 0) break;
            String key = line.substring(i, eq);
            i = eq + 1;
            StringBuilder v = new StringBuilder();
            if (i < n && line.charAt(i) == '"') {
                i++;
                while (i < n) {
                    char c = line.charAt(i++);
                    if (c == '\\' && i < n) {
                        v.append(line.charAt(i++));
                    } else if (c == '"') {
                        break;
                    } else {
                        v.append(c);
                    }
                }
            } else {
                while (i < n && line.charAt(i) != ' ') v.append(line.charAt(i++));
            }
            r.values.put(key, v.toString());
        }
        return r;
    }

    static String quote(String v) {
        if (!v.isEmpty() && v.matches("[A-Za-z0-9_.:;|/\\-]+")) return v;
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"";
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("RESULT");
        for (Map.Entry<String, String> e : values.entrySet()) {
            sb.append(" ").append(e.getKey()).append("=").append(quote(e.getValue()));
        }
        return sb.toString();
    }
}
