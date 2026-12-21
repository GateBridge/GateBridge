package hexacloud.core.server;

/**
 * Explicit lifecycle state shared by the built-in transports.
 */
public enum TransportState {
    NEW,
    STARTING,
    RUNNING,
    STOPPING,
    STOPPED
}
