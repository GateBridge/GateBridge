package hexacloud.infra.server;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.HttpString;
import io.undertow.util.Headers;
import hexacloud.core.server.filter.HttpResponse;
import hexacloud.core.utils.common.FastUtf8PrintWriter;
import java.io.PrintWriter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class UndertowHttpResponseImpl implements HttpResponse {

    private static final Map<String, HttpString> HTTP_STRING_CACHE = new ConcurrentHashMap<>();

    private static HttpString getHttpString(String name) {
        if (name == null) return null;
        HttpString cached = HTTP_STRING_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        HttpString created = HttpString.tryFromString(name);
        if (created == null) {
            return null;
        }
        HttpString previous = HTTP_STRING_CACHE.putIfAbsent(name, created);
        return previous != null ? previous : created;
    }

    private final HttpServerExchange exchange;

    private PrintWriter writer;

    private FastUtf8PrintWriter fastWriter;

    private boolean statusSet = false;

    public UndertowHttpResponseImpl(HttpServerExchange exchange) {
        this.exchange = exchange;
    }

    @Override
    public void setHeader(String name, String value) {
        HttpString key = getHttpString(name);
        if (key != null) {
            exchange.getResponseHeaders().put(key, value);
        }
    }

    @Override
    public void addHeader(String name, String value) {
        HttpString key = getHttpString(name);
        if (key != null) {
            exchange.getResponseHeaders().add(key, value);
        }
    }

    @Override
    public void setStatus(int statusCode) {
        exchange.setStatusCode(statusCode);
        statusSet = true;
    }

    @Override
    public void setContentType(String contentType) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, contentType);
    }

    @Override
    public PrintWriter getWriter() throws Exception {
        if (writer == null) {
            if (!statusSet && !exchange.isResponseStarted()) {
                exchange.setStatusCode(200);
            }
            fastWriter = new FastUtf8PrintWriter();
            writer = fastWriter;
        }
        return writer;
    }

    @Override
    public boolean isCommitted() {
        return exchange.isResponseStarted();
    }

    @Override
    public java.io.OutputStream getOutputStream() throws Exception {
        if (!statusSet && !exchange.isResponseStarted()) {
            exchange.setStatusCode(200);
        }
        if (!exchange.isBlocking()) {
            exchange.startBlocking();
        }
        return exchange.getOutputStream();
    }

    public void flushBuffer() {
        if (writer != null) {
            writer.flush();
        }
    }

    public boolean hasBody() {
        return fastWriter != null;
    }

    public boolean bodyStartsWithJson() {
        return fastWriter != null && fastWriter.startsWithJson();
    }

    public byte[] getBodyBytes() {
        if (fastWriter != null) {
            return fastWriter.toBytes();
        }
        return new byte[0];
    }
}
