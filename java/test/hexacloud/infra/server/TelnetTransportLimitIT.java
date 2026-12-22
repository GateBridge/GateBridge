package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionLifecycleListener;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #42: Telnet reads are bounded and the first read has a timeout.
 */
public class TelnetTransportLimitIT {

    private TelnetTransport transport;
    private String originalMaxLine;
    private String originalReadTimeout;

    @AfterEach
    public void tearDown() {
        if (transport != null) {
            transport.stop();
        }
        restore("gatebridge.telnet.maxLineLength", originalMaxLine);
        restore("gatebridge.telnet.readTimeoutMs", originalReadTimeout);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private TelnetTransport start(int port, ConnectionRegistry registry) {
        RouteRegistry routes = new RouteRegistry();
        routes.getRoutes().put("PING", (args, out) -> out.println("PONG " + args));
        transport = new TelnetTransport();
        transport.setConnectionRegistry(registry);
        transport.listen(port, routes, JdkCompat.immutableList(new Cluster("telnet-limit")), Collections.emptyList());
        assertTrue(transport.isRunning());
        return transport;
    }

    @Test
    public void testOverlongLineWithoutNewlineIsRejected() throws Exception {
        originalMaxLine = System.getProperty("gatebridge.telnet.maxLineLength");
        System.setProperty("gatebridge.telnet.maxLineLength", "64");
        int port = freePort();
        start(port, null);

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            try {
                for (int i = 0; i < 512; i++) {
                    out.write('a');
                }
                out.flush();
            } catch (IOException expected) {
                // The server may close the socket while the client is still writing.
            }
            assertClosed(socket.getInputStream(), "server must close a Telnet line longer than the limit");
        }
    }

    @Test
    public void testFirstReadTimesOutAndFiresOnError() throws Exception {
        originalReadTimeout = System.getProperty("gatebridge.telnet.readTimeoutMs");
        System.setProperty("gatebridge.telnet.readTimeoutMs", "200");
        int port = freePort();

        ConnectionRegistry registry = new ConnectionRegistry();
        CountDownLatch errors = new CountDownLatch(1);
        AtomicInteger connectCount = new AtomicInteger();
        AtomicInteger disconnectCount = new AtomicInteger();
        registry.addLifecycleListener(new ConnectionLifecycleListener() {
            @Override public void onConnect(ConnectionContext context) { connectCount.incrementAndGet(); }
            @Override public void onHeartbeat(ConnectionContext context) {}
            @Override public void onDisconnect(ConnectionContext context) { disconnectCount.incrementAndGet(); }
            @Override public void onError(ConnectionContext context, Throwable cause) { errors.countDown(); }
        });
        start(port, registry);

        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(2000);
            assertTrue(errors.await(2, TimeUnit.SECONDS), "read timeout should fire onError");
            assertClosed(socket.getInputStream(), "idle Telnet client should be closed after read timeout");
        }
        long deadline = System.currentTimeMillis() + 2000;
        while (disconnectCount.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, connectCount.get());
        assertEquals(1, disconnectCount.get());
        assertEquals(0, registry.getActiveConnectionCount());
    }

    private static void assertClosed(InputStream in, String message) throws IOException {
        try {
            int b = in.read();
            assertEquals(-1, b, message);
        } catch (SocketTimeoutException e) {
            fail(message + " (socket remained open)");
        } catch (IOException expected) {
            // Connection reset also means the server closed the connection.
        }
    }
}
