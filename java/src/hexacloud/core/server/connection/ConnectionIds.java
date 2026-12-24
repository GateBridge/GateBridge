package hexacloud.core.server.connection;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single connection-id factory shared by all transports.
 *
 * <p>The generator mode is read once from {@code gatebridge.connection.id.generator}.
 * The default is a cheap monotonic atomic counter; setting the property to
 * {@code uuid} selects UUIDs (at the cost of SecureRandom) for the lifetime of
 * the process.</p>
 */
public final class ConnectionIds {

    private static final AtomicLong COUNTER = new AtomicLong(0);

    private static volatile boolean configured = false;

    private static volatile boolean useUuid = false;

    private ConnectionIds() {
    }

    private static void ensureConfigured() {
        if (!configured) {
            synchronized (ConnectionIds.class) {
                if (!configured) {
                    String mode = System.getProperty("gatebridge.connection.id.generator", "atomic");
                    useUuid = mode != null && "uuid".equalsIgnoreCase(mode.trim());
                    configured = true;
                }
            }
        }
    }

    /**
     * Generates the next connection identifier.
     */
    public static String next() {
        ensureConfigured();
        if (useUuid) {
            return UUID.randomUUID().toString();
        }
        return Long.toString(COUNTER.incrementAndGet());
    }

    /**
     * Returns true when UUID mode was selected at startup.
     */
    public static boolean isUuidMode() {
        ensureConfigured();
        return useUuid;
    }

    /**
     * Test-only helper allowing generator tests to re-read the property.
     * Production code never calls this, so the property is effectively read once.
     */
    public static void reloadConfigurationForTests() {
        synchronized (ConnectionIds.class) {
            configured = false;
            useUuid = false;
        }
    }
}
