package hexacloud.infra.server;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import hexacloud.core.cluster.event.ClusterEvent;
import hexacloud.core.event.Event;
import hexacloud.core.event.EventBusManager;
import hexacloud.core.event.EventListener;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.TransportState;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionContextImpl;
import hexacloud.core.server.connection.ConnectionIds;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.filter.HttpFilter;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.Casts;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.common.StrUtils;
import hexacloud.core.utils.concurrent.ThreadManager;
import hexacloud.core.utils.json.JsonSerializer;

/**
 * WebSocket event stream transport for cluster events.
 *
 * <p>Each client has a bounded outbound queue drained by a dedicated writer, so a
 * slow consumer cannot block event publishers. Inbound frames are parsed for
 * ping/pong/close control traffic, activity is refreshed only by inbound frames,
 * and the server sends periodic pings to detect dead peers.</p>
 */
public class WsTransport implements ServerTransport {
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static final int OPCODE_CONTINUATION = 0x0;

    private static final int OPCODE_TEXT = 0x1;

    private static final int OPCODE_BINARY = 0x2;

    private static final int OPCODE_CLOSE = 0x8;

    private static final int OPCODE_PING = 0x9;

    private static final int OPCODE_PONG = 0xA;

    private static final int MAX_HANDSHAKE_BYTES = 8192;

    private static final int MAX_INBOUND_FRAME_BYTES = 1024 * 1024;

    private static final int OUTBOUND_QUEUE_CAPACITY = 256;

    private static final byte[] EMPTY_PAYLOAD = new byte[0];

    private final Object lifecycleLock = new Object();

    private volatile TransportState state = TransportState.NEW;

    private volatile ServerSocket serverSocket;

    private volatile ExecutorService threadPool;

    private volatile int idleTimeoutMs = Integer.getInteger("gatebridge.ws.idleTimeoutMs", 60000);

    private volatile int configuredPingIntervalMs = Integer.getInteger("gatebridge.ws.pingIntervalMs", 0);

    private volatile int handshakeTimeoutMs = Integer.getInteger("gatebridge.ws.handshakeTimeoutMs", 5000);

    private final List<ClientConnection> clients = new CopyOnWriteArrayList<>();

    private final EventListener<Event> eventInterceptor = this::broadcastEvent;

    private volatile ConnectionRegistry connectionRegistry;

    private volatile PerformanceProfile performanceProfile = PerformanceProfile.STANDARD;

    private volatile Integer configuredMaxConnections;

    private final java.util.concurrent.atomic.AtomicInteger activeConnections = new java.util.concurrent.atomic.AtomicInteger(0);

    private final AtomicLong lastCapLogMs = new AtomicLong(0L);

    private static final int ACCEPT_RETRY_DELAY_MS = 50;

    private static final long CAP_LOG_INTERVAL_MS = 5000L;

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }

    @Override
    public void setPerformanceProfile(PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
        }
    }

    @Override
    public void setIdleTimeout(int timeoutMs) {
        this.idleTimeoutMs = timeoutMs;
    }

    private int effectiveMaxConnections() {
        return SocketConfigurer.effectiveMaxConnections(configuredMaxConnections, performanceProfile);
    }

    private boolean reserveConnection() {
        int cap = effectiveMaxConnections();
        if (cap <= 0) {
            activeConnections.incrementAndGet();
            return true;
        }
        while (true) {
            int current = activeConnections.get();
            if (current >= cap) {
                return false;
            }
            if (activeConnections.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private void logCapRateLimited(int port) {
        long now = System.currentTimeMillis();
        long last = lastCapLogMs.get();
        if (last == 0L || now - last >= CAP_LOG_INTERVAL_MS) {
            if (lastCapLogMs.compareAndSet(last, now)) {
                DebugUtils.error("WebSocket Transport connection cap reached on port " + port + "; closing excess connection.");
            }
        }
    }

    @Override
    public void listen(int port, RouteRegistry registry, List<hexacloud.core.cluster.Cluster> clusters, List<HttpFilter> customFilters) {
        synchronized (lifecycleLock) {
            if (state == TransportState.RUNNING || state == TransportState.STARTING) {
                return;
            }
            state = TransportState.STARTING;
            ServerSocket bound = null;
            ExecutorService pool = null;
            try {
                configuredMaxConnections = SocketConfigurer.optionalIntProperty("gatebridge.ws.max.connections");
                pool = ThreadManager.newVirtualThreadPool();
                bound = SocketConfigurer.openServerSocket(port);
                this.threadPool = pool;
                this.serverSocket = bound;
                EventBusManager.getGlobal().addInterceptor(eventInterceptor);
                state = TransportState.RUNNING;
                final ServerSocket listenSocket = bound;
                Thread listener = new Thread(() -> serverListen(listenSocket),
                        "WsTransport-Listener-" + port);
                listener.setDaemon(true);
                listener.start();
                DebugUtils.info("WebSocket Transport successfully bound and listening on port " + port);
            } catch (IOException ex) {
                if (bound != null) {
                    try {
                        bound.close();
                    } catch (IOException ignored) {
                    }
                }
                if (pool != null) {
                    pool.shutdownNow();
                }
                this.serverSocket = null;
                this.threadPool = null;
                state = TransportState.STOPPED;
                DebugUtils.error("WebSocket Transport failed to bind on port " + port, ex);
                throw new RuntimeException("WebSocket Transport failed to bind on port " + port, ex);
            }
        }
    }

    private void serverListen(ServerSocket listenSocket) {
        try {
            while (state == TransportState.RUNNING && !listenSocket.isClosed()) {
                try {
                    Socket socket = listenSocket.accept();
                    if (!reserveConnection()) {
                        closeQuietly(socket);
                        logCapRateLimited(listenSocket.getLocalPort());
                        continue;
                    }
                    try {
                        SocketConfigurer.configureClientSocket(socket, true, 0);
                        ExecutorService pool = this.threadPool;
                        if (pool != null && !pool.isShutdown()) {
                            pool.execute(() -> {
                                try {
                                    acceptClient(socket);
                                } finally {
                                    activeConnections.decrementAndGet();
                                }
                            });
                        } else {
                            activeConnections.decrementAndGet();
                            closeQuietly(socket);
                        }
                    } catch (RuntimeException runtimeFailure) {
                        activeConnections.decrementAndGet();
                        closeQuietly(socket);
                        DebugUtils.error("WebSocket Transport failed to dispatch accepted connection", runtimeFailure);
                    }
                } catch (IOException ex) {
                    if (state == TransportState.RUNNING && !listenSocket.isClosed()) {
                        DebugUtils.error("WebSocket Transport failed on listener socket", ex);
                        SocketConfigurer.sleepAfterAcceptError(ACCEPT_RETRY_DELAY_MS);
                        if (Thread.currentThread().isInterrupted()) {
                            break;
                        }
                    } else {
                        break;
                    }
                }
            }
        } finally {
            EventBusManager.getGlobal().removeInterceptor(eventInterceptor);
            boolean stoppedUnexpectedly = false;
            synchronized (lifecycleLock) {
                if (state == TransportState.RUNNING && this.serverSocket == listenSocket) {
                    state = TransportState.STOPPED;
                    stoppedUnexpectedly = true;
                }
            }
            if (stoppedUnexpectedly) {
                closeAllClients();
                ExecutorService pool = this.threadPool;
                if (pool != null) {
                    pool.shutdownNow();
                }
            }
        }
    }

    private void acceptClient(Socket socket) {
        if (state != TransportState.RUNNING) {
            closeQuietly(socket);
            return;
        }
        ConnectionContext ctx = null;
        if (connectionRegistry != null) {
            String remoteAddr = socket.getRemoteSocketAddress() != null
                    ? socket.getRemoteSocketAddress().toString()
                    : (socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "unknown");
            ctx = new ConnectionContextImpl(
                    ConnectionIds.next(),
                    "WS",
                    remoteAddr,
                    () -> closeQuietly(socket)
            );
            connectionRegistry.registerConnection(ctx);
        }

        ClientConnection client = null;
        try {
            Map<String, String> headers = readHandshakeHeaders(socket);
            String key = headers.get("sec-websocket-key");
            if (StrUtils.isBlank(key)) {
                throw new IOException("Missing Sec-WebSocket-Key in handshake");
            }

            String acceptKey = createAcceptKey(key);
            OutputStream out = socket.getOutputStream();
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + acceptKey + "\r\n"
                + "\r\n";
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            if (state != TransportState.RUNNING) {
                return;
            }
            client = new ClientConnection(socket, out, ctx);
            clients.add(client);
            Map<String, Object> connected = new LinkedHashMap<>();
            connected.put("type", "Connected");
            connected.put("message", "GateBridge WebSocket event stream connected");
            client.sendText(JsonSerializer.serialize(connected));
            waitForClientClose(client);
        } catch (Exception e) {
            if (connectionRegistry != null && ctx != null && !isNormalDisconnect(e)) {
                connectionRegistry.notifyError(ctx, e);
            }
            if (state == TransportState.RUNNING && !isNormalDisconnect(e)) {
                DebugUtils.error("WebSocket Transport failed to accept client", e);
            }
        } finally {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.unregisterConnection(ctx);
            }
            if (client != null) {
                clients.remove(client);
                client.close();
            } else {
                closeQuietly(socket);
            }
        }
    }

    private boolean isNormalDisconnect(Throwable e) {
        if (e instanceof EOFException || e instanceof SocketTimeoutException) {
            return true;
        }
        if (e instanceof SocketException) {
            String msg = e.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                return lower.contains("socket closed") || lower.contains("connection reset") || lower.contains("broken pipe");
            }
            return true;
        }
        return false;
    }

    private Map<String, String> readHandshakeHeaders(Socket socket) throws IOException {
        int timeoutMs = this.handshakeTimeoutMs > 0 ? this.handshakeTimeoutMs : 5000;
        socket.setSoTimeout(timeoutMs);
        InputStream input = socket.getInputStream();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        int tail = 0;
        while (true) {
            if (System.nanoTime() > deadlineNanos) {
                throw new SocketTimeoutException("WebSocket handshake timed out");
            }
            int b = input.read();
            if (b == -1) {
                throw new EOFException("Unexpected EOF during WebSocket handshake");
            }
            buffer.write(b);
            if (buffer.size() > MAX_HANDSHAKE_BYTES) {
                throw new IOException("WebSocket handshake headers exceed " + MAX_HANDSHAKE_BYTES + " bytes");
            }
            tail = (tail << 8) | b;
            if (tail == 0x0d0a0d0a) {
                break;
            }
        }

        String raw = new String(buffer.toByteArray(), StandardCharsets.US_ASCII);
        String[] lines = raw.split("\r\n");
        if (lines.length == 0 || !lines[0].startsWith("GET ") || !lines[0].contains("HTTP/1.1")) {
            throw new IOException("Invalid WebSocket handshake request");
        }
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }
        return headers;
    }

    private String createAcceptKey(String key) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        byte[] hash = digest.digest((key.trim() + WS_MAGIC).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(hash);
    }

    private int pingIntervalMs() {
        if (configuredPingIntervalMs > 0) {
            return configuredPingIntervalMs;
        }
        int idle = idleTimeoutMs;
        if (idle <= 0) {
            return 15000;
        }
        int derived = idle / 3;
        if (derived < 100) {
            derived = 100;
        }
        if (derived > 15000) {
            derived = 15000;
        }
        return derived;
    }

    private void waitForClientClose(ClientConnection client) throws IOException {
        Socket socket = client.socket;
        InputStream in = socket.getInputStream();
        int checkInterval = pingIntervalMs();
        while (state == TransportState.RUNNING && !socket.isClosed()) {
            socket.setSoTimeout(checkInterval);
            int first;
            try {
                first = in.read();
            } catch (SocketTimeoutException ste) {
                long idleMs = (System.nanoTime() - client.lastInboundNanos) / 1_000_000L;
                if (idleTimeoutMs > 0 && idleMs >= idleTimeoutMs) {
                    client.sendClose(EMPTY_PAYLOAD);
                    client.closeAfterDrain();
                    return;
                }
                client.sendPing();
                continue;
            }
            if (first == -1) {
                return;
            }

            Frame frame;
            try {
                frame = readFrame(in, first, client);
            } catch (SocketTimeoutException ste) {
                // Stalled mid-frame; drop the connection.
                return;
            }
            if (frame.opcode == OPCODE_CLOSE) {
                client.sendClose(frame.payload);
                client.closeAfterDrain();
                return;
            } else if (frame.opcode == OPCODE_PING) {
                client.sendPong(frame.payload);
            }
            // Pong and data frames only refresh liveness (done in readFrame).
        }
    }

    private Frame readFrame(InputStream in, int first, ClientConnection client) throws IOException {
        boolean fin = (first & 0x80) != 0;
        int opcode = first & 0x0f;
        int b1 = in.read();
        if (b1 == -1) {
            throw new EOFException("EOF inside WebSocket frame header");
        }
        boolean masked = (b1 & 0x80) != 0;
        long length = b1 & 0x7f;
        if (length == 126) {
            int hi = in.read();
            int lo = in.read();
            if (hi < 0 || lo < 0) {
                throw new EOFException("EOF inside WebSocket frame length");
            }
            length = ((long) hi << 8) | lo;
        } else if (length == 127) {
            long parsed = 0;
            for (int i = 0; i < 8; i++) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException("EOF inside WebSocket frame length");
                }
                parsed = (parsed << 8) | b;
            }
            length = parsed;
        }
        if (length < 0 || length > MAX_INBOUND_FRAME_BYTES) {
            throw new IOException("WebSocket frame too large: " + length);
        }
        boolean control = opcode >= 0x8;
        if (control && (!fin || length > 125)) {
            throw new IOException("Invalid WebSocket control frame");
        }
        if (opcode > OPCODE_BINARY && opcode != OPCODE_CLOSE && opcode != OPCODE_PING && opcode != OPCODE_PONG) {
            throw new IOException("Unsupported WebSocket opcode: " + opcode);
        }
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(in, mask, 0, 4);
        }
        byte[] payload = null;
        if (control) {
            payload = new byte[(int) length];
            readFully(in, payload, 0, payload.length);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                }
            }
        } else {
            byte[] scratch = new byte[4096];
            long remaining = length;
            while (remaining > 0) {
                int chunk = (int) Math.min(scratch.length, remaining);
                readFully(in, scratch, 0, chunk);
                remaining -= chunk;
            }
        }
        markInboundActivity(client);
        return new Frame(opcode, payload);
    }

    private void readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        int read = 0;
        while (read < length) {
            int n = in.read(buffer, offset + read, length - read);
            if (n == -1) {
                throw new EOFException("EOF inside WebSocket frame");
            }
            read += n;
        }
    }

    private void markInboundActivity(ClientConnection client) {
        client.lastInboundNanos = System.nanoTime();
        if (connectionRegistry != null && client.ctx != null) {
            connectionRegistry.touchConnection(client.ctx);
        }
    }

    private void broadcastEvent(Event event) {
        if (!(Casts.is(event, ClusterEvent.class))) {
            return;
        }
        if (clients.isEmpty()) {
            return;
        }
        String payload = toJson(event);
        if (payload == null) {
            return;
        }
        byte[] frame = buildFrame(OPCODE_TEXT, payload.getBytes(StandardCharsets.UTF_8));
        for (ClientConnection client : clients) {
            if (client.isClosed()) {
                clients.remove(client);
                continue;
            }
            client.enqueue(frame);
        }
    }

    private static byte[] buildFrame(int opcode, byte[] payload) {
        if (payload == null) {
            payload = EMPTY_PAYLOAD;
        }
        int length = payload.length;
        int headerLength;
        if (length <= 125) {
            headerLength = 2;
        } else if (length <= 65535) {
            headerLength = 4;
        } else {
            headerLength = 10;
        }
        byte[] frame = new byte[headerLength + length];
        frame[0] = (byte) (0x80 | opcode);
        if (length <= 125) {
            frame[1] = (byte) length;
        } else if (length <= 65535) {
            frame[1] = (byte) 126;
            frame[2] = (byte) ((length >>> 8) & 0xff);
            frame[3] = (byte) (length & 0xff);
        } else {
            frame[1] = (byte) 127;
            long longLength = length;
            for (int i = 0; i < 8; i++) {
                frame[2 + i] = (byte) ((longLength >>> (56 - 8 * i)) & 0xff);
            }
        }
        System.arraycopy(payload, 0, frame, headerLength, length);
        return frame;
    }

    private String toJson(Event event) {
        return Casts.<String>matchValue(event)
            .when(ClusterEvent.ClusterRegistered.class, e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "ClusterRegistered");
                map.put("clusterName", e.clusterName());
                return JsonSerializer.serialize(map);
            })
            .when(ClusterEvent.NodeRegistered.class, e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "NodeRegistered");
                map.put("host", e.node().getFullHost());
                map.put("status", e.node().status());
                return JsonSerializer.serialize(map);
            })
            .when(ClusterEvent.NodeDeregistered.class, e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "NodeDeregistered");
                map.put("host", e.host());
                return JsonSerializer.serialize(map);
            })
            .when(ClusterEvent.NodeStatusChanged.class, e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "NodeStatusChanged");
                map.put("host", e.host());
                map.put("status", e.status());
                return JsonSerializer.serialize(map);
            })
            .when(ClusterEvent.NodeTelemetryUpdated.class, e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "NodeTelemetryUpdated");
                map.put("host", e.host());
                return JsonSerializer.serialize(map);
            })
            .when(ClusterEvent.NodeEventSubmitted.class, e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", "NodeEventSubmitted");
                map.put("host", e.host());
                map.put("port", e.port());
                map.put("protocol", e.protocol());
                map.put("format", e.format());
                map.put("event", e.event());
                map.put("attributes", e.attributes());
                return JsonSerializer.serialize(map);
            })
            .otherwise(e -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", e.getClass().getSimpleName());
                return JsonSerializer.serialize(map);
            });
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (state == TransportState.STOPPED || state == TransportState.NEW) {
                state = TransportState.STOPPED;
                return;
            }
            state = TransportState.STOPPING;
            EventBusManager.getGlobal().removeInterceptor(eventInterceptor);
            ServerSocket currentServer = this.serverSocket;
            this.serverSocket = null;
            if (currentServer != null && !currentServer.isClosed()) {
                try {
                    currentServer.close();
                } catch (IOException e) {
                    DebugUtils.error("Error closing WebSocket server socket", e);
                }
            }
            closeAllClients();
            ExecutorService pool = this.threadPool;
            this.threadPool = null;
            if (pool != null) {
                pool.shutdownNow();
            }
            state = TransportState.STOPPED;
            DebugUtils.info("WebSocket Transport stopped.");
        }
    }

    private void closeAllClients() {
        for (ClientConnection client : clients) {
            client.close();
        }
        clients.clear();
    }

    @Override
    public boolean isRunning() {
        return state == TransportState.RUNNING;
    }

    private void closeQuietly(Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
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

    private final class ClientConnection {
        private final Socket socket;

        private final OutputStream out;

        private final ConnectionContext ctx;

        private final ArrayBlockingQueue<byte[]> sendQueue = new ArrayBlockingQueue<>(OUTBOUND_QUEUE_CAPACITY);

        private final byte[] closeSentinel = new byte[0];

        private final Thread writer;

        private volatile boolean closed;

        private volatile boolean closeAfterDrain;

        private volatile long lastInboundNanos = System.nanoTime();

        private final AtomicLong droppedFrames = new AtomicLong();

        private ClientConnection(Socket socket, OutputStream out, ConnectionContext ctx) {
            this.socket = socket;
            this.out = out;
            this.ctx = ctx;
            this.writer = ThreadManager.startVirtual("WsWriter-" + socket.getRemoteSocketAddress(), this::writeLoop);
        }

        private boolean isClosed() {
            return closed || socket.isClosed();
        }

        private void sendText(String text) {
            enqueue(buildFrame(OPCODE_TEXT, text.getBytes(StandardCharsets.UTF_8)));
        }

        private void sendPing() {
            enqueue(buildFrame(OPCODE_PING, EMPTY_PAYLOAD));
        }

        private void sendPong(byte[] payload) {
            enqueue(buildFrame(OPCODE_PONG, payload));
        }

        private void sendClose(byte[] payload) {
            enqueue(buildFrame(OPCODE_CLOSE, payload));
        }

        private void enqueue(byte[] frame) {
            if (closed) {
                return;
            }
            if (!sendQueue.offer(frame)) {
                // Slow-consumer policy: drop the oldest queued frame and keep the newest.
                if (sendQueue.poll() != null) {
                    droppedFrames.incrementAndGet();
                }
                if (!sendQueue.offer(frame)) {
                    droppedFrames.incrementAndGet();
                }
            }
        }

        private void closeAfterDrain() {
            closeAfterDrain = true;
            if (!sendQueue.offer(closeSentinel)) {
                sendQueue.poll();
                if (!sendQueue.offer(closeSentinel)) {
                    closeSocketQuietly();
                }
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    byte[] frame = sendQueue.take();
                    if (frame == closeSentinel) {
                        closed = true;
                        closeSocketQuietly();
                        return;
                    }
                    out.write(frame);
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                closed = true;
                closeSocketQuietly();
            } finally {
                if (closeAfterDrain) {
                    closed = true;
                    closeSocketQuietly();
                }
                clients.remove(this);
            }
        }

        private void close() {
            if (!closed && closeAfterDrain) {
                try {
                    writer.join(500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            closed = true;
            closeSocketQuietly();
            writer.interrupt();
        }

        private void closeSocketQuietly() {
            if (!socket.isClosed()) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
