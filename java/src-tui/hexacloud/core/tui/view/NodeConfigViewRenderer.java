package hexacloud.core.tui.view;

import java.util.List;

import dev.watashi.tui4j.style.Style;
import dev.watashi.tui4j.view.Canvas;
import dev.watashi.tui4j.view.View;

import hexacloud.core.model.ServerNode;
import hexacloud.core.tui.TerminalUI;
import hexacloud.core.tui.TuiState;
import hexacloud.core.utils.common.DebugUtils;

/**
 * Renders the Node Configuration screen (ping settings, live telemetry,
 * per-service logs) as a tui4j {@link View}, preserving the previous
 * layout and content.
 */
public class NodeConfigViewRenderer {
    private final TerminalUI tui;

    public NodeConfigViewRenderer(TerminalUI tui) {
        this.tui = tui;
    }

    public View view(int width, int height) {
        TuiState state = tui.state();
        int w = Math.max(80, width);
        int h = Math.max(24, height);
        if (state.nodes.isEmpty() || state.selectedNodeIndex >= state.nodes.size()) {
            return View.canvas(w, h, canvas -> TuiPanels.header(canvas, w, "Node Config Panel"));
        }
        ServerNode node = state.nodes.get(state.selectedNodeIndex);

        return View.canvas(w, h, canvas -> {
            TuiPanels.header(canvas, w, "Node Config Panel");
            TuiPanels.panel(canvas, 1, 4, w - 1, 13,
                    "NODE CONFIGURATION PANEL - " + node.getFullHost(), true);

            boolean canEdit = !tui.readOnly() && tui.nodeConfigurationEnabled();
            int x = 3;
            int maxLeft = w / 2 - 5;
            field(canvas, x, 5, "Host:   ", node.host(), TuiPanels.PLAIN, maxLeft);
            field(canvas, x, 6, "Port:   ", String.valueOf(node.port()), TuiPanels.PLAIN, maxLeft);
            field(canvas, x, 7, "Status: ", node.status().name(),
                    TuiPanels.statusStyle(node.status().name()), maxLeft);

            Style protocolStyle = switch (node.pingProtocol()) {
                case NONE -> TuiPanels.RED;
                default -> TuiPanels.PLAIN;
            };
            field(canvas, x, 8, (canEdit ? "[P] " : "") + "Ping Proto: ",
                    String.valueOf(node.pingProtocol()), protocolStyle, maxLeft);
            field(canvas, x, 9, (canEdit ? "[E] " : "") + "Path/Route: ",
                    node.pingPath(), TuiPanels.PLAIN, maxLeft);
            field(canvas, x, 10, (canEdit ? "[H] " : "") + "Header: ",
                    node.pingHeaderName() == null ? "None" : node.pingHeaderName(),
                    TuiPanels.PLAIN, maxLeft);
            field(canvas, x, 11, (canEdit ? "[V] " : "") + "Token:  ",
                    node.pingHeaderValue() == null ? "None" : node.pingHeaderValue(),
                    TuiPanels.PLAIN, maxLeft);
            field(canvas, x, 12, "Mutability: ", node.isDynamic() ? "DYNAMIC" : "STATIC",
                    TuiPanels.PLAIN, maxLeft);

            int xSep = w / 2 - 1;
            int xTele = xSep + 2;
            for (int row = 5; row <= 12; row++) {
                canvas.text(xSep, row, "│", TuiPanels.PLAIN);
            }
            int maxTele = w - xTele - 2;
            canvas.text(xTele, 5, "Live Telemetry Metrics:", TuiPanels.WHITE_BOLD);
            String runtimeDisplay = node.runtime().isEmpty()
                    ? node.pingProtocol().getFriendlyName() : node.runtime();
            field(canvas, xTele, 6, "Runtime/Lang: ", runtimeDisplay, TuiPanels.PLAIN, maxTele);
            boolean online = "ONLINE".equals(node.status().name());
            field(canvas, xTele, 7, "Latency(RTT): ",
                    online ? node.latencyMs() + " ms" : "-", TuiPanels.PLAIN, maxTele);
            field(canvas, xTele, 8, "CPU Load:     ",
                    online ? String.format("%.1f %%", node.cpuUsage()) : "-", TuiPanels.PLAIN, maxTele);
            field(canvas, xTele, 9, "RAM Memory:   ",
                    online ? String.format("%.1f MB", node.ramUsage()) : "-", TuiPanels.PLAIN, maxTele);

            TuiPanels.panel(canvas, 1, 14, w - 1, h - 3,
                    "CONSOLE LOGS FOR SERVICE " + node.getFullHost(), false);
            int logsLinesCount = h - 18;
            List<DebugUtils.LogEntry> serviceLogs =
                    DebugUtils.getServiceLogs(state.selectedClusterName, node.getFullHost());
            if (serviceLogs.isEmpty()) {
                TuiPanels.text(canvas, 3, 15, "No logs recorded for this service.",
                        TuiPanels.PLAIN, w - 6);
            } else {
                int startIdx = Math.max(0, serviceLogs.size() - logsLinesCount);
                int y = 15;
                for (int i = startIdx; i < serviceLogs.size() && y < h - 3; i++) {
                    DebugUtils.LogEntry entry = serviceLogs.get(i);
                    TuiPanels.logLine(canvas, 3, y, entry, w - 6, false);
                    y++;
                }
            }

            String controls = " [Backspace] Console"
                    + (canEdit ? "  [P] Toggle Ping  [E] Change Path  [H] Header Name  [V] Value" : "");
            int cx = 1 + write(canvas, 1, h - 2, "Controls:", TuiPanels.WHITE_BOLD, w - 2);
            write(canvas, cx, h - 2, controls, TuiPanels.PLAIN, w - 2 - (cx - 1));
        });
    }

    private void field(Canvas canvas, int x, int y, String label, String value,
                       Style valueStyle, int maxWidth) {
        int cx = x + write(canvas, x, y, label, TuiPanels.WHITE_BOLD, maxWidth);
        write(canvas, cx, y, value, valueStyle, maxWidth - (cx - x));
    }

    private int write(Canvas canvas, int x, int y, String text, Style style, int maxWidth) {
        if (maxWidth <= 0) return 0;
        String clipped = dev.watashi.tui4j.style.Width.truncate(text, maxWidth);
        canvas.text(x, y, clipped, style);
        return dev.watashi.tui4j.style.Width.of(clipped);
    }
}
