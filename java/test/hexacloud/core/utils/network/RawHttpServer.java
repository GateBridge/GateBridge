package hexacloud.core.utils.network;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal raw HTTP/1.1 server used to exercise protocol edge cases in the
 * pooled upstream client that {@code com.sun.net.httpserver} cannot produce.
 */
final class RawHttpServer implements AutoCloseable {

    interface Handler {
        void handle(int connectionIndex, Request request, Socket socket, OutputStream out) throws Exception;
    }

    static final class Request {
        final String requestLine;
        final String method;
        final String target;
        final Map<String, List<String>> headers;
        final String body;

        Request(String requestLine, String method, String target,
                Map<String, List<String>> headers, String body) {
            this.requestLine = requestLine;
            this.method = method;
            this.target = target;
            this.headers = headers;
            this.body = body;
        }

        String header(String name) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                    return entry.getValue().get(0);
                }
            }
            return null;
        }
    }

    private final ServerSocket serverSocket;
    private final Handler handler;
    private final Thread acceptor;
    private final AtomicInteger connections = new AtomicInteger();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final List<Socket> sockets = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean closed;

    RawHttpServer(Handler handler) throws IOException {
        this.handler = handler;
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        this.acceptor = new Thread(this::acceptLoop, "raw-http-server-accept");
        this.acceptor.setDaemon(true);
        this.acceptor.start();
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    String url(String path) {
        return "http://127.0.0.1:" + port() + path;
    }

    int connectionCount() {
        return connections.get();
    }

    List<Request> requests() {
        return requests;
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = serverSocket.accept();
                sockets.add(socket);
                int connectionIndex = connections.incrementAndGet();
                Thread worker = new Thread(() -> serve(socket, connectionIndex), "raw-http-server-conn-" + connectionIndex);
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (!closed) {
                    // Server socket closed during teardown.
                }
            }
        }
    }

    private void serve(Socket socket, int connectionIndex) {
        try (Socket s = socket;
             InputStream rawIn = new BufferedInputStream(s.getInputStream());
             OutputStream out = s.getOutputStream()) {
            while (!closed && !s.isClosed()) {
                Request request = readRequest(rawIn);
                if (request == null) {
                    return;
                }
                requests.add(request);
                handler.handle(connectionIndex, request, s, out);
                out.flush();
                if (s.isClosed() || s.isOutputShutdown()) {
                    return;
                }
                if (request.header("Connection") != null
                        && request.header("Connection").equalsIgnoreCase("close")) {
                    return;
                }
            }
        } catch (Exception ignored) {
            // Test server; peer closes sockets freely.
        }
    }

    private static Request readRequest(InputStream in) throws IOException {
        String requestLine;
        do {
            requestLine = readLine(in);
            if (requestLine == null) {
                return null;
            }
        } while (requestLine.isEmpty());
        String[] parts = requestLine.split(" ");
        String method = parts.length > 0 ? parts[0] : "";
        String target = parts.length > 1 ? parts[1] : "";
        Map<String, List<String>> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            List<String> values = headers.get(name);
            if (values == null) {
                values = new ArrayList<>();
                headers.put(name, values);
            }
            values.add(value);
        }
        String transferEncoding = null;
        String contentLength = null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if ("Transfer-Encoding".equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                transferEncoding = entry.getValue().get(0);
            } else if ("Content-Length".equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                contentLength = entry.getValue().get(0);
            }
        }
        String body = "";
        if (transferEncoding != null && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunkedBody(in);
        } else if (contentLength != null) {
            int length = Integer.parseInt(contentLength.trim());
            byte[] bytes = readExactly(in, length);
            body = new String(bytes, StandardCharsets.ISO_8859_1);
        }
        return new Request(requestLine, method, target, headers, body);
    }

    private static String readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                return body.toString(StandardCharsets.ISO_8859_1);
            }
            int semicolon = sizeLine.indexOf(';');
            String hex = (semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).trim();
            int size = Integer.parseInt(hex, 16);
            if (size == 0) {
                String trailer;
                do {
                    trailer = readLine(in);
                } while (trailer != null && !trailer.isEmpty());
                return body.toString(StandardCharsets.ISO_8859_1);
            }
            body.write(readExactly(in, size));
            readLine(in);
        }
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] bytes = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(bytes, offset, length - offset);
            if (read < 0) {
                break;
            }
            offset += read;
        }
        return bytes;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        if (b < 0 && line.size() == 0) {
            return null;
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() throws IOException {
        closed = true;
        serverSocket.close();
        synchronized (sockets) {
            for (Socket socket : sockets) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
