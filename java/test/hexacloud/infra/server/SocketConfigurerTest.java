package hexacloud.infra.server;

import hexacloud.core.server.PerformanceProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #42 / #43: shared socket configuration for the raw transports.
 */
public class SocketConfigurerTest {

    private String originalBacklog;

    @BeforeEach
    public void setUp() {
        originalBacklog = System.getProperty("gatebridge.socket.backlog");
    }

    @AfterEach
    public void tearDown() {
        if (originalBacklog == null) {
            System.clearProperty("gatebridge.socket.backlog");
        } else {
            System.setProperty("gatebridge.socket.backlog", originalBacklog);
        }
    }

    @Test
    public void testBacklogPropertyIsSharedAndValidated() {
        System.clearProperty("gatebridge.socket.backlog");
        assertEquals(SocketConfigurer.DEFAULT_BACKLOG, SocketConfigurer.socketBacklog());

        System.setProperty("gatebridge.socket.backlog", "256");
        assertEquals(256, SocketConfigurer.socketBacklog());

        System.setProperty("gatebridge.socket.backlog", "0");
        assertEquals(SocketConfigurer.DEFAULT_BACKLOG, SocketConfigurer.socketBacklog());

        System.setProperty("gatebridge.socket.backlog", "invalid");
        assertEquals(SocketConfigurer.DEFAULT_BACKLOG, SocketConfigurer.socketBacklog());
    }

    @Test
    public void testEffectiveMaxConnectionsUsesOverrideThenProfile() {
        assertEquals(1, SocketConfigurer.effectiveMaxConnections(1, PerformanceProfile.MAX_PERFORMANCE));
        assertEquals(0, SocketConfigurer.effectiveMaxConnections(0, PerformanceProfile.STANDARD));
        assertEquals(PerformanceProfile.RESILIENT.getMaxConnections(),
                SocketConfigurer.effectiveMaxConnections(null, PerformanceProfile.RESILIENT));
    }

    @Test
    public void testOpenServerSocketBindsAndReusesAddress() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        try (ServerSocket socket = SocketConfigurer.openServerSocket(port)) {
            assertTrue(socket.isBound());
            assertEquals(port, socket.getLocalPort());
            assertTrue(socket.getReuseAddress());
        }
        // Re-binding the same port immediately must succeed with SO_REUSEADDR.
        try (ServerSocket rebound = SocketConfigurer.openServerSocket(port)) {
            assertEquals(port, rebound.getLocalPort());
        }
    }
}
