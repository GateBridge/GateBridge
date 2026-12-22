package hexacloud.infra.server;

import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionLifecycleListener;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.route.RouteRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #40: both HTTP transports fire onConnect, onError and onDisconnect.
 */
public class HttpTransportErrorLifecycleIT {

    private String originalLifecycleProp;
    private String originalAdminProp;

    @AfterEach
    public void tearDown() {
        restore("gatebridge.socket.lifecycle.enabled", originalLifecycleProp);
        restore("gatebridge.admin.legacy.singleport", originalAdminProp);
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

    private RouteRegistry failingRoutes() {
        RouteRegistry routes = new RouteRegistry();
        routes.getRoutes().put("/BOOM", (args, out) -> {
            throw new IllegalStateException("boom");
        });
        return routes;
    }

    private ConnectionRegistry lifecycleRegistry(CountDownLatch connect, CountDownLatch error, CountDownLatch disconnect) {
        ConnectionRegistry registry = new ConnectionRegistry();
        registry.addLifecycleListener(new ConnectionLifecycleListener() {
            @Override public void onConnect(ConnectionContext context) { connect.countDown(); }
            @Override public void onHeartbeat(ConnectionContext context) {}
            @Override public void onDisconnect(ConnectionContext context) { disconnect.countDown(); }
            @Override public void onError(ConnectionContext context, Throwable cause) { error.countDown(); }
        });
        return registry;
    }

    private HttpResponse<String> requestBoom(int port) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/BOOM"))
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    public void testJdkHttpTransportFiresError() throws Exception {
        originalLifecycleProp = System.getProperty("gatebridge.socket.lifecycle.enabled");
        originalAdminProp = System.getProperty("gatebridge.admin.legacy.singleport");
        System.setProperty("gatebridge.admin.legacy.singleport", "true");

        CountDownLatch connect = new CountDownLatch(1);
        CountDownLatch error = new CountDownLatch(1);
        CountDownLatch disconnect = new CountDownLatch(1);
        ConnectionRegistry registry = lifecycleRegistry(connect, error, disconnect);

        HttpTransport transport = new HttpTransport();
        transport.setConnectionRegistry(registry);
        int port = freePort();
        try {
            transport.listen(port, failingRoutes(), Collections.emptyList(), Collections.emptyList());
            HttpResponse<String> response = requestBoom(port);
            assertTrue(response.statusCode() >= 200);
            assertTrue(connect.await(2, TimeUnit.SECONDS), "onConnect should fire for JDK HTTP");
            assertTrue(error.await(2, TimeUnit.SECONDS), "onError should fire for JDK HTTP");
            assertTrue(disconnect.await(2, TimeUnit.SECONDS), "onDisconnect should fire for JDK HTTP");
        } finally {
            transport.stop();
        }
        assertEquals(0, registry.getActiveConnectionCount());
    }

    @Test
    public void testUndertowHttpTransportFiresError() throws Exception {
        originalLifecycleProp = System.getProperty("gatebridge.socket.lifecycle.enabled");
        originalAdminProp = System.getProperty("gatebridge.admin.legacy.singleport");
        System.setProperty("gatebridge.socket.lifecycle.enabled", "false");
        System.setProperty("gatebridge.admin.legacy.singleport", "true");

        CountDownLatch connect = new CountDownLatch(1);
        CountDownLatch error = new CountDownLatch(1);
        CountDownLatch disconnect = new CountDownLatch(1);
        ConnectionRegistry registry = lifecycleRegistry(connect, error, disconnect);

        UndertowHttpTransport transport = new UndertowHttpTransport();
        transport.setConnectionRegistry(registry);
        int port = freePort();
        try {
            transport.listen(port, failingRoutes(), Collections.emptyList(), Collections.emptyList());
            HttpResponse<String> response = requestBoom(port);
            assertEquals(502, response.statusCode());
            assertTrue(connect.await(2, TimeUnit.SECONDS), "onConnect should fire for Undertow HTTP");
            assertTrue(error.await(2, TimeUnit.SECONDS), "onError should fire for Undertow HTTP");
            assertTrue(disconnect.await(2, TimeUnit.SECONDS), "onDisconnect should fire for Undertow HTTP");
        } finally {
            transport.stop();
        }
        assertEquals(0, registry.getActiveConnectionCount());
    }
}
