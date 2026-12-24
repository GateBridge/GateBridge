package hexacloud.core.server.filter;

import java.io.PrintWriter;

public interface HttpResponse {
    void setHeader(String name, String value);

    /**
     * Adds a header value without replacing existing values for the same name.
     * Implementations should preserve multiple values (for example {@code Set-Cookie}).
     */
    default void addHeader(String name, String value) {
        setHeader(name, value);
    }

    void setStatus(int statusCode);

    void setContentType(String contentType);

    PrintWriter getWriter() throws Exception;

    java.io.OutputStream getOutputStream() throws Exception;

    boolean isCommitted();

    /**
     * Completes the response, committing status line and headers if nothing was written yet.
     */
    default void finish() throws Exception {
    }
}
