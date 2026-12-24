package hexacloud.core.utils.network;

import java.util.List;

/**
 * Allocation-free helpers for HTTP header name and connection-token checks
 * used on the proxy hot path.
 */
public final class HttpHeaderNames {

    private HttpHeaderNames() {
    }

    public static boolean isHopByHop(String name) {
        if (name == null) {
            return false;
        }
        switch (name.length()) {
            case 2:
                return name.equalsIgnoreCase("te");
            case 7:
                return name.equalsIgnoreCase("trailer") || name.equalsIgnoreCase("upgrade");
            case 10:
                return name.equalsIgnoreCase("connection") || name.equalsIgnoreCase("keep-alive");
            case 16:
                return name.equalsIgnoreCase("proxy-connection");
            case 17:
                return name.equalsIgnoreCase("transfer-encoding");
            case 18:
                return name.equalsIgnoreCase("proxy-authenticate");
            case 19:
                return name.equalsIgnoreCase("proxy-authorization");
            default:
                return false;
        }
    }

    public static boolean isConnectionHeaderToken(String headerName, List<String> connectionValues) {
        if (headerName == null || connectionValues == null || connectionValues.isEmpty()) {
            return false;
        }
        for (String value : connectionValues) {
            if (value == null) {
                continue;
            }
            int len = value.length();
            int start = 0;
            for (int i = 0; i <= len; i++) {
                if (i == len || value.charAt(i) == ',') {
                    int s = start;
                    int e = i;
                    while (s < e && value.charAt(s) <= ' ') {
                        s++;
                    }
                    while (e > s && value.charAt(e - 1) <= ' ') {
                        e--;
                    }
                    if (e - s == headerName.length() && value.regionMatches(true, s, headerName, 0, e - s)) {
                        return true;
                    }
                    start = i + 1;
                }
            }
        }
        return false;
    }

    public static boolean containsIgnoreCase(String value, String token) {
        if (value == null || token == null) {
            return false;
        }
        int max = value.length() - token.length();
        for (int i = 0; i <= max; i++) {
            if (value.regionMatches(true, i, token, 0, token.length())) {
                return true;
            }
        }
        return false;
    }
}
