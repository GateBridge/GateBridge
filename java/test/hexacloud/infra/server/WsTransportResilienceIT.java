package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.event.ClusterEvent;
import hexacloud.core.event.EventBusManager;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #37: WebSocket liveness (ping/pong/close, inbound-only activity,
 * periodic server ping), bounded handshake, non-blocking broadcast with a slow
 * consumer and single-write frames.
 */
public class WsTransportResilienceIT {

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private WsTransport startTransport(int port, int idleTimeoutMs) throws Exception {
        WsTransport transport = new WsTransport();
        transport.setIdleTimeout(idleTimeoutMs);
        transport.listen(port, new RouteRegistry(), JdkCompat.immutableList(new Cluster("ws-resilience")), Collections.emptyList());
        assertTrue(transport.isRunning(), "WsTransport must be RUNNING right after listen()");
        return transport;
    }

    @Test
    public void testRespondsToPingAndCloseFrames() throws Exception {
        int port = freePort();
        WsTransport transport = startTransport(port, 30000);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            handshake(socket, port, out, in);
            Frame connected = readFrame(in);
            assertEquals(0x1, connected.opcode);
            assertTrue(new String(connected.payload, StandardCharsets.UTF_8).contains("Connected"));

            byte[] pingPayload = "hello".getBytes(StandardCharsets.UTF_8);
            writeClientFrame(out, 0x9, pingPayload);
            Frame pong = readFrame(in);
            assertEquals(0xA, pong.opcode, "server must answer ping with pong");
            assertArrayEquals(pingPayload, pong.payload);

            byte[] closePayload = new byte[]{0x03, (byte) 0xE8};
            writeClientFrame(out, 0x8, closePayload);
            Frame close = readFrame(in);
            assertEquals(0x8, close.opcode, "server must echo close frame");
            assertArrayEquals(closePayload, close.payload);
            assertTrue(waitForEof(in), "server must close the socket after close handshake");
        } finally {
            transport.stop();
        }
    }

    @Test
    public void testInboundFramesRefreshLivenessAndServerPingsPeer() throws Exception {
        int port = freePort();
        WsTransport transport = startTransport(port, 500);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            handshake(socket, port, out, in);
            assertEquals(0x1, readFrame(in).opcode);

            // Keep sending inbound pings for longer than the idle timeout.
            for (int i = 0; i < 10; i++) {
                Thread.sleep(120);
                byte[] payload = ("keepalive-" + i).getBytes(StandardCharsets.UTF_8);
                writeClientFrame(out, 0x9, payload);
                Frame pong = readFrameSkippingControl(in, 0xA);
                assertArrayEquals(payload, pong.payload);
            }
            assertTrue(transport.isRunning());
        } finally {
            transport.stop();
        }

        // Without inbound traffic, the server must send pings and then close.
        int port2 = freePort();
        WsTransport transport2 = startTransport(port2, 450);
        try (Socket socket = new Socket("127.0.0.1", port2)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            handshake(socket, port2, out, in);
            assertEquals(0x1, readFrame(in).opcode);

            boolean sawPing = false;
            boolean sawClose = false;
            long deadline = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < deadline) {
                Frame frame;
                try {
                    frame = readFrame(in);
                } catch (EOFException | SocketException e) {
                    break;
                }
                if (frame.opcode == 0x9) {
                    sawPing = true;
                } else if (frame.opcode == 0x8) {
                    sawClose = true;
                    break;
                }
            }
            assertTrue(sawPing, "server must send periodic ping frames");
            assertTrue(sawClose || waitForEof(in), "server must close idle peer after timeout");
        } finally {
            transport2.stop();
        }
    }

    @Test
    public void testOutboundWritesDoNotRefreshActivity() throws Exception {
        int port = freePort();
        WsTransport transport = startTransport(port, 500);
        AtomicBoolean dispatching = new AtomicBoolean(true);
        Thread publisher = new Thread(() -> {
            int i = 0;
            while (dispatching.get()) {
                EventBusManager.getGlobal().dispatch(
                        new ClusterEvent.NodeTelemetryUpdated("http://127.0.0.1:7001", "n" + (i++)));
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            handshake(socket, port, out, in);
            assertEquals(0x1, readFrame(in).opcode);

            publisher.start();
            long start = System.currentTimeMillis();
            long closedAt = -1;
            while (System.currentTimeMillis() - start < 2500) {
                Frame frame;
                try {
                    frame = readFrame(in);
                } catch (EOFException | SocketException e) {
                    closedAt = System.currentTimeMillis();
                    break;
                }
                if (frame.opcode == 0x8) {
                    closedAt = System.currentTimeMillis();
                    break;
                }
            }
            assertTrue(closedAt > 0, "outbound broadcasts must not keep a silent client alive");
            assertTrue(closedAt - start < 2200, "idle close should happen near the configured timeout");
        } finally {
            dispatching.set(false);
            publisher.join(2000);
            transport.stop();
        }
    }

    @Test
    public void testHandshakeRejectsOversizedHeaders() throws Exception {
        int port = freePort();
        WsTransport transport = startTransport(port, 30000);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            StringBuilder request = new StringBuilder("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pad: ");
            for (int i = 0; i < 10000; i++) {
                request.append('a');
            }
            request.append("\r\n\r\n");
            out.write(request.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertTrue(connectionClosed(in, socket), "oversized handshake must be rejected");
        } finally {
            transport.stop();
        }
    }

    @Test
    public void testHandshakeTimesOutWithDeadline() throws Exception {
        String previous = System.getProperty("gatebridge.ws.handshakeTimeoutMs");
        System.setProperty("gatebridge.ws.handshakeTimeoutMs", "250");
        int port = freePort();
        WsTransport transport = null;
        try {
            transport = startTransport(port, 30000);
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(3000);
                long start = System.currentTimeMillis();
                assertTrue(connectionClosed(socket.getInputStream(), socket),
                        "server must close a handshake that never completes");
                long elapsed = System.currentTimeMillis() - start;
                assertTrue(elapsed >= 150, "handshake timeout should not fire immediately: " + elapsed + "ms");
                assertTrue(elapsed < 2000, "handshake timeout must honor configured deadline: " + elapsed + "ms");
            }
        } finally {
            if (transport != null) {
                transport.stop();
            }
            if (previous != null) {
                System.setProperty("gatebridge.ws.handshakeTimeoutMs", previous);
            } else {
                System.clearProperty("gatebridge.ws.handshakeTimeoutMs");
            }
        }
    }

    @Test
    public void testSlowClientDoesNotBlockPublisherOrOtherClients() throws Exception {
        int port = freePort();
        WsTransport transport = startTransport(port, 30000);
        Socket slow = new Socket();
        Socket healthy = null;
        try {
            slow.setReceiveBufferSize(1024);
            slow.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            slow.setSoTimeout(3000);
            OutputStream slowOut = slow.getOutputStream();
            InputStream slowIn = slow.getInputStream();
            handshake(slow, port, slowOut, slowIn);
            // Intentionally never read from slowIn after the handshake.
            assertEquals(0x1, readFrameSlowly(slowIn).opcode);

            healthy = new Socket("127.0.0.1", port);
            healthy.setSoTimeout(5000);
            OutputStream healthyOut = healthy.getOutputStream();
            InputStream healthyIn = healthy.getInputStream();
            handshake(healthy, port, healthyOut, healthyIn);
            assertEquals(0x1, readFrame(healthyIn).opcode);

            CountDownLatch sentinelLatch = new CountDownLatch(1);
            AtomicReference<Throwable> readerFailure = new AtomicReference<>();
            final InputStream readerIn = healthyIn;
            Thread reader = new Thread(() -> {
                try {
                    while (true) {
                        Frame frame = readFrame(readerIn);
                        if (frame.opcode == 0x1) {
                            String text = new String(frame.payload, StandardCharsets.UTF_8);
                            if (text.contains("SENTINEL")) {
                                sentinelLatch.countDown();
                                return;
                            }
                        }
                    }
                } catch (Throwable t) {
                    if (sentinelLatch.getCount() > 0) {
                        readerFailure.set(t);
                    }
                }
            });
            reader.start();

            String filler = repeat('x', 32 * 1024);
            long start = System.nanoTime();
            int total = 300;
            for (int i = 0; i < total; i++) {
                EventBusManager.getGlobal().dispatch(
                        new ClusterEvent.NodeTelemetryUpdated(filler + i, "node-" + i));
            }
            EventBusManager.getGlobal().dispatch(
                    new ClusterEvent.NodeTelemetryUpdated("SENTINEL", "sentinel-node"));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs < 3000, "broadcastEvent must not block on a slow client; took " + elapsedMs + "ms");

            assertTrue(sentinelLatch.await(8, TimeUnit.SECONDS),
                    "healthy client must still receive events while another client is slow");
            assertNull(readerFailure.get(), "healthy client reader failed: " + readerFailure.get());
            reader.join(2000);
        } finally {
            try {
                slow.close();
            } catch (IOException ignored) {
            }
            if (healthy != null) {
                try {
                    healthy.close();
                } catch (IOException ignored) {
                }
            }
            transport.stop();
        }
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, c);
        return new String(chars);
    }

    private static void handshake(Socket socket, int port, OutputStream out, InputStream in) throws Exception {
        out.write(("GET / HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String response = readHttpHeaders(in);
        assertTrue(response.startsWith("HTTP/1.1 101"), "Unexpected handshake response: " + response);
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new EOFException("EOF during handshake response");
            }
            buffer.write(b);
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
        return buffer.toString(StandardCharsets.US_ASCII);
    }

    private static Frame readFrameSlowly(InputStream in) throws Exception {
        Thread.sleep(50);
        return readFrame(in);
    }

    private static Frame readFrameSkippingControl(InputStream in, int wantedOpcode) throws IOException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            Frame frame = readFrame(in);
            if (frame.opcode == wantedOpcode) {
                return frame;
            }
        }
        throw new IOException("Did not receive opcode " + wantedOpcode);
    }

    private static Frame readFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first == -1) {
            throw new EOFException("EOF reading WebSocket frame");
        }
        int second = in.read();
        if (second == -1) {
            throw new EOFException("EOF reading WebSocket frame header");
        }
        assertEquals(0, second & 0x80, "server frames must not be masked");
        int opcode = first & 0x0f;
        long length = second & 0x7f;
        if (length == 126) {
            int hi = in.read();
            int lo = in.read();
            if (hi < 0 || lo < 0) {
                throw new EOFException("EOF reading extended length");
            }
            length = ((long) hi << 8) | lo;
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException("EOF reading 64-bit length");
                }
                length = (length << 8) | b;
            }
        }
        byte[] payload = readExact(in, (int) length);
        return new Frame(opcode, payload);
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read == -1) {
                throw new EOFException("EOF in frame payload");
            }
            offset += read;
        }
        return data;
    }

    private static void writeClientFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        int length = payload.length;
        if (length <= 125) {
            frame.write(0x80 | length);
        } else if (length <= 65535) {
            frame.write(0x80 | 126);
            frame.write((length >>> 8) & 0xff);
            frame.write(length & 0xff);
        } else {
            frame.write(0x80 | 127);
            long longLength = length;
            for (int i = 0; i < 8; i++) {
                frame.write((int) ((longLength >>> (56 - 8 * i)) & 0xff));
            }
        }
        byte[] mask = new byte[]{0x12, 0x34, 0x56, 0x78};
        frame.write(mask);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i & 3]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    private static boolean connectionClosed(InputStream in, Socket socket) {
        try {
            int read = in.read();
            return read == -1;
        } catch (SocketException e) {
            return true;
        } catch (IOException e) {
            return true;
        }
    }

    private static boolean waitForEof(InputStream in) {
        try {
            return connectionClosed(in, null);
        } catch (Exception e) {
            return true;
        }
    }

    private static final class Frame {
        final int opcode;
        final byte[] payload;

        Frame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }
}
