package hexacloud.core.utils.common;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JDK compatibility utilities for tests and production code — Java 8 variant.
 * <p>Uses only Java 8 APIs. {@link List#of}, {@link Set#of}, {@link Map#of}
 * and {@link Map#ofEntries} are unavailable before JDK 9 and are replaced
 * with unmodifiable collections backed by {@link Arrays#asList} or
 * {@link Collections#unmodifiable*}.</p>
 */
public final class JdkCompat {

    private JdkCompat() {
    }

    private static final Integer JDK_VERSION;

    static {
        String version = System.getProperty("java.version");
        JDK_VERSION = parseMajorVersion(version);
    }

    private static int parseMajorVersion(String version) {
        if (version == null || version.isEmpty()) {
            return 8;
        }
        if (version.startsWith("1.")) {
            int dot = version.indexOf('.', 2);
            if (dot < 0) {
                dot = version.length();
            }
            return Integer.parseInt(version.substring(2, dot));
        }
        int dot = version.indexOf('.');
        if (dot < 0) {
            dot = version.length();
        }
        return Integer.parseInt(version.substring(0, dot));
    }

    public static int currentVersion() {
        return JDK_VERSION;
    }

    public static boolean isJava8OrLower() {
        return JDK_VERSION <= 8;
    }

    public static boolean isJava17OrLower() {
        return JDK_VERSION <= 17;
    }

    public static boolean isJava21OrHigher() {
        return JDK_VERSION >= 21;
    }

    @SafeVarargs
    public static <T> List<T> immutableList(T... elements) {
        return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(elements)));
    }

    @SafeVarargs
    public static <T> Set<T> immutableSet(T... elements) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(elements)));
    }

    @SafeVarargs
    @SuppressWarnings("unchecked")
    public static <K, V> Map<K, V> immutableMap(Map.Entry<K, V>... entries) {
        Map<K, V> map = new HashMap<>();
        for (Map.Entry<K, V> entry : entries) {
            map.put(entry.getKey(), entry.getValue());
        }
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> immutableMap(K key, V value) {
        Map<K, V> map = new HashMap<>();
        map.put(key, value);
        return Collections.unmodifiableMap(map);
    }

    public static <K, V> Map<K, V> immutableMap(K k1, V v1, K k2, V v2) {
        Map<K, V> map = new HashMap<>();
        map.put(k1, v1);
        map.put(k2, v2);
        return Collections.unmodifiableMap(map);
    }

    public static boolean supportsHttpClient() {
        return JDK_VERSION >= 11;
    }

    public static boolean supportsVirtualThreads() {
        return JDK_VERSION >= 21;
    }
}
