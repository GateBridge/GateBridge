package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionLifecycleListener;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #40: WebSocket transport fires onConnect, onError and onDisconnect.
 */
public class WsTransportLifecycleIT {

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    public void testWebSocketLifecycleEventsOnRejectedHandshake() throws Exception {
        int port = freePort();
        ConnectionRegistry registry = new ConnectionRegistry();
        CountDownLatch connect = new CountDownLatch(1);
        CountDownLatch error = new CountDownLatch(1);
        CountDownLatch disconnect = new CountDownLatch(1);
        AtomicInteger errorCount = new AtomicInteger();
        AtomicInteger disconnectCount = new AtomicInteger();

        registry.addLifecycleListener(new ConnectionLifecycleListener() {
            @Override public void onConnect(ConnectionContext context) { connect.countDown(); }
            @Override public void onHeartbeat(ConnectionContext context) {}
            @Override public void onDisconnect(ConnectionContext context) {
                disconnectCount.incrementAndGet();
                disconnect.countDown();
            }
            @Override public void onError(ConnectionContext context, Throwable cause) {
                errorCount.incrementAndGet();
                error.countDown();
            }
        });

        WsTransport transport = new WsTransport();
        transport.setConnectionRegistry(registry);
        try {
            transport.listen(port, new RouteRegistry(),
                    JdkCompat.immutableList(new Cluster("ws-lifecycle")), Collections.emptyList());

            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(2000);
                // A handshake without Sec-WebSocket-Key is rejected after the context is registered.
                String badHandshake = "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n";
                OutputStream out = socket.getOutputStream();
                out.write(badHandshake.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                assertTrue(connect.await(2, TimeUnit.SECONDS), "onConnect should fire for WS");
                assertTrue(error.await(2, TimeUnit.SECONDS), "onError should fire for rejected WS handshake");
                assertTrue(disconnect.await(2, TimeUnit.SECONDS), "onDisconnect should fire for WS");
            }

            long deadline = System.currentTimeMillis() + 2000;
            while (disconnectCount.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, errorCount.get());
            assertEquals(1, disconnectCount.get());
            assertEquals(0, registry.getActiveConnectionCount());
        } finally {
            transport.stop();
        }
    }
}
