package hexacloud.core.model;

/**
 * Standard telemetry request parameter names.
 */
public enum TelemetryParameter {
    CPU("cpu"),
    RAM("ram"),
    LANGUAGE("language"),
    LANG("lang"),
    LATENCY("latency"),
    STATUS("status"),
    EVENT("event"),
    PROTOCOL("protocol"),
    FORMAT("format"),
    HOST("host"),
    PORT("port"),
    TOKEN("token");

    private final String key;

    TelemetryParameter(String key) {
        this.key = key;
    }

    public String getKey() {
        return key;
    }

    /**
     * Allocates nothing to normalize the key: trims ASCII whitespace and matches
     * case-insensitively against the fixed parameter names using a switch on length.
     */
    public static TelemetryParameter fromKey(String key) {
        if (key == null) {
            return null;
        }
        int start = 0;
        int end = key.length();
        while (start < end && key.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && key.charAt(end - 1) <= ' ') {
            end--;
        }
        int len = end - start;
        if (len <= 0) {
            return null;
        }
        switch (len) {
            case 3:
                if (equalsIgnoreCase(key, start, "cpu")) return CPU;
                if (equalsIgnoreCase(key, start, "ram")) return RAM;
                return null;
            case 4:
                if (equalsIgnoreCase(key, start, "lang")) return LANG;
                if (equalsIgnoreCase(key, start, "host")) return HOST;
                if (equalsIgnoreCase(key, start, "port")) return PORT;
                return null;
            case 5:
                if (equalsIgnoreCase(key, start, "event")) return EVENT;
                if (equalsIgnoreCase(key, start, "token")) return TOKEN;
                return null;
            case 6:
                if (equalsIgnoreCase(key, start, "status")) return STATUS;
                if (equalsIgnoreCase(key, start, "format")) return FORMAT;
                return null;
            case 7:
                return equalsIgnoreCase(key, start, "latency") ? LATENCY : null;
            case 8:
                if (equalsIgnoreCase(key, start, "language")) return LANGUAGE;
                if (equalsIgnoreCase(key, start, "protocol")) return PROTOCOL;
                return null;
            default:
                return null;
        }
    }

    private static boolean equalsIgnoreCase(String value, int offset, String lowerExpected) {
        int len = lowerExpected.length();
        if (offset + len > value.length()) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(offset + i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + ('a' - 'A'));
            }
            if (c != lowerExpected.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
