package hexacloud.core.server.connection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import hexacloud.core.utils.common.DebugUtils;

/**
 * Thread-safe registry for managing active transport connections and notifying lifecycle listeners.
 */
public class ConnectionRegistry {

    private static final long HEARTBEAT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);

    private static final long LISTENER_ERROR_LOG_INTERVAL_MS = 1000L;

    private final ConcurrentMap<String, ConnectionContext> connections = new ConcurrentHashMap<>();

    private final List<ConnectionLifecycleListener> listeners = new CopyOnWriteArrayList<>();

    private final AtomicLong lastListenerErrorLogMs = new AtomicLong(0L);

    /**
     * Returns true when at least one lifecycle listener is registered.
     * Transports can use this to skip per-request context bookkeeping on the
     * hot path when nobody is observing lifecycle events.
     */
    public boolean hasLifecycleListeners() {
        return !listeners.isEmpty();
    }

    /**
     * Adds a connection lifecycle listener.
     *
     * @param listener the lifecycle listener to add
     */
    public void addLifecycleListener(ConnectionLifecycleListener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    /**
     * Removes a connection lifecycle listener.
     *
     * @param listener the lifecycle listener to remove
     */
    public void removeLifecycleListener(ConnectionLifecycleListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /**
     * Gets all registered lifecycle listeners.
     *
     * @return unmodifiable list of lifecycle listeners
     */
    public List<ConnectionLifecycleListener> getLifecycleListeners() {
        return Collections.unmodifiableList(listeners);
    }

    /**
     * Registers a new connection and dispatches {@link ConnectionLifecycleListener#onConnect(ConnectionContext)}.
     *
     * @param context the connection context to register
     */
    public void registerConnection(ConnectionContext context) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(context.getConnectionId(), "connectionId must not be null");

        connections.put(context.getConnectionId(), context);

        for (ConnectionLifecycleListener listener : listeners) {
            try {
                listener.onConnect(context);
            } catch (Throwable t) {
                DebugUtils.error("Error dispatching onConnect for connection " + context.getConnectionId(), t);
            }
        }
    }

    /**
     * Unregisters a connection by its ID, closes it, and dispatches {@link ConnectionLifecycleListener#onDisconnect(ConnectionContext)}.
     *
     * @param connectionId the ID of the connection to unregister
     * @return the removed connection context, or {@code null} if not found
     */
    public ConnectionContext unregisterConnection(String connectionId) {
        if (connectionId == null) {
            return null;
        }

        ConnectionContext removed = connections.remove(connectionId);
        if (removed != null) {
            try {
                removed.close();
            } catch (Throwable t) {
                DebugUtils.error("Error closing connection " + connectionId, t);
            }

            for (ConnectionLifecycleListener listener : listeners) {
                try {
                    listener.onDisconnect(removed);
                } catch (Throwable t) {
                    DebugUtils.error("Error dispatching onDisconnect for connection " + connectionId, t);
                }
            }
        }
        return removed;
    }

    /**
     * Unregisters a connection, closes it, and dispatches {@link ConnectionLifecycleListener#onDisconnect(ConnectionContext)}.
     *
     * @param context the connection context to unregister
     * @return the removed connection context, or {@code null} if not found
     */
    public ConnectionContext unregisterConnection(ConnectionContext context) {
        return context != null ? unregisterConnection(context.getConnectionId()) : null;
    }

    /**
     * Touches an active connection to refresh its last active timestamp and dispatches {@link ConnectionLifecycleListener#onHeartbeat(ConnectionContext)}.
     *
     * @param connectionId the ID of the connection to touch
     */
    public void touchConnection(String connectionId) {
        if (connectionId == null) {
            return;
        }
        ConnectionContext ctx = connections.get(connectionId);
        if (ctx != null) {
            touchContext(ctx);
        }
    }

    /**
     * Touches an active connection directly (no map lookup) to refresh its last
     * active timestamp and optionally dispatches
     * {@link ConnectionLifecycleListener#onHeartbeat(ConnectionContext)} at most
     * once per second per connection.
     *
     * @param context the connection context to touch
     */
    public void touchConnection(ConnectionContext context) {
        if (context != null) {
            touchContext(context);
        }
    }

    private void touchContext(ConnectionContext ctx) {
        ctx.touch();
        if (listeners.isEmpty() || !ctx.isAlive()) {
            return;
        }
        long now = System.nanoTime();
        if (!ctx.tryHeartbeat(now, HEARTBEAT_INTERVAL_NANOS)) {
            return;
        }
        for (ConnectionLifecycleListener listener : listeners) {
            try {
                listener.onHeartbeat(ctx);
            } catch (Throwable t) {
                logListenerError("Error dispatching onHeartbeat for connection " + ctx.getConnectionId(), t);
            }
        }
    }

    private void logListenerError(String message, Throwable t) {
        long now = System.currentTimeMillis();
        long last = lastListenerErrorLogMs.get();
        if (now - last >= LISTENER_ERROR_LOG_INTERVAL_MS && lastListenerErrorLogMs.compareAndSet(last, now)) {
            DebugUtils.error(message, t);
        }
    }

    /**
     * Dispatches an error notification for a connection by ID.
     *
     * @param connectionId the ID of the connection
     * @param cause the error cause
     */
    public void notifyError(String connectionId, Throwable cause) {
        if (connectionId == null) {
            return;
        }
        ConnectionContext ctx = connections.get(connectionId);
        if (ctx != null) {
            notifyError(ctx, cause);
        }
    }

    /**
     * Dispatches an error notification for a connection to all registered listeners.
     *
     * @param context the connection context
     * @param cause the error cause
     */
    public void notifyError(ConnectionContext context, Throwable cause) {
        if (context == null) {
            return;
        }
        for (ConnectionLifecycleListener listener : listeners) {
            try {
                listener.onError(context, cause);
            } catch (Throwable t) {
                DebugUtils.error("Error dispatching onError for connection " + context.getConnectionId(), t);
            }
        }
    }

    /**
     * Reclaims connections that have been idle for longer than the specified timeout.
     *
     * @param timeoutMs maximum allowed idle time in milliseconds
     * @return count of reclaimed connections
     */
    public int reclaimIdleConnections(long timeoutMs) {
        return reclaimIdleConnections(timeoutMs, null);
    }

    /**
     * Reclaims idle connections using a default timeout and optional per-protocol overrides.
     * A timeout of zero or less disables reclamation for connections matching that timeout.
     *
     * @param defaultTimeoutMs maximum allowed idle time in milliseconds
     * @param protocolTimeouts optional map of upper-case protocol name to timeout in milliseconds
     * @return count of reclaimed connections
     */
    public int reclaimIdleConnections(long defaultTimeoutMs, java.util.Map<String, Long> protocolTimeouts) {
        long now = System.currentTimeMillis();
        List<String> idleIds = new ArrayList<>();
        for (ConnectionContext ctx : connections.values()) {
            long timeoutMs = defaultTimeoutMs;
            if (protocolTimeouts != null && ctx.getProtocol() != null) {
                String protocol = ctx.getProtocol().toUpperCase(java.util.Locale.ROOT);
                if (protocolTimeouts.containsKey(protocol)) {
                    Long configured = protocolTimeouts.get(protocol);
                    timeoutMs = configured != null ? configured : 0L;
                }
            }
            if (timeoutMs > 0 && now - ctx.getLastActiveMs() >= timeoutMs) {
                idleIds.add(ctx.getConnectionId());
            }
        }

        int reclaimed = 0;
        for (String id : idleIds) {
            if (unregisterConnection(id) != null) {
                reclaimed++;
            }
        }
        return reclaimed;
    }

    /**
     * Gets a connection context by its ID.
     *
     * @param connectionId the connection ID
     * @return the connection context, or {@code null} if not found
     */
    public ConnectionContext getConnection(String connectionId) {
        return connections.get(connectionId);
    }

    /**
     * Checks if a connection ID is currently registered.
     *
     * @param connectionId the connection ID
     * @return true if registered, false otherwise
     */
    public boolean containsConnection(String connectionId) {
        return connectionId != null && connections.containsKey(connectionId);
    }

    /**
     * Returns an unmodifiable view of all registered connections.
     *
     * @return collection of active connection contexts
     */
    public Collection<ConnectionContext> getAllConnections() {
        return Collections.unmodifiableCollection(connections.values());
    }

    /**
     * Gets the total number of active registered connections.
     *
     * @return active connection count
     */
    public int getActiveConnectionCount() {
        return connections.size();
    }

    /**
     * Closes and unregisters all active connections.
     */
    public void closeAll() {
        List<String> ids = new ArrayList<>(connections.keySet());
        for (String id : ids) {
            unregisterConnection(id);
        }
    }
}
