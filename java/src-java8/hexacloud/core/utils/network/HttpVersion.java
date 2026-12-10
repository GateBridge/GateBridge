package hexacloud.core.utils.network;

/**
 * Java 8-compatible implementation of {@link hexacloud.core.utils.network.HttpVersion}.
 * <p>{@code java.net.http.HttpClient.Version} and switch expressions are only
 * available since JDK 11 / JDK 14 respectively. This stub keeps the public API
 * and resolves to HTTP/1.1 on Java 8.</p>
 */
public enum HttpVersion {
    HTTP_1_1,
    HTTP_2;

    public static HttpVersion requestVersion(HttpVersion config) {
        if (config == null) return HTTP_1_1;
        return config;
    }
}
