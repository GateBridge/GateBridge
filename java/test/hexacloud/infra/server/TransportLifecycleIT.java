package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.config.ClusterConfig;
import hexacloud.core.server.ServerManager;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #36: listen() is synchronous, bind failures propagate, and stop() is
 * idempotent and always closes the listening socket.
 */
public class TransportLifecycleIT {

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private ServerTransport newTransport(String kind) {
        switch (kind) {
            case "tcp": return new TcpProxyTransport();
            case "ws": return new WsTransport();
            case "http": return new HttpTransport();
            case "undertow": return new UndertowHttpTransport();
            case "telnet": return new TelnetTransport();
            default: throw new IllegalArgumentException(kind);
        }
    }

    @Test
    public void testListenBindsSynchronouslyAndStopReleasesPortForEveryTransport() throws Exception {
        for (String kind : new String[]{"tcp", "ws", "http", "undertow", "telnet"}) {
            int port = freePort();
            ServerTransport transport = newTransport(kind);
            try {
                transport.listen(port, new RouteRegistry(), JdkCompat.immutableList(new Cluster("lifecycle-" + kind)),
                        Collections.emptyList());
                assertTrue(transport.isRunning(), kind + " must be RUNNING synchronously after listen()");

                transport.stop();
                assertFalse(transport.isRunning(), kind + " must be STOPPED after stop()");

                // stop() is idempotent.
                assertDoesNotThrow(transport::stop);

                try (ServerSocket rebind = new ServerSocket()) {
                    rebind.setReuseAddress(true);
                    rebind.bind(new InetSocketAddress(port));
                }
            } finally {
                transport.stop();
            }
        }
    }

    @Test
    public void testBindFailurePropagatesAndLeavesTransportStopped() throws Exception {
        for (String kind : new String[]{"tcp", "ws", "http", "undertow", "telnet"}) {
            int port = freePort();
            try (ServerSocket occupied = new ServerSocket(port)) {
                ServerTransport transport = newTransport(kind);
                RuntimeException ex = assertThrows(RuntimeException.class, () ->
                        transport.listen(port, new RouteRegistry(),
                                JdkCompat.immutableList(new Cluster("bindfail-" + kind)), Collections.emptyList()),
                        kind + " must propagate bind failure");
                assertNotNull(ex.getCause(), kind + " bind failure should keep the original cause");
                assertFalse(transport.isRunning(), kind + " must not report RUNNING after a failed bind");
                assertDoesNotThrow(transport::stop);
            }
        }
    }

    @Test
    public void testStopBeforeListenAndRepeatedStopAreSafe() {
        for (String kind : new String[]{"tcp", "ws", "http", "undertow", "telnet"}) {
            ServerTransport transport = newTransport(kind);
            assertFalse(transport.isRunning());
            assertDoesNotThrow(transport::stop);
            assertDoesNotThrow(transport::stop);
            assertFalse(transport.isRunning());
        }
    }

    @Test
    public void testServerManagerImmediateStopClosesTcpProxyPort() throws Exception {
        String previousAdmin = System.getProperty("gatebridge.admin.enabled");
        System.setProperty("gatebridge.admin.enabled", "false");
        int basePort = freePort();
        try {
            Cluster cluster = new Cluster("manager-stop-cluster");
            ServerManager manager = new ServerManager(basePort, cluster, null);
            manager.enableTcpProxy(true);
            manager.listen(basePort);

            int proxyPort = basePort + ClusterConfig.TCP_PORT_OFFSET;
            try (Socket probe = new Socket("127.0.0.1", proxyPort)) {
                assertTrue(probe.isConnected());
            }

            // stop() immediately after listen() must close the proxy port even
            // if called before any connection arrived.
            manager.stop();

            try {
                try (Socket shouldFail = new Socket()) {
                    shouldFail.connect(new InetSocketAddress("127.0.0.1", proxyPort), 500);
                }
                fail("TCP proxy port should be closed after stop()");
            } catch (java.io.IOException expected) {
                // expected: connection refused
            }
            try (ServerSocket rebind = new ServerSocket()) {
                rebind.setReuseAddress(true);
                rebind.bind(new InetSocketAddress(proxyPort));
            }
        } finally {
            if (previousAdmin != null) {
                System.setProperty("gatebridge.admin.enabled", previousAdmin);
            } else {
                System.clearProperty("gatebridge.admin.enabled");
            }
        }
    }
}
