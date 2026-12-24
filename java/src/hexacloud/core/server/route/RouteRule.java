package hexacloud.core.server.route;

import hexacloud.core.utils.common.DebugUtils;

public class RouteRule {
    private static final int KIND_ALL = 0;

    private static final int KIND_PREFIX = 1;

    private static final int KIND_SINGLE_LEVEL = 2;

    private static final int KIND_EXACT = 3;

    private final String host;

    private final String pathPattern;

    private final String clusterName;

    private final String targetPath;

    private final int pathKind;

    private final String pathPrefix;

    private final String rewritePrefix;

    public RouteRule(String host, String pathPattern, String clusterName) {
        this(host, pathPattern, clusterName, null);
    }

    public RouteRule(String host, String pathPattern, String clusterName, String targetPath) {
        this.host = normalizeHost(host);
        this.pathPattern = pathPattern;
        this.clusterName = clusterName;
        this.targetPath = normalizeTargetPath(targetPath);
        String rewritePrefixValue = null;
        if (pathPattern != null && pathPattern.endsWith("/**")) {
            rewritePrefixValue = pathPattern.substring(0, pathPattern.length() - 3);
        } else if (pathPattern != null && pathPattern.endsWith("/*")) {
            rewritePrefixValue = pathPattern.substring(0, pathPattern.length() - 2);
        }
        this.rewritePrefix = rewritePrefixValue;

        if (pathPattern == null || pathPattern.equals("/**") || pathPattern.equals("/*")) {
            this.pathKind = KIND_ALL;
            this.pathPrefix = null;
        } else if (pathPattern.endsWith("/**")) {
            this.pathKind = KIND_PREFIX;
            this.pathPrefix = rewritePrefixValue;
        } else if (pathPattern.endsWith("/*")) {
            this.pathKind = KIND_SINGLE_LEVEL;
            this.pathPrefix = rewritePrefixValue;
        } else {
            this.pathKind = KIND_EXACT;
            this.pathPrefix = pathPattern;
        }
        DebugUtils.info("[RouteRule] New RouteRule: " + this);
    }

    public String getHost() { 
        return host; 
    }

    public String getPathPattern() { 
        return pathPattern; 
    }

    public String getClusterName() { 
        return clusterName; 
    }

    public String getTargetPath() {
        return targetPath;
    }

    public boolean matches(String requestHost, String requestPath) {
        if (this.host != null && !"*".equals(this.host)) {
            if (!hostMatches(requestHost, this.host)) {
                return false;
            }
        }

        if (requestPath == null) {
            return false;
        }

        switch (pathKind) {
            case KIND_ALL:
                return true;
            case KIND_PREFIX:
                return matchesPrefix(requestPath, pathPrefix);
            case KIND_SINGLE_LEVEL:
                return matchesSingleLevel(requestPath, pathPrefix);
            default:
                return requestPath.equals(pathPattern);
        }
    }

    private static boolean matchesPrefix(String requestPath, String prefix) {
        int prefixLength = prefix.length();
        if (requestPath.length() == prefixLength) {
            return requestPath.equals(prefix);
        }
        if (requestPath.length() == prefixLength + 1
                && requestPath.charAt(prefixLength) == '/'
                && requestPath.startsWith(prefix)) {
            return true;
        }
        return requestPath.length() > prefixLength
                && requestPath.charAt(prefixLength) == '/'
                && requestPath.startsWith(prefix);
    }

    private static boolean matchesSingleLevel(String requestPath, String prefix) {
        int prefixLength = prefix.length();
        if (requestPath.length() == prefixLength
                && requestPath.startsWith(prefix)) {
            return true;
        }
        if (requestPath.length() == prefixLength + 1
                && requestPath.charAt(prefixLength) == '/'
                && requestPath.startsWith(prefix)) {
            return true;
        }
        if (requestPath.length() <= prefixLength
                || requestPath.charAt(prefixLength) != '/'
                || !requestPath.startsWith(prefix)) {
            return false;
        }
        int remainderStart = prefixLength + 1;
        return requestPath.indexOf('/', remainderStart) < 0;
    }

    private static boolean hostMatches(String requestHost, String expectedHost) {
        if (requestHost == null) {
            return false;
        }
        int expectedLength = expectedHost.length();
        if (requestHost.equalsIgnoreCase(expectedHost)) {
            return true;
        }
        if (requestHost.length() <= expectedLength + 1
                || requestHost.charAt(expectedLength) != ':'
                || !requestHost.regionMatches(true, 0, expectedHost, 0, expectedLength)) {
            return false;
        }
        for (int i = expectedLength + 1; i < requestHost.length(); i++) {
            char c = requestHost.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String normalizeHost(String value) {
        if (value == null) {
            return null;
        }
        int length = value.length();
        int colon = value.lastIndexOf(':');
        if (colon <= 0 || colon == length - 1) {
            return value;
        }
        for (int i = colon + 1; i < length; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return value;
            }
        }
        if (value.charAt(0) == '[' && value.indexOf(']') < colon) {
            return value.substring(0, colon);
        }
        if (value.indexOf(':') != colon) {
            return value;
        }
        return value.substring(0, colon);
    }

    public String rewritePath(String requestPath) {
        if (targetPath == null) {
            return "/";
        }
        if (requestPath == null || pathPattern == null) {
            return targetPath;
        }

        String remainder = "";
        if (rewritePrefix != null) {
            remainder = extractRemainder(requestPath, rewritePrefix);
        }

        return joinPaths(targetPath, remainder);
    }

    private static String extractRemainder(String requestPath, String prefix) {
        if (prefix == null || prefix.isEmpty() || prefix.equals("/")) {
            return requestPath;
        }
        int prefixLength = prefix.length();
        if (requestPath.equals(prefix)) {
            return "";
        }
        if (requestPath.length() == prefixLength + 1
                && requestPath.charAt(prefixLength) == '/'
                && requestPath.startsWith(prefix)) {
            return "";
        }
        if (requestPath.length() > prefixLength
                && requestPath.charAt(prefixLength) == '/'
                && requestPath.startsWith(prefix)) {
            return requestPath.substring(prefix.length());
        }
        return "";
    }

    private static String joinPaths(String basePath, String remainder) {
        String base = basePath != null ? basePath : "/";
        if (remainder == null || remainder.isEmpty() || remainder.equals("/")) {
            return base;
        }
        if (base.equals("/")) {
            return remainder.startsWith("/") ? remainder : "/" + remainder;
        }
        return base + (remainder.startsWith("/") ? remainder : "/" + remainder);
    }

    private static String normalizeTargetPath(String path) {
        if (path == null) {
            return null;
        }
        String trimmed = path.trim();
        if (trimmed.isEmpty() || trimmed.equals("/")) {
            return "/";
        }
        String normalized = trimmed.startsWith("/") ? trimmed : "/" + trimmed;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    @Override
    public String toString() {
        return "RouteRule{" +
                "host='" + host + '\'' +
                ", pathPattern='" + pathPattern + '\'' +
                ", targetClusterName='" + clusterName + '\'' +
                ", targetPath='" + targetPath + '\'' +
                '}';
    }
}
