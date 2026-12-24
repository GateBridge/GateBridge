package hexacloud.infra.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

import hexacloud.core.utils.common.DebugUtils;

/**
 * Shared socket creation/configuration for the raw socket transports.
 * Socket options are applied before bind where TCP requires it (for example
 * {@code SO_RCVBUF} and {@code SO_REUSEADDR}) and failures are logged instead
 * of silently swallowed.
 */
final class SocketConfigurer {

    static final int DEFAULT_BACKLOG = 1024;

    static final int DEFAULT_SOCKET_BUFFER_SIZE = 65536;

    private SocketConfigurer() {
    }

    static Integer optionalIntProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            DebugUtils.error("SocketConfigurer: invalid integer property " + name + "=" + value, e);
            return null;
        }
    }

    static int intProperty(String name, int defaultValue) {
        Integer value = optionalIntProperty(name);
        return value != null ? value : defaultValue;
    }

    static int effectiveMaxConnections(Integer configured, hexacloud.core.server.PerformanceProfile profile) {
        if (configured != null) {
            return configured;
        }
        return profile != null ? profile.getMaxConnections() : 0;
    }

    static int socketBacklog() {
        int backlog = Integer.getInteger("gatebridge.socket.backlog", DEFAULT_BACKLOG);
        return backlog > 0 ? backlog : DEFAULT_BACKLOG;
    }

    static void sleepAfterAcceptError(int delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean isFatalAcceptError(ServerSocket serverSocket) {
        return serverSocket == null || serverSocket.isClosed();
    }

    static int receiveBufferSize() {
        int size = Integer.getInteger("gatebridge.socket.receiveBufferSize", DEFAULT_SOCKET_BUFFER_SIZE);
        return size > 0 ? size : DEFAULT_SOCKET_BUFFER_SIZE;
    }

    static ServerSocket openServerSocket(int port) throws IOException {
        ServerSocket serverSocket = new ServerSocket();
        try {
            try {
                serverSocket.setReuseAddress(true);
            } catch (IOException e) {
                DebugUtils.error("SocketConfigurer: failed to set SO_REUSEADDR on port " + port, e);
            }
            try {
                serverSocket.setReceiveBufferSize(receiveBufferSize());
            } catch (IOException e) {
                DebugUtils.error("SocketConfigurer: failed to set SO_RCVBUF on port " + port, e);
            }
            serverSocket.bind(new InetSocketAddress(port), socketBacklog());
            return serverSocket;
        } catch (IOException e) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    /**
     * Applies options to an accepted client socket. Keep-alive and timeout use
     * the transport configuration; TCP_NODELAY avoids Nagle delays on proxies.
     */
    static void configureClientSocket(Socket socket, boolean keepAlive, int soTimeoutMs) {
        if (socket == null) {
            return;
        }
        try {
            socket.setTcpNoDelay(true);
        } catch (IOException e) {
            DebugUtils.error("SocketConfigurer: failed to set TCP_NODELAY on client socket", e);
        }
        try {
            socket.setKeepAlive(keepAlive);
        } catch (IOException e) {
            DebugUtils.error("SocketConfigurer: failed to set SO_KEEPALIVE on client socket", e);
        }
        if (soTimeoutMs > 0) {
            try {
                socket.setSoTimeout(soTimeoutMs);
            } catch (IOException e) {
                DebugUtils.error("SocketConfigurer: failed to set SO_TIMEOUT on client socket", e);
            }
        }
    }

    /**
     * Applies options to an outbound connection to a backend node.
     */
    static void configureBackendSocket(Socket socket, boolean keepAlive, int soTimeoutMs) {
        if (socket == null) {
            return;
        }
        configureClientSocket(socket, keepAlive, soTimeoutMs);
        try {
            socket.setReceiveBufferSize(receiveBufferSize());
        } catch (IOException e) {
            DebugUtils.error("SocketConfigurer: failed to set SO_RCVBUF on backend socket", e);
        }
        try {
            socket.setSendBufferSize(receiveBufferSize());
        } catch (IOException e) {
            DebugUtils.error("SocketConfigurer: failed to set SO_SNDBUF on backend socket", e);
        }
    }
}
