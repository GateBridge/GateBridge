package hexacloud.core.utils.network;

import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.utils.common.DebugUtils;

/**
 * Single place that configures the JDK {@code HttpClient} connection pool limit.
 *
 * <p>The JDK reads the {@code jdk.httpclient.connectionPoolSize} system property once,
 * when its internal connection pool class is initialized by the first
 * {@code HttpClient} created in the JVM. Every GateBridge HTTP client calls
 * {@link #prepareClient()} immediately before creating an {@code HttpClient}, and
 * performance profiles are applied through {@link #applyProfile(PerformanceProfile)}
 * before the first client exists.</p>
 *
 * <p>An explicitly provided system property ({@code -Djdk.httpclient.connectionPoolSize=...})
 * always wins and is never overwritten. Changing the property after the pool was
 * initialized is detected and logged, but cannot alter the already-created JDK pool.</p>
 */
public final class HttpClientPoolConfig {

    public static final String POOL_SIZE_PROPERTY = "jdk.httpclient.connectionPoolSize";

    private static final String STARTUP_EXPLICIT_VALUE = System.getProperty(POOL_SIZE_PROPERTY);

    private static boolean poolInitialized = false;

    private static boolean startupLogged = false;

    private static boolean frozenWarningLogged = false;

    private static String lastAppliedValue = STARTUP_EXPLICIT_VALUE;

    private HttpClientPoolConfig() {
    }

    /**
     * Records the requested performance profile. If the property was set explicitly
     * by the operator it is left untouched.
     */
    public static synchronized void applyProfile(PerformanceProfile profile) {
        if (profile == null) {
            return;
        }
        String desired = String.valueOf(profile.getConnectionPoolSize());
        String current = System.getProperty(POOL_SIZE_PROPERTY);

        if (STARTUP_EXPLICIT_VALUE != null) {
            logStartupOnce();
            return;
        }
        if (current != null && !current.equals(lastAppliedValue)) {
            // Somebody set the property after this class loaded: treat it as an external override.
            logStartupOnce();
            return;
        }

        if (poolInitialized && !desired.equals(effectivePoolSize()) && !frozenWarningLogged) {
            frozenWarningLogged = true;
            DebugUtils.info("HttpClientPoolConfig: connection pool already initialized with "
                    + effectivePoolSize() + "; requested profile pool size " + desired
                    + " will only take effect after a JVM restart");
        }
        lastAppliedValue = desired;
        System.setProperty(POOL_SIZE_PROPERTY, desired);
    }

    /**
     * Must be invoked right before constructing a JDK {@code HttpClient}.
     */
    public static synchronized void prepareClient() {
        String current = System.getProperty(POOL_SIZE_PROPERTY);
        if (STARTUP_EXPLICIT_VALUE == null && current == null) {
            String value = lastAppliedValue != null
                    ? lastAppliedValue
                    : String.valueOf(PerformanceProfile.STANDARD.getConnectionPoolSize());
            lastAppliedValue = value;
            System.setProperty(POOL_SIZE_PROPERTY, value);
        }
        if (!poolInitialized) {
            poolInitialized = true;
        }
        logStartupOnce();
    }

    /**
     * Effective pool size the JVM will read on first client creation.
     */
    public static synchronized String effectivePoolSize() {
        String value = System.getProperty(POOL_SIZE_PROPERTY);
        if (value != null) {
            return value;
        }
        if (lastAppliedValue != null) {
            return lastAppliedValue;
        }
        return String.valueOf(PerformanceProfile.STANDARD.getConnectionPoolSize());
    }

    public static synchronized boolean isPoolInitialized() {
        return poolInitialized;
    }

    public static synchronized boolean isExplicitOverride() {
        if (STARTUP_EXPLICIT_VALUE != null) {
            return true;
        }
        String current = System.getProperty(POOL_SIZE_PROPERTY);
        return current != null && !current.equals(lastAppliedValue);
    }

    private static void logStartupOnce() {
        if (startupLogged) {
            return;
        }
        startupLogged = true;
        String source = isExplicitOverride() ? "explicit system property" : "performance profile";
        DebugUtils.info("HttpClientPoolConfig: idle connection pool size = "
                + effectivePoolSize() + " (" + source + ")");
    }
}
