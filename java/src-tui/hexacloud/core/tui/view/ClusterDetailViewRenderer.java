package hexacloud.core.tui.view;

import java.util.List;

import dev.watashi.tui4j.view.View;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.model.ServerNode;
import hexacloud.core.tui.TerminalUI;
import hexacloud.core.tui.TuiState;
import hexacloud.core.utils.common.DebugUtils;

/**
 * Renders the Cluster Detail screen (policies, services/telemetry, cluster
 * logs) as a tui4j {@link View}, preserving the previous layout and content.
 */
public class ClusterDetailViewRenderer {
    private final TerminalUI tui;

    public ClusterDetailViewRenderer(TerminalUI tui) {
        this.tui = tui;
    }

    public View view(int width, int height) {
        TuiState state = tui.state();
        int w = Math.max(80, width);
        int h = Math.max(24, height);

        return View.canvas(w, h, canvas -> {
            TuiPanels.header(canvas, w, state.selectedClusterName + " - Cluster Console");
            TuiPanels.panel(canvas, 1, 4, 28, 13, "POLICIES & LIMITS", false);
            TuiPanels.panel(canvas, 30, 4, w - 1, 13,
                    "SERVICES / TELEMETRY (" + state.nodes.size() + ")", true);
            TuiPanels.panel(canvas, 1, 14, w - 1, h - 3, "CONSOLE LOGS FOR " + state.selectedClusterName, false);

            int x = 3;
            int cx = x + write(canvas, x, 5, "Active:   ", TuiPanels.WHITE_BOLD, 24);
            write(canvas, cx, 5, state.selectedClusterName, TuiPanels.PLAIN, 24 - (cx - x));
            cx = x + write(canvas, x, 6, "Security: ", TuiPanels.PLAIN, 24);
            write(canvas, cx, 6, state.targetRequireToken ? "Token Required" : "Optional",
                    state.targetRequireToken ? TuiPanels.GREEN : TuiPanels.PLAIN, 24 - (cx - x));

            Cluster currentCluster = ClusterRegistry.getInstance().getCluster(state.selectedClusterName);
            String secretDisplay = (currentCluster != null && currentCluster.getSecret() != null
                    && !currentCluster.getSecret().isEmpty()) ? currentCluster.getSecret() : "None";
            if (secretDisplay.length() > 14) secretDisplay = secretDisplay.substring(0, 11) + "...";
            cx = x + write(canvas, x, 7, "Token:    ", TuiPanels.PLAIN, 24);
            write(canvas, cx, 7, secretDisplay, TuiPanels.PLAIN, 24 - (cx - x));

            String ips = state.targetAllowedIps.isEmpty() ? "Any Client Allowed" : state.targetAllowedIps;
            if (ips.length() > 14) ips = ips.substring(0, 11) + "...";
            cx = x + write(canvas, x, 8, "Allowed:  ", TuiPanels.PLAIN, 24);
            write(canvas, cx, 8, ips, TuiPanels.PLAIN, 24 - (cx - x));
            cx = x + write(canvas, x, 9, "Limits:   ", TuiPanels.PLAIN, 24);
            write(canvas, cx, 9, state.targetRateLimitRequests + " reqs / "
                    + state.targetRateLimitDurationSeconds + "s", TuiPanels.PLAIN, 24 - (cx - x));
            TuiPanels.text(canvas, x, 10, "Timeout:  " + state.targetTimeoutMs + " ms", TuiPanels.PLAIN, 24);
            TuiPanels.text(canvas, x, 11, "Ping Int: " + state.globalPingInterval + "s", TuiPanels.PLAIN, 24);
            String routeMode = currentCluster != null ? currentCluster.getRoutingMode().name() : "N/A";
            cx = x + write(canvas, x, 12, "RouteMode:", TuiPanels.PLAIN, 24);
            write(canvas, cx, 12, routeMode, TuiPanels.PLAIN, 24 - (cx - x));

            int hostColWidth = Math.max(22, (w - 31) - 6 - 12 - 4);
            String headerLine = String.format("%-" + hostColWidth + "s %-6s %-12s",
                    "SERVICE HOST", "PORT", "STATUS");
            TuiPanels.text(canvas, 32, 5, headerLine, TuiPanels.WHITE_BOLD, w - 34);

            tui.adjustServicesViewport(7);
            int y = 6;
            if (state.nodes.isEmpty()) {
                TuiPanels.text(canvas, 32, y, "No services registered.", TuiPanels.MUTED, w - 34);
            } else {
                for (int i = 0; i < 7; i++) {
                    int index = state.servicesViewportStart + i;
                    if (index >= state.nodes.size()) break;
                    ServerNode node = state.nodes.get(index);
                    if (index == state.selectedNodeIndex) {
                        canvas.fill(31, y, w - 33, 1, ' ', TuiPanels.SELECTED_FOCUSED);
                    }
                    String prefix = index == state.selectedNodeIndex ? "▸ " : "  ";
                    String hostStr = node.host() + (node.runtime().isEmpty() ? "" : " [" + node.runtime() + "]");
                    String portStr = node.port() == 0 ? "-" : String.valueOf(node.port());
                    String line = String.format("%s%-" + hostColWidth + "s %-6s ",
                            prefix, hostStr, portStr);
                    int lx = 32 + write(canvas, 32, y, line, TuiPanels.PLAIN, w - 34);
                    lx += write(canvas, lx, y, node.status().name(),
                            TuiPanels.statusStyle(node.status().name()), w - 34 - (lx - 32));
                    if ("ONLINE".equals(node.status().name())) {
                        write(canvas, lx, y, " (" + node.latencyMs() + "ms)",
                                TuiPanels.PLAIN, w - 34 - (lx - 32));
                    }
                    y++;
                }
                if (state.servicesViewportStart > 0) {
                    canvas.text(w - 3, 6, "▲", TuiPanels.WHITE_BOLD);
                }
                if (state.servicesViewportStart + 7 < state.nodes.size()) {
                    canvas.text(w - 3, 12, "▼", TuiPanels.WHITE_BOLD);
                }
            }

            int logsLinesCount = h - 19;
            List<DebugUtils.LogEntry> filteredLogs = DebugUtils.getClusterLogs(state.selectedClusterName);
            if (filteredLogs.isEmpty()) {
                TuiPanels.text(canvas, 3, 15, "No logs recorded for this cluster.", TuiPanels.PLAIN, w - 6);
            } else {
                int startIdx = Math.max(0, filteredLogs.size() - logsLinesCount);
                int ly = 15;
                for (int i = startIdx; i < filteredLogs.size() && ly < h - 3; i++) {
                    DebugUtils.LogEntry entry = filteredLogs.get(i);
                    TuiPanels.logLine(canvas, 3, ly, entry, w - 6, false);
                    ly++;
                }
            }

            StringBuilder controls = new StringBuilder(" [Backspc] Back");
            if (tui.nodeConfigurationEnabled()) controls.append("  [Enter] Node Config");
            if (tui.gatewayManagementEnabled() && !tui.readOnly()) controls.append("  [G] Gateway");
            if (tui.nodeManagementEnabled() && !tui.readOnly()) controls.append("  [A] Add  [D] Delete");
            if (!tui.readOnly()) {
                controls.append("  [I] IPs  [T] Timeout");
                if (tui.tokenManagementEnabled()) {
                    controls.append("  [K] Token  [S] Secure");
                }
            }
            int kx = 1 + write(canvas, 1, h - 2, "Controls:", TuiPanels.WHITE_BOLD, w - 2);
            write(canvas, kx, h - 2, controls.toString(), TuiPanels.PLAIN, w - 2 - (kx - 1));
        });
    }

    private int write(dev.watashi.tui4j.view.Canvas canvas, int x, int y, String text,
                      dev.watashi.tui4j.style.Style style, int maxWidth) {
        if (maxWidth <= 0) return 0;
        String clipped = dev.watashi.tui4j.style.Width.truncate(text, maxWidth);
        canvas.text(x, y, clipped, style);
        return dev.watashi.tui4j.style.Width.of(clipped);
    }
}
