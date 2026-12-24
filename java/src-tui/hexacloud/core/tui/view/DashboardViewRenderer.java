package hexacloud.core.tui.view;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.watashi.tui4j.style.Color;
import dev.watashi.tui4j.style.Style;
import dev.watashi.tui4j.widget.ProgressBar;
import dev.watashi.tui4j.widget.Table;
import dev.watashi.tui4j.view.Canvas;
import dev.watashi.tui4j.view.View;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.model.ServerNode;
import hexacloud.core.tui.TerminalUI;
import hexacloud.core.tui.TuiState;
import hexacloud.core.tui.TuiTreeNode;
import hexacloud.core.tui.TuiTreeNode.NodeType;
import hexacloud.core.utils.common.Casts;
import hexacloud.core.utils.common.DebugUtils;

/**
 * Renders the main DevOps Dashboard as a tui4j {@link View}: status bar,
 * cluster list driving a node table, recent logs strip and system bars,
 * with Tab-cycled panel focus. Narrow terminals stack the panels.
 */
public class DashboardViewRenderer {
    private final TerminalUI tui;

    private static boolean cpuErrorLogged = false;

    public DashboardViewRenderer(TerminalUI tui) {
        this.tui = tui;
    }

    public static List<TuiTreeNode> flattenVisibleNodes(List<TuiTreeNode> rootNodes) {
        List<TuiTreeNode> visibleList = new ArrayList<>();
        if (rootNodes != null) {
            for (TuiTreeNode root : rootNodes) {
                collectVisibleNodes(root, visibleList);
            }
        }
        return visibleList;
    }

    private static void collectVisibleNodes(TuiTreeNode node, List<TuiTreeNode> list) {
        list.add(node);
        if (node.isExpanded() && node.getChildren() != null) {
            for (TuiTreeNode child : node.getChildren()) {
                collectVisibleNodes(child, list);
            }
        }
    }

    public void updateTreeNodes(TuiState state) {
        Set<String> expandedIds = new HashSet<>();
        collectExpandedIds(state.rootTreeNodes, expandedIds);
        boolean isInitial = state.rootTreeNodes.isEmpty();

        state.rootTreeNodes.clear();

        Set<String> processedClusters = new HashSet<>();

        if (!state.gateways.isEmpty()) {
            for (TuiState.GatewayConfig gw : state.gateways) {
                String gwId = "gw:" + gw.gatewayName + ":" + (gw.clusterName != null ? gw.clusterName : "");
                String dataBadge = "[Data: :" + gw.port + " " + (gw.running ? "ONLINE" : "OFFLINE") + "]";
                String mgmtBadge = "[Mgmt: :" + gw.adminPort + " " + (gw.running ? "ONLINE" : "OFFLINE") + "]";
                String gwLabel = "GATEWAY: " + gw.gatewayName + "  " + dataBadge + " " + mgmtBadge;

                TuiTreeNode gwNode = new TuiTreeNode(NodeType.GATEWAY, gwId, gwLabel, 0);
                gwNode.setData(gw);
                if (!isInitial) {
                    gwNode.setExpanded(expandedIds.contains(gwId));
                }
                state.rootTreeNodes.add(gwNode);

                if (gw.clusterName != null && !gw.clusterName.isEmpty()) {
                    processedClusters.add(gw.clusterName);
                    String routeId = gwId + ":route:/proxy/**";
                    TuiTreeNode routeNode = new TuiTreeNode(NodeType.ROUTE, routeId, "Ingress Route: /proxy/**", 1);
                    if (!isInitial) {
                        routeNode.setExpanded(expandedIds.contains(routeId));
                    }
                    gwNode.addChild(routeNode);

                    Cluster c = ClusterRegistry.getInstance().getCluster(gw.clusterName);
                    String modeStr = (c != null) ? c.getRoutingMode().name() : "HYBRID";
                    String clusterId = routeId + ":cluster:" + gw.clusterName;
                    TuiTreeNode clusterNode = new TuiTreeNode(NodeType.CLUSTER, clusterId,
                            "TARGET CLUSTER: " + gw.clusterName + " (Mode: " + modeStr + ")", 2);
                    clusterNode.setData(gw.clusterName);
                    if (!isInitial) {
                        clusterNode.setExpanded(expandedIds.contains(clusterId));
                    }
                    routeNode.addChild(clusterNode);

                    List<ServerNode> nodes = (c != null) ? c.getCluster() : java.util.Collections.emptyList();
                    for (int i = 0; i < nodes.size(); i++) {
                        ServerNode node = nodes.get(i);
                        String nodeId = clusterId + ":node:" + node.getFullHost();
                        String nodeLabel = "Node " + (i + 1) + ": " + node.getFullHost()
                                + "  [" + node.status().name() + "] (" + node.latencyMs() + "ms)";
                        TuiTreeNode nodeItem = new TuiTreeNode(NodeType.SERVER_NODE, nodeId, nodeLabel, 3);
                        nodeItem.setData(node);
                        clusterNode.addChild(nodeItem);
                    }
                }
            }
        }

        // Add orphan clusters not assigned to any gateway
        java.util.Collection<Cluster> allClusters = ClusterRegistry.getInstance().getClusters();
        for (Cluster c : allClusters) {
            if (!processedClusters.contains(c.getClusterName())) {
                String clusterId = "cluster:" + c.getClusterName();
                TuiTreeNode clNode = new TuiTreeNode(NodeType.CLUSTER, clusterId,
                        "TARGET CLUSTER: " + c.getClusterName() + " (Mode: " + c.getRoutingMode().name() + ")", 0);
                clNode.setData(c.getClusterName());
                if (!isInitial) {
                    clNode.setExpanded(expandedIds.contains(clusterId));
                }
                state.rootTreeNodes.add(clNode);

                List<ServerNode> nodes = c.getCluster();
                for (int i = 0; i < nodes.size(); i++) {
                    ServerNode node = nodes.get(i);
                    String nodeId = clusterId + ":node:" + node.getFullHost();
                    String nodeLabel = "Node " + (i + 1) + ": " + node.getFullHost()
                            + "  [" + node.status().name() + "] (" + node.latencyMs() + "ms)";
                    TuiTreeNode nodeItem = new TuiTreeNode(NodeType.SERVER_NODE, nodeId, nodeLabel, 1);
                    nodeItem.setData(node);
                    clNode.addChild(nodeItem);
                }
            }
        }
    }

    private void collectExpandedIds(List<TuiTreeNode> nodes, Set<String> expandedIds) {
        if (nodes == null) return;
        for (TuiTreeNode node : nodes) {
            if (node.isExpanded()) {
                expandedIds.add(node.getId());
            }
            collectExpandedIds(node.getChildren(), expandedIds);
        }
    }

    /** Renders the dashboard into a {@code width} x {@code height} view. */
    public View view(int width, int height) {
        TuiState state = tui.state();
        int w = Math.max(20, width);
        int h = Math.max(8, height);
        syncClusterSelection(state);
        trackLastSeen(state);

        return View.canvas(w, h, canvas -> {
            drawStatusBar(canvas, state, w);
            drawFooter(canvas, state, w, h);
            int areaY = 1;
            int areaH = h - 2;
            if (areaH < 4) {
                return;
            }
            if (w < 64) {
                drawStacked(canvas, state, w, areaY, areaH);
            } else {
                drawGrid(canvas, state, w, areaY, areaH);
            }
        });
    }

    /** Normal layout: clusters | nodes on top, logs | system below. */
    private void drawGrid(Canvas canvas, TuiState state, int w, int areaY, int areaH) {
        int bottomH = areaH >= 18 ? Math.min(18, Math.max(7, areaH * 42 / 100)) : Math.max(4, areaH / 3);
        int topH = areaH - bottomH - 1;
        int leftW = Math.max(24, Math.min(42, w * 32 / 100));
        int rightX = leftW + 1;
        int rightW = w - rightX;
        int bottomY = areaY + topH + 1;
        int systemW = Math.max(26, Math.min(40, w * 30 / 100));
        int logsW = w - systemW - 1;

        drawClusters(canvas, state, 0, areaY, leftW, topH);
        drawNodes(canvas, state, rightX, areaY, rightW, topH);
        drawLogs(canvas, state, 0, bottomY, logsW, bottomH);
        drawSystem(canvas, state, logsW + 1, bottomY, systemW, bottomH);
    }

    /** Narrow layout: clusters, nodes and logs stacked; no system panel. */
    private void drawStacked(Canvas canvas, TuiState state, int w, int areaY, int areaH) {
        int logsH = Math.max(3, areaH / 4);
        int rest = areaH - logsH - 2;
        int clustersH = Math.max(3, rest / 3);
        int nodesH = Math.max(3, rest - clustersH);
        drawClusters(canvas, state, 0, areaY, w, clustersH);
        drawNodes(canvas, state, 0, areaY + clustersH + 1, w, nodesH);
        drawLogs(canvas, state, 0, areaY + clustersH + nodesH + 2, w, logsH);
    }

    private void drawStatusBar(Canvas canvas, TuiState state, int w) {
        int[] counts = aggregateCounts(state);
        String clock = java.time.LocalTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        int cx = 1;
        cx += TuiPanels.text(canvas, cx, 0, w >= 110 ? tui.displayName() : "GateBridge",
                TuiPanels.WHITE_BOLD, w - cx - 1);
        TuiState.GatewayConfig gw = selectedGateway(state);
        if (gw != null) {
            cx += TuiPanels.text(canvas, cx, 0, "  " + gw.gatewayName + " :" + gw.port + " ",
                    TuiPanels.PLAIN, w - cx - 1);
            cx += TuiPanels.text(canvas, cx, 0, gw.running ? "●" : "○",
                    gw.running ? TuiPanels.GREEN : TuiPanels.RED, w - cx - 1);
            cx += TuiPanels.text(canvas, cx, 0, "  Mgmt :" + gw.adminPort + " ",
                    TuiPanels.PLAIN, w - cx - 1);
            cx += TuiPanels.text(canvas, cx, 0, gw.running ? "●" : "○",
                    gw.running ? TuiPanels.GREEN : TuiPanels.RED, w - cx - 1);
        }
        String summary = "  " + counts[0] + " nodes · " + counts[1] + " online · "
                + counts[2] + " offline" + (counts[3] > 0 ? " · " + counts[3] + " unstable" : "");
        cx += TuiPanels.text(canvas, cx, 0, summary, TuiPanels.PLAIN, w - cx - 1);
        int clockX = w - clock.length() - 1;
        if (clockX > cx + 1) {
            canvas.text(clockX, 0, clock, TuiPanels.MUTED);
        }
    }

    private void drawClusters(Canvas canvas, TuiState state, int x, int y, int w, int h) {
        boolean focused = state.activePanel == hexacloud.core.tui.TuiConstants.PANEL_CLUSTERS;
        TuiPanels.panel(canvas, x, y, x + w - 1, y + h - 1, "Clusters", focused);
        int innerX = x + 2;
        int innerW = w - 4;
        int innerY = y + 1;
        int innerH = h - 2;
        if (innerW <= 0 || innerH <= 0) {
            return;
        }
        int row = innerY;
        TuiState.GatewayConfig gw = selectedGateway(state);
        if (gw != null && innerH >= 4) {
            int cx = innerX + TuiPanels.text(canvas, innerX, row,
                    (gw.running ? "▾ " : "▸ ") + gw.gatewayName + " ", TuiPanels.WHITE_BOLD, innerW);
            TuiPanels.text(canvas, cx, row, gw.running ? "●" : "○",
                    gw.running ? TuiPanels.GREEN : TuiPanels.RED, innerW - (cx - innerX));
            row++;
            TuiPanels.text(canvas, innerX, row, "  /proxy/**", TuiPanels.MUTED, innerW);
            row++;
        }
        int listH = innerY + innerH - row;
        if (state.clusterNames.isEmpty()) {
            TuiPanels.text(canvas, innerX, row, "No clusters registered.", TuiPanels.MUTED, innerW);
            return;
        }
        int offset = windowOffset(state.selectedClusterIndex, listH, state.clusterNames.size());
        for (int i = 0; i < listH && offset + i < state.clusterNames.size(); i++) {
            int index = offset + i;
            String name = state.clusterNames.get(index);
            int[] counts = clusterCounts(name);
            String count = counts[0] + "/" + counts[1];
            boolean selected = index == state.selectedClusterIndex;
            int ry = row + i;
            if (selected) {
                canvas.fill(x + 1, ry, w - 2, 1, ' ',
                        focused ? TuiPanels.SELECTED_FOCUSED : TuiPanels.SELECTED);
            }
            Style base = selected ? Style.of().bold() : TuiPanels.PLAIN;
            if (selected) {
                base = Style.ink(Color.ansi(15),
                        (focused ? TuiPanels.SELECTED_FOCUSED : TuiPanels.SELECTED).bg(),
                        true, false, false, false, false, false);
            }
            int cx = innerX + TuiPanels.text(canvas, innerX, ry,
                    selected ? "▸ " : "  ", focused && selected ? TuiPanels.ACCENT_BOLD : base, innerW);
            int nameW = Math.max(0, innerW - (cx - innerX) - count.length() - 1);
            cx += TuiPanels.text(canvas, cx, ry, name, base, nameW);
            Style countStyle = counts[1] == 0 ? TuiPanels.MUTED
                    : counts[0] == counts[1] ? TuiPanels.GREEN
                    : counts[0] == 0 ? TuiPanels.RED : TuiPanels.YELLOW;
            if (selected) {
                countStyle = Style.ink(countStyle.fg(),
                        (focused ? TuiPanels.SELECTED_FOCUSED : TuiPanels.SELECTED).bg(),
                        true, false, false, false, false, false);
            }
            TuiPanels.text(canvas, x + w - 2 - count.length(), ry, count, countStyle, count.length());
        }
        scrollIndicators(canvas, x + w - 2, innerY, innerH, offset, listH, state.clusterNames.size());
    }

    private void drawNodes(Canvas canvas, TuiState state, int x, int y, int w, int h) {
        boolean focused = state.activePanel == hexacloud.core.tui.TuiConstants.PANEL_NODES;
        Cluster cluster = ClusterRegistry.getInstance().getCluster(state.selectedClusterName);
        String mode = cluster != null ? cluster.getRoutingMode().name() : "HYBRID";
        String title = state.selectedClusterName.isEmpty()
                ? "Nodes" : state.selectedClusterName + " · " + mode;
        TuiPanels.panel(canvas, x, y, x + w - 1, y + h - 1, title, focused);
        int innerX = x + 2;
        int innerW = w - 4;
        int innerY = y + 1;
        int innerH = h - 2;
        if (innerW <= 0 || innerH <= 0) {
            return;
        }
        if (state.nodes.isEmpty()) {
            TuiPanels.text(canvas, innerX, innerY, "No nodes registered.", TuiPanels.MUTED, innerW);
            if (!tui.readOnly() && tui.nodeManagementEnabled() && innerH > 1) {
                TuiPanels.text(canvas, innerX, innerY + 1, "Press n to add a node.",
                        TuiPanels.MUTED, innerW);
            }
            return;
        }
        boolean showLastSeen = innerW >= 52;
        boolean showProtocol = innerW >= 42;
        int statusW = 8;
        int latencyW = 8;
        int protocolW = showProtocol ? 9 : 0;
        int lastSeenW = showLastSeen ? 10 : 0;
        int separators = 3 * ((showProtocol ? 1 : 0) + (showLastSeen ? 1 : 0) + 2);
        int nodeW = Math.min(30, Math.max(10, innerW - statusW - latencyW - protocolW - lastSeenW - separators));

        List<Table.Column> columns = new ArrayList<>();
        columns.add(Table.Column.of("Node", nodeW));
        columns.add(Table.Column.of("Status", statusW));
        columns.add(Table.Column.of("Latency", latencyW));
        if (showProtocol) columns.add(Table.Column.of("Protocol", protocolW));
        if (showLastSeen) columns.add(Table.Column.of("Last seen", lastSeenW));

        List<List<String>> rows = new ArrayList<>();
        List<List<Style>> cellStyles = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (ServerNode node : state.nodes) {
            String status = node.status().name();
            List<String> rowCells = new ArrayList<>();
            rowCells.add(node.getFullHost().replaceFirst("^[a-zA-Z]+://", ""));
            rowCells.add(switch (status) {
                case "ONLINE" -> "● ON";
                case "UNSTABLE" -> "◐ UNST";
                default -> "○ OFF";
            });
            rowCells.add("ONLINE".equals(status) ? node.latencyMs() + " ms" : "-");
            if (showProtocol) rowCells.add(node.pingProtocol().name());
            if (showLastSeen) rowCells.add(lastSeen(state, node, now));
            rows.add(rowCells);
            List<Style> styles = new ArrayList<>();
            styles.add(TuiPanels.PLAIN);
            styles.add(TuiPanels.statusStyle(status));
            styles.add(TuiPanels.PLAIN);
            if (showProtocol) styles.add(TuiPanels.PLAIN);
            if (showLastSeen) styles.add(TuiPanels.MUTED);
            cellStyles.add(styles);
        }
        int selected = Math.max(0, Math.min(state.selectedNodeIndex, state.nodes.size() - 1));
        Table.State table = new Table.State(columns, rows, false,
                Style.of().bold().fg(Color.ansi(8)))
                .withCellStyles(cellStyles)
                .withSelectedIndex(selected)
                .withSelectedStyle(focused ? TuiPanels.SELECTED_FOCUSED : TuiPanels.SELECTED)
                .withMaxRows(Math.max(1, innerH - 1));
        canvas.draw(innerX, innerY, Table.view(table));
    }

    private void drawLogs(Canvas canvas, TuiState state, int x, int y, int w, int h) {
        boolean focused = state.activePanel == hexacloud.core.tui.TuiConstants.PANEL_LOGS;
        TuiPanels.panel(canvas, x, y, x + w - 1, y + h - 1, "Logs", focused);
        int innerX = x + 2;
        int innerW = w - 4;
        int innerY = y + 1;
        int innerH = h - 2;
        if (innerW <= 0 || innerH <= 0) {
            return;
        }
        List<DebugUtils.LogEntry> logs = DebugUtils.getDashboardLogs();
        if (logs.isEmpty()) {
            TuiPanels.text(canvas, innerX, innerY, "No logs recorded yet.", TuiPanels.MUTED, innerW);
            return;
        }
        int selected = state.dashboardLogIndex < 0
                ? logs.size() - 1 : Math.min(state.dashboardLogIndex, logs.size() - 1);
        int offset = windowOffset(selected, innerH, logs.size());
        for (int i = 0; i < innerH && offset + i < logs.size(); i++) {
            int index = offset + i;
            TuiPanels.logLine(canvas, innerX, innerY + i, logs.get(index), innerW,
                    focused && index == selected);
        }
        scrollIndicators(canvas, x + w - 2, innerY, innerH, offset, innerH, logs.size());
    }

    private void drawSystem(Canvas canvas, TuiState state, int x, int y, int w, int h) {
        TuiPanels.panel(canvas, x, y, x + w - 1, y + h - 1, "System", false);
        int innerX = x + 2;
        int innerW = w - 4;
        int innerY = y + 1;
        int innerH = h - 2;
        if (innerW <= 0 || innerH <= 0) {
            return;
        }
        long usedMem = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
        long allocatedMem = Runtime.getRuntime().totalMemory() / (1024 * 1024);
        long maxMem = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        double cpu = cpuLoadPercent();
        int row = innerY;
        row = barRow(canvas, innerX, row, innerW, innerY + innerH, "RAM",
                maxMem > 0 ? (double) usedMem / maxMem : 0, usedMem + "/" + maxMem + " MB");
        row = barRow(canvas, innerX, row, innerW, innerY + innerH, "CPU",
                cpu >= 0 ? cpu / 100.0 : 0, cpu >= 0 ? String.format("%.1f%%", cpu) : "N/A");
        row = barRow(canvas, innerX, row, innerW, innerY + innerH, "Heap",
                allocatedMem > 0 ? (double) usedMem / allocatedMem : 0,
                usedMem + "/" + allocatedMem + " MB");
        if (row < innerY + innerH) {
            int threads = java.lang.management.ManagementFactory.getThreadMXBean().getThreadCount();
            TuiPanels.text(canvas, innerX, row,
                    "Threads " + threads + " · Gateways " + tui.activeGateways().size(),
                    TuiPanels.MUTED, innerW);
        }
    }

    /** One "LABEL bar value" line; returns the next row. */
    private int barRow(Canvas canvas, int x, int y, int innerW, int limitY,
                       String label, double fraction, String value) {
        if (y >= limitY) {
            return y;
        }
        int labelW = 5;
        int valueW = 13; // fixed reserve so all bars align
        int barW = Math.max(4, innerW - labelW - valueW);
        TuiPanels.text(canvas, x, y, String.format("%-5s", label), TuiPanels.MUTED, labelW);
        ProgressBar.State bar = ProgressBar.State.of(fraction).withWidth(barW)
                .withColors(TuiPanels.ACCENT_COLOR, TuiPanels.ACCENT_COLOR)
                .withTrackColor(Color.indexed(238))
                .withShowPercent(false);
        canvas.draw(x + labelW, y, ProgressBar.view(bar));
        TuiPanels.text(canvas, x + labelW + barW + 1, y, value, TuiPanels.PLAIN,
                Math.max(0, innerW - labelW - barW - 1));
        return y + 1;
    }

    private double cpuLoadPercent() {
        try {
            java.lang.management.OperatingSystemMXBean osBean =
                    java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            return Casts.<Double>matchValue(osBean)
                    .when(com.sun.management.OperatingSystemMXBean.class,
                            sunBean -> sunBean.getProcessCpuLoad() * 100)
                    .orElse(-1.0);
        } catch (Throwable t) {
            if (!cpuErrorLogged) {
                DebugUtils.error("TUI", null, "Failed to retrieve CPU load metrics", t);
                cpuErrorLogged = true;
            }
            return -1;
        }
    }

    private void drawFooter(Canvas canvas, TuiState state, int w, int h) {
        int y = h - 1;
        List<String[]> hints = new ArrayList<>();
        switch (state.activePanel) {
            case hexacloud.core.tui.TuiConstants.PANEL_NODES -> {
                hints.add(new String[]{"↑↓", "node"});
                hints.add(new String[]{"Tab", "panel"});
                hints.add(new String[]{"Enter", "config"});
            }
            case hexacloud.core.tui.TuiConstants.PANEL_LOGS -> {
                hints.add(new String[]{"↑↓", "scroll"});
                hints.add(new String[]{"Tab", "panel"});
                hints.add(new String[]{"Enter", "full logs"});
            }
            default -> {
                hints.add(new String[]{"↑↓", "cluster"});
                hints.add(new String[]{"Tab", "panel"});
                hints.add(new String[]{"Enter", "detail"});
            }
        }
        if (!tui.readOnly()) {
            if (tui.clusterManagementEnabled()) hints.add(new String[]{"c", "cluster"});
            if (tui.nodeManagementEnabled()) hints.add(new String[]{"n", "node"});
            if (tui.gatewayManagementEnabled()) hints.add(new String[]{"g", "gateway"});
        }
        hints.add(new String[]{"l", "logs"});
        hints.add(new String[]{"q", "quit"});
        // Drop optional action hints (never q) until the footer fits.
        while (footerWidth(hints) > w - 2 && hints.size() > 4) {
            hints.remove(hints.size() - 3);
        }
        while (footerWidth(hints) > w - 2 && hints.size() > 3) {
            hints.remove(2);
        }
        int cx = 1;
        for (int i = 0; i < hints.size() && cx < w - 1; i++) {
            if (i > 0) {
                cx += TuiPanels.text(canvas, cx, y, " · ", TuiPanels.MUTED, w - cx - 1);
            }
            cx += TuiPanels.text(canvas, cx, y, hints.get(i)[0], TuiPanels.WHITE_BOLD, w - cx - 1);
            cx += TuiPanels.text(canvas, cx, y, " " + hints.get(i)[1], TuiPanels.MUTED, w - cx - 1);
        }
    }

    private static int footerWidth(List<String[]> hints) {
        int total = 0;
        for (int i = 0; i < hints.size(); i++) {
            total += (i > 0 ? 3 : 0) + hints.get(i)[0].length() + 1 + hints.get(i)[1].length();
        }
        return total;
    }

    private void syncClusterSelection(TuiState state) {
        if (state.clusterNames.isEmpty()) {
            state.selectedClusterIndex = 0;
            return;
        }
        int index = state.clusterNames.indexOf(state.selectedClusterName);
        if (index >= 0) {
            state.selectedClusterIndex = index;
        } else {
            state.selectedClusterIndex = Math.max(0,
                    Math.min(state.selectedClusterIndex, state.clusterNames.size() - 1));
            state.selectedClusterName = state.clusterNames.get(state.selectedClusterIndex);
        }
        if (!state.nodes.isEmpty()) {
            state.selectedNodeIndex = Math.max(0,
                    Math.min(state.selectedNodeIndex, state.nodes.size() - 1));
        }
    }

    private TuiState.GatewayConfig selectedGateway(TuiState state) {
        for (TuiState.GatewayConfig gw : state.gateways) {
            if (gw.clusterName != null && gw.clusterName.equals(state.selectedClusterName)) {
                return gw;
            }
        }
        return state.gateways.isEmpty() ? null : state.gateways.get(0);
    }

    /** Returns {online, total} for one cluster. */
    private int[] clusterCounts(String clusterName) {
        Cluster cluster = ClusterRegistry.getInstance().getCluster(clusterName);
        if (cluster == null) {
            return new int[]{0, 0};
        }
        int online = 0;
        List<ServerNode> nodes = cluster.getCluster();
        for (ServerNode node : nodes) {
            if ("ONLINE".equals(node.status().name())) {
                online++;
            }
        }
        return new int[]{online, nodes.size()};
    }

    /** Returns {total, online, offline, unstable} across all clusters. */
    private int[] aggregateCounts(TuiState state) {
        int total = 0;
        int online = 0;
        int unstable = 0;
        for (String name : state.clusterNames) {
            Cluster cluster = ClusterRegistry.getInstance().getCluster(name);
            if (cluster == null) {
                continue;
            }
            for (ServerNode node : cluster.getCluster()) {
                total++;
                if ("ONLINE".equals(node.status().name())) {
                    online++;
                } else if ("UNSTABLE".equals(node.status().name())) {
                    unstable++;
                }
            }
        }
        return new int[]{total, online, total - online - unstable, unstable};
    }

    private void trackLastSeen(TuiState state) {
        long now = System.currentTimeMillis();
        for (String name : state.clusterNames) {
            Cluster cluster = ClusterRegistry.getInstance().getCluster(name);
            if (cluster == null) {
                continue;
            }
            for (ServerNode node : cluster.getCluster()) {
                if ("ONLINE".equals(node.status().name())) {
                    state.nodeLastSeenOnline.put(node.getFullHost(), now);
                }
            }
        }
    }

    private String lastSeen(TuiState state, ServerNode node, long now) {
        if ("ONLINE".equals(node.status().name())) {
            return "now";
        }
        Long seen = state.nodeLastSeenOnline.get(node.getFullHost());
        if (seen == null) {
            return "-";
        }
        long diffMs = Math.max(0, now - seen);
        if (diffMs < 60_000) {
            return (diffMs / 1000) + "s ago";
        }
        if (diffMs < 3_600_000) {
            return (diffMs / 60_000) + "m ago";
        }
        return (diffMs / 3_600_000) + "h ago";
    }

    private static int windowOffset(int selected, int visible, int size) {
        if (visible <= 0 || size <= visible) {
            return 0;
        }
        int offset = selected >= visible ? selected - visible + 1 : 0;
        return Math.min(offset, size - visible);
    }

    private void scrollIndicators(Canvas canvas, int x, int y, int innerH,
                                  int offset, int visible, int size) {
        if (offset > 0) {
            canvas.text(x, y, "▲", TuiPanels.MUTED);
        }
        if (offset + visible < size && innerH > 0) {
            canvas.text(x, y + innerH - 1, "▼", TuiPanels.MUTED);
        }
    }
}
