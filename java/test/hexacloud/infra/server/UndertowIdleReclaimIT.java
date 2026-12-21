package hexacloud.infra.server;

import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionLifecycleListener;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.route.RouteRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #35: Undertow connection contexts must close the underlying connection
 * when reclaimed or when ConnectionRegistry.closeAll() runs, and a new context
 * must be registered for subsequent connections.
 */
public class UndertowIdleReclaimIT {

    private String originalLifecycleProp;
    private String originalSinglePortProp;
    private UndertowHttpTransport transport;
    private ConnectionRegistry registry;
    private final AtomicInteger connectCount = new AtomicInteger();
    private final AtomicInteger disconnectCount = new AtomicInteger();
    private int port;

    @BeforeEach
    public void setUp() throws Exception {
        originalLifecycleProp = System.getProperty("gatebridge.socket.lifecycle.enabled");
        originalSinglePortProp = System.getProperty("gatebridge.admin.legacy.singleport");
        System.setProperty("gatebridge.socket.lifecycle.enabled", "true");
        System.setProperty("gatebridge.admin.legacy.singleport", "true");

        registry = new ConnectionRegistry();
        registry.addLifecycleListener(new ConnectionLifecycleListener() {
            @Override
            public void onConnect(ConnectionContext context) {
                connectCount.incrementAndGet();
            }

            @Override
            public void onHeartbeat(ConnectionContext context) {}

            @Override
            public void onDisconnect(ConnectionContext context) {
                disconnectCount.incrementAndGet();
            }

            @Override
            public void onError(ConnectionContext context, Throwable cause) {}
        });

        transport = new UndertowHttpTransport();
        transport.setConnectionRegistry(registry);

        RouteRegistry routeRegistry = new RouteRegistry();
        routeRegistry.getRoutes().put("/test-socket", (args, writer) -> writer.print("ok"));
        routeRegistry.getRoutes().put("/TEST-SOCKET", (args, writer) -> writer.print("ok"));

        port = findFreePort();
        transport.listen(port, routeRegistry, Collections.emptyList(), Collections.emptyList());
    }

    @AfterEach
    public void tearDown() {
        if (transport != null) {
            transport.stop();
        }
        if (registry != null) {
            registry.closeAll();
        }
        restore("gatebridge.socket.lifecycle.enabled", originalLifecycleProp);
        restore("gatebridge.admin.legacy.singleport", originalSinglePortProp);
    }

    private static void restore(String key, String value) {
        if (value != null) {
            System.setProperty(key, value);
        } else {
            System.clearProperty(key);
        }
    }

    @Test
    public void testCloseAllClosesUndertowSocketAndUnregisters() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            sendRequest(socket.getOutputStream());
            assertEquals("ok", readResponse(socket.getInputStream()));

            waitFor(() -> registry.getActiveConnectionCount() == 1, 2000);
            assertEquals(1, connectCount.get());
            assertEquals(0, disconnectCount.get());

            registry.closeAll();

            assertEquals(0, registry.getActiveConnectionCount());
            assertEquals(1, disconnectCount.get());
            assertTrue(connectionClosedByPeer(socket), "closeAll() must close the Undertow connection socket");
        }
    }

    @Test
    public void testIdleReclaimClosesSocketAndNextRequestRegistersFreshContext() throws Exception {
        try (Socket oldSocket = new Socket("127.0.0.1", port)) {
            oldSocket.setSoTimeout(3000);
            sendRequest(oldSocket.getOutputStream());
            assertEquals("ok", readResponse(oldSocket.getInputStream()));

            waitFor(() -> registry.getActiveConnectionCount() == 1, 2000);
            assertEquals(1, connectCount.get());

            Thread.sleep(120);
            int reclaimed = registry.reclaimIdleConnections(50);
            assertEquals(1, reclaimed, "idle HTTP context must be reclaimed");
            assertEquals(0, registry.getActiveConnectionCount());
            assertTrue(disconnectCount.get() >= 1);
            assertTrue(connectionClosedByPeer(oldSocket),
                    "reclaiming an idle Undertow connection must close the socket");
        }

        try (Socket freshSocket = new Socket("127.0.0.1", port)) {
            freshSocket.setSoTimeout(3000);
            sendRequest(freshSocket.getOutputStream());
            assertEquals("ok", readResponse(freshSocket.getInputStream()));

            waitFor(() -> registry.getActiveConnectionCount() == 1, 2000);
            assertEquals(2, connectCount.get(), "new connection must get a fresh registered context");
            assertEquals(1, registry.getActiveConnectionCount());
        }
    }

    private static void sendRequest(OutputStream out) throws IOException {
        String request = "GET /test-socket HTTP/1.1\r\n"
                + "Host: 127.0.0.1\r\n"
                + "Connection: keep-alive\r\n"
                + "\r\n";
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String readResponse(InputStream in) throws IOException {
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            headerBytes.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) {
                    break;
                }
            } else if (b == '\r') {
                state = 1;
            } else {
                state = 0;
            }
        }
        if (state != 4) {
            throw new IOException("Incomplete HTTP response headers");
        }
        String headers = new String(headerBytes.toByteArray(), StandardCharsets.US_ASCII);
        assertTrue(headers.startsWith("HTTP/1.1 200"), "Unexpected response: " + headers);

        int contentLength = -1;
        boolean chunked = false;
        for (String line : headers.split("\r\n")) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("content-length:")) {
                contentLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
            } else if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) {
                chunked = true;
            }
        }
        if (contentLength >= 0) {
            return new String(readExact(in, contentLength), StandardCharsets.UTF_8);
        }
        if (chunked) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readLine(in);
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                int size = Integer.parseInt(hex, 16);
                if (size == 0) {
                    readLine(in); // trailing CRLF
                    break;
                }
                body.write(readExact(in, size));
                readLine(in); // chunk CRLF
            }
            return new String(body.toByteArray(), StandardCharsets.UTF_8);
        }
        throw new IOException("No response framing in headers: " + headers);
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read == -1) {
                throw new IOException("Unexpected EOF in response body");
            }
            offset += read;
        }
        return data;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        return new String(line.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static boolean connectionClosedByPeer(Socket socket) {
        try {
            socket.setSoTimeout(2000);
            int read = socket.getInputStream().read();
            return read == -1;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private interface Condition {
        boolean met();
    }

    private static void waitFor(Condition condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.met() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.met(), "condition not met within " + timeoutMs + "ms");
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }
}
