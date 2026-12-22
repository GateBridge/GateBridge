package hexacloud.core.server.connection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #40: one shared id factory whose generator property is read once.
 */
public class ConnectionIdsTest {

    private String originalProperty;

    @BeforeEach
    public void setUp() {
        originalProperty = System.getProperty("gatebridge.connection.id.generator");
        System.clearProperty("gatebridge.connection.id.generator");
        ConnectionIds.reloadConfigurationForTests();
    }

    @AfterEach
    public void tearDown() {
        if (originalProperty != null) {
            System.setProperty("gatebridge.connection.id.generator", originalProperty);
        } else {
            System.clearProperty("gatebridge.connection.id.generator");
        }
        ConnectionIds.reloadConfigurationForTests();
    }

    @Test
    public void testPropertyIsReadOnce() {
        System.setProperty("gatebridge.connection.id.generator", "atomic");
        ConnectionIds.reloadConfigurationForTests();

        String first = ConnectionIds.next();
        assertTrue(first.matches("\\d+"), "default mode should use the atomic counter, got " + first);
        assertFalse(ConnectionIds.isUuidMode());

        // Changing the property later must not affect the already configured factory.
        System.setProperty("gatebridge.connection.id.generator", "uuid");
        String second = ConnectionIds.next();
        assertTrue(second.matches("\\d+"), "generator mode must be cached, got " + second);
        assertNotEquals(first, second);
        assertFalse(ConnectionIds.isUuidMode());

        ConnectionIds.reloadConfigurationForTests();
        assertTrue(ConnectionIds.isUuidMode());
        String uuid = ConnectionIds.next();
        assertTrue(uuid.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"),
                "uuid mode should produce UUIDs, got " + uuid);
    }
}
