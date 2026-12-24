package hexacloud.core.cluster;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import hexacloud.core.model.TelemetryParameter;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.common.StrUtils;

/**
 * Data carrier class that handles parsing raw telemetry input parameters.
 *
 * <p>Parsing scans the raw argument string directly instead of using regular
 * expressions or splitting the whole payload into intermediate arrays. The
 * event attribute map is only allocated when at least one extra attribute is
 * present.</p>
 */
public class TelemetryRequest {
    private String host;

    private int port;

    private Double cpu;

    private Double ram;

    private String lang;

    private Integer latency;

    private String statusStr;

    private String eventName;

    private String eventProtocol;

    private String eventFormat;

    private Map<String, String> eventAttributes;

    private TelemetryRequest() {}

    /**
     * Parses raw telemetry argument string into a structured request object.
     */
    public static TelemetryRequest parse(String clusterName, String args) {
        TelemetryRequest req = new TelemetryRequest();
        if (args == null) {
            return req;
        }
        int len = args.length();
        int firstNonWs = 0;
        while (firstNonWs < len && args.charAt(firstNonWs) <= ' ') {
            firstNonWs++;
        }
        if (firstNonWs >= len) {
            return req;
        }

        boolean keyValueMode = args.indexOf('&') >= 0 || containsHostKey(args);
        if (keyValueMode) {
            req.parseKeyValuePairs(clusterName, args);
        } else {
            req.parsePositional(clusterName, args);
        }
        return req;
    }

    private static boolean containsHostKey(String args) {
        int idx = args.indexOf("host=");
        if (idx >= 0) {
            return true;
        }
        // Case-insensitive scan without allocating a lower-case copy.
        int len = args.length();
        for (int i = 0; i <= len - 5; i++) {
            if (args.regionMatches(true, i, "host=", 0, 5)) {
                return true;
            }
        }
        return false;
    }

    private void parseKeyValuePairs(String clusterName, String args) {
        int len = args.length();
        int pos = 0;
        while (pos <= len) {
            int amp = args.indexOf('&', pos);
            int end = amp >= 0 ? amp : len;
            int eq = args.indexOf('=', pos);
            if (eq > pos && eq < end) {
                String key = normalizeKey(args, pos, eq);
                String val = decodeValue(args, eq + 1, end);
                parseParameter(clusterName, key, val);
            }
            if (amp < 0) {
                break;
            }
            pos = amp + 1;
        }
    }

    private void parsePositional(String clusterName, String args) {
        int len = args.length();
        int pos = 0;
        // Token 1: host
        while (pos < len && args.charAt(pos) <= ' ') pos++;
        int tokenStart = pos;
        while (pos < len && args.charAt(pos) > ' ') pos++;
        if (tokenStart == pos) {
            return;
        }
        this.host = decodeValue(args, tokenStart, pos);

        // Token 2: port
        while (pos < len && args.charAt(pos) <= ' ') pos++;
        tokenStart = pos;
        while (pos < len && args.charAt(pos) > ' ') pos++;
        if (tokenStart == pos) {
            return;
        }
        String portToken = decodeValue(args, tokenStart, pos);
        try {
            this.port = Integer.parseInt(portToken);
        } catch (NumberFormatException e) {
            DebugUtils.error(clusterName, null, "Failed to parse port parameter: " + portToken, e);
        }

        // Remaining tokens: key=value
        while (pos < len) {
            while (pos < len && args.charAt(pos) <= ' ') pos++;
            tokenStart = pos;
            while (pos < len && args.charAt(pos) > ' ') pos++;
            if (tokenStart == pos) {
                break;
            }
            int eq = args.indexOf('=', tokenStart);
            if (eq <= tokenStart || eq >= pos) {
                continue;
            }
            String key = normalizeKey(args, tokenStart, eq);
            String val = decodeValue(args, eq + 1, pos);
            parseParameter(clusterName, key, val);
        }
    }

    private static String normalizeKey(String s, int start, int end) {
        while (start < end && s.charAt(start) <= ' ') start++;
        while (end > start && s.charAt(end - 1) <= ' ') end--;
        boolean needsLower = false;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                needsLower = true;
                break;
            }
        }
        if (!needsLower) {
            return s.substring(start, end);
        }
        char[] chars = new char[end - start];
        for (int i = 0; i < chars.length; i++) {
            char c = s.charAt(start + i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + ('a' - 'A'));
            }
            chars[i] = c;
        }
        return new String(chars);
    }

    /**
     * Decodes '+' and "%20" as spaces (matching the previous URL-ish decoding)
     * and trims ASCII whitespace without compiling regexes.
     */
    private static String decodeValue(String s, int start, int end) {
        while (start < end && s.charAt(start) <= ' ') start++;
        while (end > start && s.charAt(end - 1) <= ' ') end--;
        StringBuilder sb = null;
        int copiedUntil = start;
        int i = start;
        while (i < end) {
            char c = s.charAt(i);
            if (c == '+' || (c == '%' && i + 2 < end && s.charAt(i + 1) == '2' && s.charAt(i + 2) == '0')) {
                if (sb == null) {
                    sb = new StringBuilder(end - start);
                }
                if (i > copiedUntil) {
                    sb.append(s, copiedUntil, i);
                }
                sb.append(' ');
                i += (c == '+') ? 1 : 3;
                copiedUntil = i;
            } else {
                i++;
            }
        }
        String result;
        if (sb == null) {
            result = s.substring(start, end);
        } else {
            if (copiedUntil < end) {
                sb.append(s, copiedUntil, end);
            }
            result = sb.toString();
        }
        return trimAscii(result);
    }

    private static String trimAscii(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) <= ' ') start++;
        while (end > start && value.charAt(end - 1) <= ' ') end--;
        if (start == 0 && end == value.length()) {
            return value;
        }
        return value.substring(start, end);
    }

    private void parseParameter(String clusterName, String key, String val) {
        TelemetryParameter telemetryParam = TelemetryParameter.fromKey(key);
        collectEventAttribute(key, val, telemetryParam);
        if (telemetryParam == null) {
            return;
        }
        try {
            switch (telemetryParam) {
                case HOST:
                    this.host = val;
                    break;
                case PORT:
                    this.port = Integer.parseInt(val);
                    break;
                case CPU:
                    this.cpu = Double.parseDouble(val);
                    break;
                case RAM:
                    this.ram = Double.parseDouble(val);
                    break;
                case LANGUAGE:
                case LANG:
                    this.lang = val;
                    break;
                case LATENCY:
                    this.latency = Integer.parseInt(val);
                    break;
                case STATUS:
                    this.statusStr = val;
                    break;
                case EVENT:
                    this.eventName = val;
                    break;
                case PROTOCOL:
                    this.eventProtocol = val;
                    break;
                case FORMAT:
                    this.eventFormat = val;
                    break;
                case TOKEN:
                    break;
            }
        } catch (Exception e) {
            DebugUtils.error(clusterName, null, "Failed to parse telemetry parameter: key=" + key + ", value=" + val, e);
        }
    }

    private void collectEventAttribute(String key, String value, TelemetryParameter param) {
        if (StrUtils.isBlank(key)) {
            return;
        }
        if (param == TelemetryParameter.HOST
            || param == TelemetryParameter.PORT
            || param == TelemetryParameter.EVENT
            || param == TelemetryParameter.PROTOCOL
            || param == TelemetryParameter.FORMAT
            || param == TelemetryParameter.TOKEN) {
            return;
        }
        if (this.eventAttributes == null) {
            this.eventAttributes = new LinkedHashMap<>();
        }
        this.eventAttributes.put(key, value);
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public Double getCpu() {
        return cpu;
    }

    public Double getRam() {
        return ram;
    }

    public String getLang() {
        return lang;
    }

    public Integer getLatency() {
        return latency;
    }

    public String getStatusStr() {
        return statusStr;
    }

    public String getEventName() {
        return eventName;
    }

    public String getEventProtocol() {
        return eventProtocol;
    }

    public String getEventFormat() {
        return eventFormat;
    }

    public Map<String, String> getEventAttributes() {
        return eventAttributes != null ? eventAttributes : Collections.<String, String>emptyMap();
    }
}
