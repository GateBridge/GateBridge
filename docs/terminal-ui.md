# DevOps Terminal UI (TUI)

The DevOps TUI is an optional operator dashboard implemented in `java/src-tui` on
top of the external `tui4j` library (`io.github.watashi-00:tui4j`). It is added to
the Java 17 and Java 21 builds, and is **not** started by the headless
`hexacloud.cli.EdgeMain` entrypoint. The shaded `-edge.jar` excludes `tui4j`.

## Keyboard and rendering

Terminal input, alternate-screen switching, resize handling and rendering are owned by
`tui4j` (`dev.watashi.tui4j.Program`, `KeyMsg`, `View`, `Canvas`, `Style`). GateBridge
does not ship a JNI terminal wrapper, C source, `.so`/`.dll`/`.dylib` binaries or a
custom ANSI escape parser; earlier documentation describing `NativeTerminal`,
`AnsiEscapeParser`, `TerminalScanner` and `c/hexaterminal.c` described removed dead code.

Key handling in GateBridge is split across:

- `TuiKeyHandler` — maps tui4j key names ("up", "down", "enter", ...) to TUI actions.
- `TuiPrompts` / `TuiPrompt` — modal prompts for node, cluster and configuration edits.
- `GateBridgeTuiApp` — tui4j application model/update/view wiring.

## Structure

- `TerminalUI` / `TerminalUiFactory` — coordinator and factory implementing
  `hexacloud.core.ports.TerminalUiPort`.
- `TuiState` — in-memory dashboard state.
- `NodeView` — immutable node snapshots consumed by renderers.
- `view/DashboardViewRenderer`, `view/ClusterDetailViewRenderer`,
  `view/NodeConfigViewRenderer`, `view/FullLogsViewRenderer`, `view/TuiPanels` —
  dashboard panels.
- `TuiConstants` — labels and refresh constants.

## Dashboard features

- Live system information (memory, CPU, thread breakdown).
- Cluster/node list with status and telemetry, plus node configuration (timeouts,
  rate limits, ping settings).
- Recent events feed populated from the global event bus.
- Log panel: optional `redirectSystemOut` captures `System.out`/`System.err` into the
  TUI log pane.
- Toggle mode: detach/reattach the dashboard while keeping console logging.

## Running

```bash
./show_case/run.sh
```

`Main` reads an optional `GATEBRIDGE_TUI_TOKEN` environment variable for the demo
cluster; no secret is hardcoded. For production/headless deployments use `EdgeMain`
(`docs/deployment.md`).
