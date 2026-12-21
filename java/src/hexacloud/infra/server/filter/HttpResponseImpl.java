package hexacloud.infra.server.filter;

import com.sun.net.httpserver.HttpExchange;
import hexacloud.core.server.filter.HttpResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;

/**
 * JDK {@link HttpExchange} backed response with a deferred commit: status and headers
 * are only sent when the first body byte is requested or when {@link #finish()} runs.
 */
public class HttpResponseImpl implements HttpResponse {
    private final HttpExchange exchange;
    private int status = 200;
    private boolean committed = false;
    private OutputStream bodyStream;
    private PrintWriter writer;

    public HttpResponseImpl(HttpExchange exchange) {
        this.exchange = exchange;
    }

    @Override
    public void setHeader(String name, String value) {
        if (isCommitted()) return;
        exchange.getResponseHeaders().set(name, value);
    }

    @Override
    public void addHeader(String name, String value) {
        if (isCommitted()) return;
        exchange.getResponseHeaders().add(name, value);
    }

    @Override
    public void setStatus(int statusCode) {
        if (isCommitted()) return;
        this.status = statusCode;
    }

    @Override
    public void setContentType(String contentType) {
        setHeader("Content-Type", contentType);
    }

    @Override
    public PrintWriter getWriter() throws Exception {
        if (writer == null) {
            writer = new PrintWriter(new OutputStreamWriter(getOutputStream(), StandardCharsets.UTF_8), false);
        }
        return writer;
    }

    @Override
    public boolean isCommitted() {
        return committed || exchange.getResponseCode() != -1;
    }

    @Override
    public OutputStream getOutputStream() throws Exception {
        if (!committed) {
            commit();
        }
        return bodyStream;
    }

    @Override
    public void finish() throws Exception {
        if (!isCommitted()) {
            commit();
        }
        if (writer != null) {
            writer.flush();
        }
        if (bodyStream != null) {
            try {
                bodyStream.flush();
            } catch (IOException ignored) {
                // The handler may already have closed the stream through try-with-resources.
            }
        }
    }

    private void commit() throws IOException {
        if (committed || exchange.getResponseCode() != -1) {
            committed = true;
            return;
        }
        committed = true;

        boolean bodyForbidden = status < 200 || status == 204 || status == 304;
        boolean headRequest = "HEAD".equalsIgnoreCase(exchange.getRequestMethod());

        long responseLength;
        if (bodyForbidden || headRequest) {
            // -1: no response body. A Content-Length header already set stays untouched.
            responseLength = -1;
        } else {
            long contentLength = parseContentLength();
            if (contentLength > 0) {
                responseLength = contentLength;
            } else if (contentLength == 0) {
                // -1 preserves "Content-Length: 0" instead of switching to chunked framing.
                responseLength = -1;
            } else {
                // 0 means unknown length -> chunked transfer encoding.
                responseLength = 0;
            }
        }

        exchange.sendResponseHeaders(status, responseLength);
        bodyStream = responseLength < 0 ? NULL_OUTPUT_STREAM : exchange.getResponseBody();
    }

    private static final OutputStream NULL_OUTPUT_STREAM = new OutputStream() {
        @Override
        public void write(int b) {
        }

        @Override
        public void write(byte[] b, int off, int len) {
        }
    };

    private long parseContentLength() {
        String value = exchange.getResponseHeaders().getFirst("Content-Length");
        if (value == null || value.trim().isEmpty()) {
            return -1;
        }
        try {
            long length = Long.parseLong(value.trim());
            return length >= 0 ? length : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
