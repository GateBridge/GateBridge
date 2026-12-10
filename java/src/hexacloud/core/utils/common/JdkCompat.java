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
 * JDK compatibility utilities for tests and production code.
 *
 * <p>Provides alternatives for APIs introduced after Java 8, allowing tests and
 * production code to run on JDK 8, 17 and 21 profiles without relying on features
 * unavailable in older versions.</p>
 *
 * <ul>
 *   <li>{@link #currentVersion()} - detects the JDK version at runtime</li>
 *   <li>{@link #isJava8OrLower()}, {@link #isJava17OrLower()}, {@link #isJava21OrHigher()}</li>
 *   <li>{@link #immutableList(Object...)}, {@link #immutableSet(Object...)}, {@link #immutableMap(Object, Object, Object...)}</li>
 *   <li>Alternatives to {@code List.of}, {@link Set#of}, {@link Map#of} for Java 8</li>
 * </ul>
 *
 * @since 1.4.9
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
        // Legacy format: "1.8.0_x" -> major = 8
        // New format (JEP 223): "21.0.5" or "25.0.5.1" -> major = 21 / 25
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

    /**
     * Returns the major JDK version detected at runtime.
     *
     * @return major version (e.g. 8, 17, 21, 25)
     */
    public static int currentVersion() {
        return JDK_VERSION;
    }

    /**
     * {@code true} if running on JDK 8 or lower.
     */
    public static boolean isJava8OrLower() {
        return JDK_VERSION <= 8;
    }

    /**
     * {@code true} if running on JDK 17 or lower.
     */
    public static boolean isJava17OrLower() {
        return JDK_VERSION <= 17;
    }

    /**
     * {@code true} if running on JDK 21 or higher.
     */
    public static boolean isJava21OrHigher() {
        return JDK_VERSION >= 21;
    }

    /**
     * Creates an immutable list compatible with all supported JDK versions.
     * <p>On Java 9+ delegates to {@link List#of}; on Java 8 returns an
     * unmodifiable list via {@link Collections#unmodifiableList}.</p>
     *
     * @param elements list elements
     * @param <T> element type
     * @return immutable list
     */
    @SafeVarargs
    public static <T> List<T> immutableList(T... elements) {
        if (isJava8OrLower()) {
            return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(elements)));
        }
        return List.of(elements);
    }

    /**
     * Creates an immutable set compatible with all supported JDK versions.
     * <p>On Java 9+ delegates to {@link Set#of}; on Java 8 returns an
     * unmodifiable set via {@link Collections#unmodifiableSet}.</p>
     *
     * @param elements set elements
     * @param <T> element type
     * @return immutable set
     */
    @SafeVarargs
    public static <T> Set<T> immutableSet(T... elements) {
        if (isJava8OrLower()) {
            return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(elements)));
        }
        return Set.of(elements);
    }

    /**
     * Creates an immutable map compatible with all supported JDK versions.
     * <p>On Java 9+ delegates to {@link Map#of} (up to 10 entries) or
     * {@link Map#ofEntries}; on Java 8 returns an unmodifiable map.</p>
     *
     * @param entries key-value pairs (must be even number of arguments)
     * @param <K> key type
     * @param <V> value type
     * @return immutable map
     */
    @SafeVarargs
    @SuppressWarnings("unchecked")
    public static <K, V> Map<K, V> immutableMap(Map.Entry<K, V>... entries) {
        if (isJava8OrLower()) {
            Map<K, V> map = new HashMap<>();
            for (Map.Entry<K, V> entry : entries) {
                map.put(entry.getKey(), entry.getValue());
            }
            return Collections.unmodifiableMap(map);
        }
        return Map.ofEntries(entries);
    }

    /**
     * Creates an immutable map with a single entry, compatible with all JDK versions.
     */
    public static <K, V> Map<K, V> immutableMap(K key, V value) {
        if (isJava8OrLower()) {
            Map<K, V> map = new HashMap<>();
            map.put(key, value);
            return Collections.unmodifiableMap(map);
        }
        return Map.of(key, value);
    }

    /**
     * Creates an immutable map with two entries, compatible with all JDK versions.
     */
    public static <K, V> Map<K, V> immutableMap(K k1, V v1, K k2, V v2) {
        if (isJava8OrLower()) {
            Map<K, V> map = new HashMap<>();
            map.put(k1, v1);
            map.put(k2, v2);
            return Collections.unmodifiableMap(map);
        }
        return Map.of(k1, v1, k2, v2);
    }

    /**
     * Checks whether the platform supports {@code java.net.http.HttpClient} (available since JDK 11).
     */
    public static boolean supportsHttpClient() {
        return JDK_VERSION >= 11;
    }

    /**
     * Checks whether the platform supports virtual threads (available since JDK 21, JEP 444).
     */
    public static boolean supportsVirtualThreads() {
        return JDK_VERSION >= 21;
    }
}
