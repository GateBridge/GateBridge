package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.RoutingProtocol;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #32: TCP proxy must propagate half-close and must not kill a connection
 * that is actively transferring data in one direction only.
 */
public class TcpProxyHalfCloseIT {

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private Cluster clusterFor(int backendPort, String name) {
        Cluster cluster = new Cluster(name);
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        ServerNode node = new ServerNode("tcp-backend", "http://127.0.0.1", backendPort, NodeStatus.ONLINE, false)
                .withRoutingProtocol(RoutingProtocol.TCP);
        cluster.registerServer(node);
        return cluster;
    }

    @Test
    public void testClientHalfCloseStillReceivesBackendResponse() throws Exception {
        int backendPort = freePort();
        int proxyPort = freePort();
        try (ServerSocket backend = new ServerSocket(backendPort)) {
            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()))) {
                    String request = in.readLine();
                    if (!"REQ".equals(request)) {
                        return;
                    }
                    Thread.sleep(300);
                    s.getOutputStream().write("RESPONSE-OK\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                } catch (Exception ignored) {
                }
            });
            backendThread.start();

            TcpProxyTransport proxy = new TcpProxyTransport();
            try {
                proxy.setSoTimeout(1000);
                proxy.listen(proxyPort, new RouteRegistry(), JdkCompat.immutableList(clusterFor(backendPort, "half-close")), Collections.emptyList());
                assertTrue(proxy.isRunning());

                try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                    client.setSoTimeout(4000);
                    PrintWriter out = new PrintWriter(client.getOutputStream(), true);
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
                    out.println("REQ");
                    out.flush();
                    client.shutdownOutput();
                    assertEquals("RESPONSE-OK", in.readLine(),
                            "backend response must still be delivered after client half-close");
                }
            } finally {
                proxy.stop();
                backendThread.join(3000);
            }
        }
    }

    @Test
    public void testUnidirectionalActiveTrafficSurvivesIdleTimeout() throws Exception {
        int backendPort = freePort();
        int proxyPort = freePort();
        int messageCount = 6;
        try (ServerSocket backend = new ServerSocket(backendPort)) {
            Thread backendThread = new Thread(() -> {
                try (Socket s = backend.accept()) {
                    for (int i = 1; i <= messageCount; i++) {
                        Thread.sleep(250);
                        s.getOutputStream().write(("msg-" + i + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        s.getOutputStream().flush();
                    }
                } catch (Exception ignored) {
                }
            });
            backendThread.start();

            TcpProxyTransport proxy = new TcpProxyTransport();
            try {
                proxy.setSoTimeout(400);
                proxy.listen(proxyPort, new RouteRegistry(), JdkCompat.immutableList(clusterFor(backendPort, "active-one-way")), Collections.emptyList());

                try (Socket client = new Socket("127.0.0.1", proxyPort)) {
                    client.setSoTimeout(5000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream()));
                    ArrayList<String> lines = new ArrayList<>();
                    String line;
                    while ((line = in.readLine()) != null) {
                        lines.add(line);
                    }
                    assertEquals(messageCount, lines.size(),
                            "all backend-pushed messages must arrive though the client never sends data");
                    assertEquals("msg-1", lines.get(0));
                    assertEquals("msg-" + messageCount, lines.get(lines.size() - 1));
                }
            } finally {
                proxy.stop();
                backendThread.join(3000);
            }
        }
    }
}
