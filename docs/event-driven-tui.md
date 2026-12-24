# Event-Driven Terminal UI

The GateBridge TUI (`java/src-tui`) is built on `tui4j`'s event-driven runtime and
receives domain events from the global `ClusterEventBusManager`.

## Runtime model

1. **tui4j Program loop** — owns terminal input parsing, resize events, alternate
   screen handling and rendering. GateBridge does not implement a custom input reader,
   ANSI parser or native signal handler.
2. **External refresh messages** — background code calls
   `TerminalUI.triggerRedraw()`, which sends `GateBridgeTuiApp.ExternalRefreshMsg`
   into the running tui4j `Program`.
3. **Immutable snapshots** — renderers read `NodeView` snapshots (`NodeView.from(...)`)
   instead of live mutable `ServerNode` fields, avoiding torn reads while ping or
   telemetry threads update state.

## Event propagation

Cluster event buses bubble events to the global event bus (`EventBusManager.GLOBAL`).
`TerminalUI` subscribes to:

- `NodeStatusChanged`
- `NodeTelemetryUpdated`
- `NodeEventSubmitted`
- `NodeRegistered` / `NodeDeregistered`
- `ClusterRegistered`

Events refresh the dashboard and populate the **RECENT EVENTS** feed with relative
timestamps (for example `[15s] CustomEvent: myMessage`). A global event interceptor
observes custom and system events for display.

## Alternate screen and terminal cleanup

The alternate screen buffer, cursor visibility and terminal raw mode are controlled by
`tui4j`. Exit the TUI through its quit key; if a terminal is left in raw/alternate mode
after an abnormal termination, run `reset` (or `tput rmcup` / `stty sane`) in the shell.
