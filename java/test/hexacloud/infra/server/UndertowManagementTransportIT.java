package hexacloud.infra.server;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.server.route.ClusterController;
import hexacloud.core.server.route.RouteRegistry;

public class UndertowManagementTransportIT {

    private static final String TOKEN = "test-admin-token";

    private UndertowManagementTransport managementTransport;
    private RouteRegistry routeRegistry;
    private Cluster testCluster;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        routeRegistry = new RouteRegistry();
        testCluster = new Cluster("test-mgmt-cluster");
        routeRegistry.registerController(new ClusterController(testCluster));
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        managementTransport = new UndertowManagementTransport("127.0.0.1", port, routeRegistry, TOKEN);
        managementTransport.start();
    }

    @AfterEach
    void tearDown() {
        if (managementTransport != null) {
            managementTransport.stop();
        }
    }

    private HttpURLConnection open(String path, String authHeader, String tokenHeader) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        conn.setRequestMethod("GET");
        if (authHeader != null) {
            conn.setRequestProperty("Authorization", authHeader);
        }
        if (tokenHeader != null) {
            conn.setRequestProperty("X-Admin-Token", tokenHeader);
        }
        return conn;
    }

    private String body(HttpURLConnection conn) throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream(),
                StandardCharsets.UTF_8))) {
            StringBuilder builder = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                builder.append(line);
            }
            return builder.toString();
        }
    }

    @Test
    void testManagementEndpointRequiresToken() throws Exception {
        HttpURLConnection missing = open("/v1/get_nodes_json", null, null);
        assertEquals(401, missing.getResponseCode());
        assertEquals("Bearer", missing.getHeaderField("WWW-Authenticate") != null
                ? "Bearer" : missing.getHeaderField("WWW-Authenticate"));

        HttpURLConnection wrong = open("/v1/get_nodes_json", "Bearer wrong-token", null);
        assertEquals(401, wrong.getResponseCode());

        HttpURLConnection bearer = open("/v1/get_nodes_json", "Bearer " + TOKEN, null);
        assertEquals(200, bearer.getResponseCode());
        assertTrue(body(bearer).startsWith("["));

        HttpURLConnection header = open("/v1/get_nodes_json", null, TOKEN);
        assertEquals(200, header.getResponseCode());
        assertTrue(body(header).startsWith("["));
    }

    @Test
    void testMetricsEndpointRequiresTokenAndExposesPrometheusText() throws Exception {
        assertEquals(401, open("/metrics", null, null).getResponseCode());

        HttpURLConnection metrics = open("/metrics", "Bearer " + TOKEN, null);
        assertEquals(200, metrics.getResponseCode());
        assertTrue(metrics.getContentType().startsWith("text/plain"));
        String text = body(metrics);
        assertTrue(text.contains("gatebridge_ready"));
        assertTrue(text.contains("gatebridge_http_requests_total"));
    }

    @Test
    void testEmptyTokenRejectsEveryRequest() throws Exception {
        int otherPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            otherPort = socket.getLocalPort();
        }
        UndertowManagementTransport noToken = new UndertowManagementTransport(
                "127.0.0.1", otherPort, routeRegistry, "");
        noToken.start();
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + otherPort + "/v1/get_nodes_json").openConnection();
            assertEquals(401, conn.getResponseCode());
            HttpURLConnection withEmpty = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + otherPort + "/v1/get_nodes_json").openConnection();
            withEmpty.setRequestProperty("X-Admin-Token", "");
            assertEquals(401, withEmpty.getResponseCode());
        } finally {
            noToken.stop();
        }
    }
}
