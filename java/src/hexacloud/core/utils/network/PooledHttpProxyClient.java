package hexacloud.core.utils.network;

import hexacloud.core.utils.common.DebugUtils;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pooled HTTP/1.1 upstream proxy client built directly on sockets.
 *
 * <p>Each request reuses a persistent upstream connection whenever the response is
 * cleanly framed (Content-Length, chunked, or no body), avoiding the per-request
 * request/response objects, virtual-thread handoff and scheduled watchdog tasks of
 * {@code java.net.http.HttpClient}. Socket read timeouts apply both to response
 * headers and to a stalled response body.</p>
 *
 * <p>Buffers are owned by pooled connections and reused across requests, so a normal
 * proxied request performs no fixed-size buffer allocation. Idle connections are
 * bounded by the performance profile's connection pool size and expire after 30 s.</p>
 */
public class PooledHttpProxyClient implements HttpProxyClient {

    private static final int READ_BUFFER_SIZE = 8192;

    private static final int WRITE_BUFFER_SIZE = 8192;

    private static final long IDLE_TIMEOUT_NANOS = 30_000_000_000L;

    private static final int DEFAULT_TIMEOUT_MS = 10_000;

    private static final int MAX_HEADER_LINE = 16 * 1024;

    private static final int MAX_HEADER_COUNT = 256;

    private final ConcurrentHashMap<String, EndpointPool> pools = new ConcurrentHashMap<>();

    private final AtomicInteger idleCount = new AtomicInteger();

    private volatile int maxIdleConnections = readDefaultPoolSize();

    private volatile boolean closed = false;

    public PooledHttpProxyClient() {
    }

    private static int readDefaultPoolSize() {
        String value = System.getProperty(HttpClientPoolConfig.POOL_SIZE_PROPERTY);
        if (value != null) {
            try {
                int parsed = Integer.parseInt(value.trim());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return 500;
    }

    @Override
    public void setMaxConnections(int maxConnections) {
        if (maxConnections > 0) {
            this.maxIdleConnections = maxConnections;
        }
    }

    public int getMaxConnections() {
        return maxIdleConnections;
    }

    @Override
    public void close() {
        closed = true;
        for (EndpointPool pool : pools.values()) {
            PooledConnection connection;
            while ((connection = pool.idle.pollFirst()) != null) {
                idleCount.decrementAndGet();
                connection.closeQuietly();
            }
        }
        pools.clear();
    }

    @Override
    public ProxyResponse execute(String targetUrl, String method, Map<String, List<String>> headers,
                                 InputStream body, int timeoutMs) throws Exception {
        if (closed) {
            throw new IOException("PooledHttpProxyClient is closed");
        }
        ParsedUrl url = ParsedUrl.parse(targetUrl);
        EndpointPool pool = pools.computeIfAbsent(url.poolKey, ignored -> new EndpointPool());
        int effectiveTimeout = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        int connectTimeout = Math.min(effectiveTimeout, 5000);

        List<String> connectionValues = null;
        long contentLength = -1L;
        boolean hasTransferEncoding = false;
        String contentLengthValue = null;
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                String key = entry.getKey();
                if (key == null) {
                    continue;
                }
                if (entry.getValue() == null || entry.getValue().isEmpty()) {
                    continue;
                }
                if ("Content-Length".equalsIgnoreCase(key)) {
                    contentLengthValue = entry.getValue().get(0);
                } else if ("Transfer-Encoding".equalsIgnoreCase(key)) {
                    hasTransferEncoding = true;
                } else if ("Connection".equalsIgnoreCase(key)) {
                    if (connectionValues == null) {
                        connectionValues = entry.getValue();
                    } else {
                        connectionValues = new ArrayList<>(connectionValues);
                        connectionValues.addAll(entry.getValue());
                    }
                }
            }
        }
        if (contentLengthValue != null) {
            try {
                long parsed = Long.parseLong(contentLengthValue.trim());
                if (parsed >= 0) {
                    contentLength = parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }

        boolean bodyMethod = "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method);
        boolean hasBody = contentLength > 0 || hasTransferEncoding || bodyMethod;
        boolean sendChunked = hasBody && body != null && contentLength <= 0;
        boolean sendFixedLength = hasBody && body != null && contentLength > 0;
        if (body == null || (bodyMethod && contentLength == 0)) {
            sendChunked = false;
            sendFixedLength = false;
        }

        boolean retryable = body == null && (contentLength <= 0 || "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method));
        boolean reused = false;
        ProxyResponse response;
        while (true) {
            PooledConnection connection = acquire(pool, url, connectTimeout);
            reused = connection.reused;
            try {
                connection.socket.setSoTimeout(effectiveTimeout);
                writeRequest(connection, url, method, headers, connectionValues,
                        sendFixedLength, sendChunked, contentLength, body);
                response = readResponse(connection, pool, method, effectiveTimeout);
                break;
            } catch (Exception e) {
                connection.closeQuietly();
                if (reused && retryable && !(e instanceof SocketTimeoutException)) {
                    // A stale keep-alive socket can fail before any response bytes arrive; open a fresh one.
                    continue;
                }
                throw e;
            }
        }
        return response;
    }

    private PooledConnection acquire(EndpointPool pool, ParsedUrl url, int connectTimeout) throws IOException {
        long now = System.nanoTime();
        PooledConnection connection;
        while ((connection = pool.idle.pollFirst()) != null) {
            idleCount.decrementAndGet();
            if (connection.isExpired(now)) {
                connection.closeQuietly();
                continue;
            }
            connection.reused = true;
            return connection;
        }
        connection = connect(url, connectTimeout);
        connection.reused = false;
        return connection;
    }

    private PooledConnection connect(ParsedUrl url, int connectTimeout) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(url.host, url.port), connectTimeout);
            if (url.tls) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(socket, url.host, url.port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                socket = ssl;
            }
            return new PooledConnection(socket);
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private void release(EndpointPool pool, PooledConnection connection) {
        if (closed || connection.closed) {
            connection.closeQuietly();
            return;
        }
        int count = idleCount.incrementAndGet();
        if (count > maxIdleConnections) {
            idleCount.decrementAndGet();
            connection.closeQuietly();
            return;
        }
        connection.lastUsedNanos = System.nanoTime();
        connection.reused = false;
        pool.idle.offerFirst(connection);
    }

    private void writeRequest(PooledConnection connection, ParsedUrl url, String method,
                              Map<String, List<String>> headers, List<String> connectionValues,
                              boolean sendFixedLength, boolean sendChunked,
                              long contentLength, InputStream body) throws IOException {
        StringBuilderHead head = new StringBuilderHead(connection);
        head.append(method).append(' ').append(url.requestTarget).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(url.hostHeader).append("\r\n");

        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                String key = entry.getKey();
                List<String> values = entry.getValue();
                if (key == null || values == null || values.isEmpty()) {
                    continue;
                }
                if ("host".equalsIgnoreCase(key) || "content-length".equalsIgnoreCase(key)
                        || "expect".equalsIgnoreCase(key)
                        || HttpHeaderNames.isHopByHop(key)
                        || HttpHeaderNames.isConnectionHeaderToken(key, connectionValues)) {
                    continue;
                }
                String joined = joinValues(values);
                if (joined != null && !joined.isEmpty()) {
                    head.append(key).append(": ").append(joined).append("\r\n");
                }
            }
        }

        if (sendFixedLength) {
            head.append("Content-Length: ").append(Long.toString(contentLength)).append("\r\n");
        } else if (sendChunked) {
            head.append("Transfer-Encoding: chunked\r\n");
        } else if (contentLength == 0 && isBodyMethod(method)) {
            head.append("Content-Length: 0\r\n");
        }
        head.append("\r\n");
        head.flush();

        if (sendFixedLength) {
            copyFixedLength(body, connection, contentLength);
        } else if (sendChunked) {
            copyChunked(body, connection);
        }
    }

    private static boolean isBodyMethod(String method) {
        return "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method);
    }

    private static String joinValues(List<String> values) {
        if (values.size() == 1) {
            return values.get(0);
        }
        StringBuilder joined = new StringBuilder();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            if (joined.length() > 0) {
                joined.append(", ");
            }
            joined.append(value);
        }
        return joined.toString();
    }

    private void copyFixedLength(InputStream body, PooledConnection connection, long remaining) throws IOException {
        byte[] buffer = connection.ioBuffer;
        BufferedOutputStream out = connection.out;
        long left = remaining;
        while (left > 0) {
            int max = (int) Math.min(buffer.length, left);
            int read = body.read(buffer, 0, max);
            if (read < 0) {
                throw new IOException("Request body ended before Content-Length (" + (remaining - left) + "/" + remaining + ")");
            }
            if (read == 0) {
                continue;
            }
            out.write(buffer, 0, read);
            left -= read;
        }
        out.flush();
    }

    private void copyChunked(InputStream body, PooledConnection connection) throws IOException {
        byte[] buffer = connection.ioBuffer;
        BufferedOutputStream out = connection.out;
        int read;
        while ((read = body.read(buffer, 0, buffer.length)) != -1) {
            if (read == 0) {
                continue;
            }
            writeHexSize(out, read);
            out.write(buffer, 0, read);
            out.write('\r');
            out.write('\n');
        }
        out.write('0');
        out.write('\r');
        out.write('\n');
        out.write('\r');
        out.write('\n');
        out.flush();
    }

    private static void writeHexSize(OutputStream out, int size) throws IOException {
        byte[] digits = new byte[8];
        int pos = digits.length;
        int value = size;
        do {
            int digit = value & 0xF;
            digits[--pos] = (byte) (digit < 10 ? '0' + digit : 'a' + digit - 10);
            value >>>= 4;
        } while (value != 0);
        out.write(digits, pos, digits.length - pos);
        out.write('\r');
        out.write('\n');
    }

    private ProxyResponse readResponse(PooledConnection connection, EndpointPool pool,
                                       String method, int timeoutMs) throws IOException {
        while (true) {
            int lineLength = connection.readLine();
            while (lineLength == 0) {
                lineLength = connection.readLine();
            }
            if (lineLength < 0) {
                throw new IOException("Upstream closed connection before sending a response");
            }
            byte[] line = connection.lineBuffer;
            int firstSpace = indexOfSpace(line, lineLength, 0);
            if (firstSpace <= 0) {
                throw malformedStatusLine(connection, lineLength);
            }
            boolean http11 = isHttp11Line(line, firstSpace);
            int codeStart = firstSpace + 1;
            while (codeStart < lineLength && line[codeStart] <= ' ') {
                codeStart++;
            }
            int codeEnd = codeStart;
            while (codeEnd < lineLength && line[codeEnd] > ' ') {
                codeEnd++;
            }
            if (codeEnd == codeStart) {
                throw malformedStatusLine(connection, lineLength);
            }
            int status = 0;
            for (int i = codeStart; i < codeEnd; i++) {
                int digit = line[i] - '0';
                if (digit < 0 || digit > 9) {
                    throw malformedStatusLine(connection, lineLength);
                }
                status = status * 10 + digit;
            }

            Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
            int headerCount = 0;
            while (true) {
                lineLength = connection.readLine();
                if (lineLength < 0) {
                    throw new IOException("Upstream closed connection while reading response headers");
                }
                if (lineLength == 0) {
                    break;
                }
                if (++headerCount > MAX_HEADER_COUNT) {
                    throw new IOException("Upstream response has too many headers");
                }
                line = connection.lineBuffer;
                int colon = -1;
                for (int i = 0; i < lineLength; i++) {
                    if (line[i] == ':') {
                        colon = i;
                        break;
                    }
                }
                if (colon <= 0) {
                    continue;
                }
                int nameStart = 0;
                int nameEnd = colon;
                while (nameStart < nameEnd && line[nameStart] <= ' ') {
                    nameStart++;
                }
                while (nameEnd > nameStart && line[nameEnd - 1] <= ' ') {
                    nameEnd--;
                }
                int valueStart = colon + 1;
                int valueEnd = lineLength;
                while (valueStart < valueEnd && line[valueStart] <= ' ') {
                    valueStart++;
                }
                while (valueEnd > valueStart && line[valueEnd - 1] <= ' ') {
                    valueEnd--;
                }
                if (nameStart == nameEnd) {
                    continue;
                }
                String name = new String(line, nameStart, nameEnd - nameStart, StandardCharsets.ISO_8859_1);
                String value = new String(line, valueStart, valueEnd - valueStart, StandardCharsets.ISO_8859_1);
                List<String> values = responseHeaders.get(name);
                if (values == null) {
                    values = new ArrayList<>(1);
                    responseHeaders.put(name, values);
                }
                values.add(value);
            }

            if (status >= 100 && status < 200 && status != 101) {
                // Skip informational responses (100 Continue, 103 Early Hints, ...) and read the final response.
                continue;
            }

            boolean connectionClose = false;
            boolean connectionKeepAlive = false;
            long responseContentLength = -1;
            boolean chunked = false;
            for (Map.Entry<String, List<String>> entry : responseHeaders.entrySet()) {
                String name = entry.getKey();
                if ("Connection".equalsIgnoreCase(name)) {
                    for (String value : entry.getValue()) {
                        if (HttpHeaderNames.containsIgnoreCase(value, "close")) {
                            connectionClose = true;
                        }
                        if (HttpHeaderNames.containsIgnoreCase(value, "keep-alive")) {
                            connectionKeepAlive = true;
                        }
                    }
                } else if ("Content-Length".equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                    try {
                        long parsed = Long.parseLong(entry.getValue().get(0).trim());
                        if (parsed >= 0) {
                            responseContentLength = parsed;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                } else if ("Transfer-Encoding".equalsIgnoreCase(name)) {
                    for (String value : entry.getValue()) {
                        if (HttpHeaderNames.containsIgnoreCase(value, "chunked")) {
                            chunked = true;
                        }
                    }
                }
            }

            boolean noBody = "HEAD".equalsIgnoreCase(method)
                    || (status >= 100 && status < 200)
                    || status == 204
                    || status == 304;
            boolean reusable = !connectionClose && (http11 || connectionKeepAlive);

            if (noBody) {
                if (reusable) {
                    release(pool, connection);
                } else {
                    connection.closeQuietly();
                }
                return new ProxyResponse(status, responseHeaders, InputStream.nullInputStream());
            }
            if (chunked) {
                PooledBodyStream bodyStream = new PooledBodyStream(this, pool, connection, reusable,
                        PooledBodyStream.Mode.CHUNKED, 0);
                return new ProxyResponse(status, responseHeaders, bodyStream);
            }
            if (responseContentLength >= 0) {
                if (responseContentLength == 0) {
                    if (reusable) {
                        release(pool, connection);
                    } else {
                        connection.closeQuietly();
                    }
                    return new ProxyResponse(status, responseHeaders, InputStream.nullInputStream());
                }
                PooledBodyStream bodyStream = new PooledBodyStream(this, pool, connection,
                        reusable && (http11 || connectionKeepAlive),
                        PooledBodyStream.Mode.CONTENT_LENGTH, responseContentLength);
                return new ProxyResponse(status, responseHeaders, bodyStream);
            }
            // No framing headers: the body is delimited by connection close (HTTP/1.0 style).
            PooledBodyStream bodyStream = new PooledBodyStream(this, pool, connection, false,
                    PooledBodyStream.Mode.UNTIL_CLOSE, -1);
            return new ProxyResponse(status, responseHeaders, bodyStream);
        }
    }

    private static int indexOfSpace(byte[] line, int length, int from) {
        for (int i = from; i < length; i++) {
            if (line[i] == ' ') {
                return i;
            }
        }
        return -1;
    }

    private static boolean isHttp11Line(byte[] line, int length) {
        return length == 8
                && line[0] == 'H' && line[1] == 'T' && line[2] == 'T' && line[3] == 'P'
                && line[4] == '/' && line[5] == '1' && line[6] == '.' && line[7] == '1';
    }

    private static IOException malformedStatusLine(PooledConnection connection, int length) {
        return new IOException("Malformed upstream status line: "
                + new String(connection.lineBuffer, 0, length, StandardCharsets.ISO_8859_1));
    }

    private static final class EndpointPool {
        final ConcurrentLinkedDeque<PooledConnection> idle = new ConcurrentLinkedDeque<>();
    }

    private static final class StringBuilderHead {
        private final PooledConnection connection;

        StringBuilderHead(PooledConnection connection) {
            this.connection = connection;
        }

        StringBuilderHead append(char c) throws IOException {
            PooledConnection conn = connection;
            if (conn.writePos == conn.writeBuf.length) {
                flush();
            }
            conn.writeBuf[conn.writePos++] = (byte) c;
            return this;
        }

        StringBuilderHead append(String value) throws IOException {
            PooledConnection conn = connection;
            int len = value.length();
            for (int i = 0; i < len; i++) {
                if (conn.writePos == conn.writeBuf.length) {
                    flush();
                }
                conn.writeBuf[conn.writePos++] = (byte) value.charAt(i);
            }
            return this;
        }

        void flush() throws IOException {
            PooledConnection conn = connection;
            if (conn.writePos > 0) {
                conn.out.write(conn.writeBuf, 0, conn.writePos);
                conn.writePos = 0;
            }
            conn.out.flush();
        }
    }

    /**
     * Response body stream tied to a pooled connection. Reading to EOF (or fully
     * draining a closed stream) returns the connection to its pool.
     */
    public static final class PooledBodyStream extends InputStream {

        enum Mode { CONTENT_LENGTH, CHUNKED, UNTIL_CLOSE }

        private final PooledHttpProxyClient client;

        private final EndpointPool pool;

        private final PooledConnection connection;

        private final boolean reusable;

        private final Mode mode;

        private long remaining;

        private boolean chunkedDone;

        private boolean finished;

        private boolean closed;

        PooledBodyStream(PooledHttpProxyClient client, EndpointPool pool, PooledConnection connection,
                         boolean reusable, Mode mode, long remaining) {
            this.client = client;
            this.pool = pool;
            this.connection = connection;
            this.reusable = reusable;
            this.mode = mode;
            this.remaining = remaining;
        }

        /**
         * Copies the response body using the connection's reusable buffer. Used by the
         * reverse proxy hot path to avoid allocating a per-request 8 KiB array.
         */
        public long transferTo(OutputStream out, boolean flushEachChunk) throws IOException {
            byte[] buffer = connection.ioBuffer;
            long total = 0;
            int read;
            while ((read = read(buffer, 0, buffer.length)) != -1) {
                if (read == 0) {
                    continue;
                }
                out.write(buffer, 0, read);
                if (flushEachChunk) {
                    out.flush();
                }
                total += read;
            }
            return total;
        }

        @Override
        public int read() throws IOException {
            byte[] one = connection.readSingleByte;
            int read = read(one, 0, 1);
            return read < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (finished || closed) {
                return -1;
            }
            if (mode == Mode.CONTENT_LENGTH) {
                return readFixed(b, off, len);
            }
            if (mode == Mode.CHUNKED) {
                return readChunked(b, off, len);
            }
            int read = connection.readBody(b, off, len);
            if (read < 0) {
                finish(false);
                return -1;
            }
            return read;
        }

        private int readFixed(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                finish(reusable);
                return -1;
            }
            int max = (int) Math.min(len, remaining);
            int read;
            try {
                read = connection.readBody(b, off, max);
            } catch (IOException e) {
                finish(false);
                throw e;
            }
            if (read < 0) {
                finish(false);
                throw new IOException("Upstream closed connection before the declared Content-Length was read");
            }
            remaining -= read;
            if (remaining == 0) {
                finish(reusable);
            }
            return read;
        }

        private int readChunked(byte[] b, int off, int len) throws IOException {
            if (chunkedDone) {
                return -1;
            }
            if (remaining == 0) {
                long chunkSize;
                try {
                    chunkSize = parseChunkSize(connection);
                } catch (IOException e) {
                    finish(false);
                    throw e;
                }
                if (chunkSize < 0) {
                    chunkedDone = true;
                    finish(false);
                    throw new IOException("Upstream closed connection before the chunked body terminated");
                }
                if (chunkSize == 0) {
                    int trailerLength;
                    try {
                        // Consume optional trailers and the terminating empty line.
                        do {
                            trailerLength = connection.readLine();
                        } while (trailerLength > 0);
                    } catch (IOException e) {
                        finish(false);
                        throw e;
                    }
                    chunkedDone = true;
                    finish(reusable && trailerLength == 0);
                    return -1;
                }
                remaining = chunkSize;
            }
            int max = (int) Math.min(len, remaining);
            int read;
            try {
                read = connection.readBody(b, off, max);
            } catch (IOException e) {
                finish(false);
                throw e;
            }
            if (read < 0) {
                finish(false);
                return -1;
            }
            remaining -= read;
            if (remaining == 0) {
                try {
                    int cr = connection.readBodyByte();
                    int lf = connection.readBodyByte();
                    if (cr != '\r' || lf != '\n') {
                        finish(false);
                        throw new IOException("Malformed chunk terminator from upstream");
                    }
                } catch (IOException e) {
                    finish(false);
                    throw e;
                }
            }
            return read;
        }

        private static long parseChunkSize(PooledConnection connection) throws IOException {
            int lineLength = connection.readLine();
            if (lineLength < 0) {
                return -1;
            }
            byte[] line = connection.lineBuffer;
            int end = lineLength;
            for (int i = 0; i < lineLength; i++) {
                if (line[i] == ';') {
                    end = i;
                    break;
                }
            }
            int start = 0;
            while (start < end && line[start] <= ' ') {
                start++;
            }
            while (end > start && line[end - 1] <= ' ') {
                end--;
            }
            if (start == end) {
                throw new IOException("Malformed chunk size from upstream: "
                        + new String(line, 0, lineLength, StandardCharsets.ISO_8859_1));
            }
            long value = 0;
            for (int i = start; i < end; i++) {
                int digit = Character.digit(line[i], 16);
                if (digit < 0 || value > (Long.MAX_VALUE - digit) / 16) {
                    throw new IOException("Malformed chunk size from upstream: "
                            + new String(line, 0, lineLength, StandardCharsets.ISO_8859_1));
                }
                value = (value << 4) + digit;
            }
            return value;
        }

        private void finish(boolean reuseConnection) {
            if (finished) {
                return;
            }
            finished = true;
            if (reuseConnection && reusable) {
                client.release(pool, connection);
            } else {
                connection.closeQuietly();
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            if (!finished) {
                finish(false);
            }
        }
    }

    private static final class PooledConnection {
        Socket socket;

        final InputStream rawIn;

        final BufferedOutputStream out;

        final byte[] writeBuf = new byte[WRITE_BUFFER_SIZE];

        final byte[] ioBuffer = new byte[READ_BUFFER_SIZE];

        final byte[] readBuf = new byte[READ_BUFFER_SIZE];

        byte[] lineBuffer = new byte[1024];

        final byte[] readSingleByte = new byte[1];

        int writePos;

        int readPos;

        int readLimit;

        long lastUsedNanos;

        boolean reused;

        volatile boolean closed;

        PooledConnection(Socket socket) throws IOException {
            this.socket = socket;
            this.rawIn = socket.getInputStream();
            this.out = new BufferedOutputStream(socket.getOutputStream(), WRITE_BUFFER_SIZE);
            this.lastUsedNanos = System.nanoTime();
        }

        boolean isExpired(long now) {
            return now - lastUsedNanos > IDLE_TIMEOUT_NANOS;
        }

        private int fillReadBuffer() throws IOException {
            while (true) {
                int count = rawIn.read(readBuf, 0, readBuf.length);
                if (count < 0) {
                    readPos = 0;
                    readLimit = 0;
                    return -1;
                }
                if (count > 0) {
                    readPos = 0;
                    readLimit = count;
                    return count;
                }
            }
        }

        int readBodyByte() throws IOException {
            if (readPos >= readLimit && fillReadBuffer() < 0) {
                return -1;
            }
            return readBuf[readPos++] & 0xFF;
        }

        int readBody(byte[] destination, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (readPos < readLimit) {
                int available = readLimit - readPos;
                int copy = Math.min(available, length);
                System.arraycopy(readBuf, readPos, destination, offset, copy);
                readPos += copy;
                return copy;
            }
            return rawIn.read(destination, offset, length);
        }

        // Returns the line length in lineBuffer, or -1 on EOF with no bytes read.
        int readLine() throws IOException {
            int len = 0;
            while (true) {
                if (readPos >= readLimit && fillReadBuffer() < 0) {
                    if (len == 0) {
                        return -1;
                    }
                    break;
                }
                int b = readBuf[readPos++] & 0xFF;
                if (b == '\n') {
                    break;
                }
                if (b == '\r') {
                    continue;
                }
                if (len >= MAX_HEADER_LINE) {
                    throw new IOException("Upstream header line exceeds " + MAX_HEADER_LINE + " bytes");
                }
                if (len == lineBuffer.length) {
                    int newLen = Math.min(MAX_HEADER_LINE, lineBuffer.length * 2);
                    lineBuffer = Arrays.copyOf(lineBuffer, newLen);
                }
                lineBuffer[len++] = (byte) b;
            }
            return len;
        }

        void closeQuietly() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class ParsedUrl {
        final String poolKey;

        final boolean tls;

        final String host;

        final int port;

        final String hostHeader;

        final String requestTarget;

        private ParsedUrl(String poolKey, boolean tls, String host, int port,
                          String hostHeader, String requestTarget) {
            this.poolKey = poolKey;
            this.tls = tls;
            this.host = host;
            this.port = port;
            this.hostHeader = hostHeader;
            this.requestTarget = requestTarget;
        }

        static ParsedUrl parse(String targetUrl) throws IOException {
            if (targetUrl == null) {
                throw new IOException("Missing upstream target URL");
            }
            int schemeEnd;
            boolean tls;
            if (targetUrl.regionMatches(true, 0, "http://", 0, 7)) {
                tls = false;
                schemeEnd = 7;
            } else if (targetUrl.regionMatches(true, 0, "https://", 0, 8)) {
                tls = true;
                schemeEnd = 8;
            } else {
                throw new IOException("Unsupported upstream URL scheme: " + targetUrl);
            }
            int authorityStart = schemeEnd;
            int authorityEnd = targetUrl.length();
            int pathStart = -1;
            for (int i = authorityStart; i < targetUrl.length(); i++) {
                char c = targetUrl.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    authorityEnd = i;
                    pathStart = i;
                    break;
                }
            }
            String authority = targetUrl.substring(authorityStart, authorityEnd);
            if (authority.isEmpty()) {
                throw new IOException("Missing upstream host in URL: " + targetUrl);
            }

            String host;
            int port;
            if (authority.charAt(0) == '[') {
                int close = authority.indexOf(']');
                if (close < 0) {
                    throw new IOException("Malformed IPv6 host in URL: " + targetUrl);
                }
                host = authority.substring(0, close + 1);
                if (close + 1 < authority.length() && authority.charAt(close + 1) == ':') {
                    port = parsePort(authority.substring(close + 2), targetUrl);
                } else {
                    port = tls ? 443 : 80;
                }
            } else {
                int colon = authority.lastIndexOf(':');
                if (colon > 0 && authority.indexOf(':') == colon) {
                    host = authority.substring(0, colon);
                    port = parsePort(authority.substring(colon + 1), targetUrl);
                } else {
                    host = authority;
                    port = tls ? 443 : 80;
                }
            }
            if (host.isEmpty()) {
                throw new IOException("Missing upstream host in URL: " + targetUrl);
            }
            String hostWithoutBrackets = host.charAt(0) == '[' ? host.substring(1, host.length() - 1) : host;
            int defaultPort = tls ? 443 : 80;
            String hostHeader = port == defaultPort ? host : host + ":" + port;

            String requestTarget;
            if (pathStart < 0) {
                requestTarget = "/";
            } else {
                String tail = targetUrl.substring(pathStart);
                int hash = tail.indexOf('#');
                if (hash >= 0) {
                    tail = tail.substring(0, hash);
                }
                if (tail.isEmpty() || tail.charAt(0) == '?') {
                    requestTarget = "/" + tail;
                } else {
                    requestTarget = tail;
                }
            }
            String poolKey = (tls ? "https://" : "http://") + host + ":" + port;
            return new ParsedUrl(poolKey, tls, hostWithoutBrackets, port, hostHeader, requestTarget);
        }

        private static int parsePort(String raw, String targetUrl) throws IOException {
            try {
                int port = Integer.parseInt(raw);
                if (port <= 0 || port > 65535) {
                    throw new IOException("Invalid upstream port in URL: " + targetUrl);
                }
                return port;
            } catch (NumberFormatException e) {
                throw new IOException("Invalid upstream port in URL: " + targetUrl, e);
            }
        }
    }
}
