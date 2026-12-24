package hexacloud.core.tui;

import java.util.List;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.RunningGatewayPort;
import hexacloud.core.utils.common.DebugUtils;
import static hexacloud.core.tui.TuiConstants.*;

/**
 * Handles keyboard input routing and command dispatching based on active UI views.
 */
public class TuiKeyHandler {

    private final TerminalUI tui;

    private java.util.function.Consumer<TuiPrompt> promptOpener = prompt -> { };

    public TuiKeyHandler(TerminalUI tui) {
        this.tui = tui;
    }

    /** Sets where prompt flows opened by shortcut keys are delivered. */
    public void setPromptOpener(java.util.function.Consumer<TuiPrompt> promptOpener) {
        this.promptOpener = promptOpener;
    }

    private void open(TuiPrompt prompt) {
        if (prompt != null) {
            promptOpener.accept(prompt);
        }
    }

    /**
     * Handles one key by tui4j canonical name ("up", "down", "enter",
     * "esc", "backspace", "space", or a single typed character).
     */
    public void handleKeyPress(String key) {
        TuiState state = tui.state();
        if (state.currentView == VIEW_DASHBOARD) {
            handleKeyPressDashboard(key);
        } else if (state.currentView == VIEW_CLUSTER_DETAIL) {
            handleKeyPressClusterDetail(key);
        } else if (state.currentView == VIEW_FULL_LOGS) {
            handleKeyPressFullLogs(key);
        } else if (state.currentView == VIEW_NODE_CONFIG) {
            handleKeyPressNodeConfig(key);
        }
    }

    /**
     * Dashboard keys: Tab/Shift-Tab (or Left/Right) cycles panel focus
     * (clusters, nodes, logs), Up/Down moves inside the focused panel,
     * Enter/Space opens the focused selection, and the action keys
     * (g/n/c/a/t/h/w/l/q) keep their previous meaning.
     */
    private void handleKeyPressDashboard(String key) {
        TuiState state = tui.state();

        if (key.equals("tab") || key.equals("right")) {
            state.activePanel = nextPanel(state.activePanel, 1);
        } else if (key.equals("shift+tab") || key.equals("left")) {
            state.activePanel = nextPanel(state.activePanel, -1);
        } else if (key.equals("up")) {
            moveDashboardSelection(-1);
        } else if (key.equals("down")) {
            moveDashboardSelection(1);
        } else if (key.equals("enter") || key.equals("space")) {
            openDashboardSelection();
        } else if ((key.equalsIgnoreCase("g")) && tui.gatewayManagementEnabled() && !tui.readOnly()) {
            open(tui.prompts().manageGatewayPrompt());
        } else if ((key.equalsIgnoreCase("n")) && tui.nodeManagementEnabled() && !tui.readOnly()) {
            open(tui.prompts().addNewNodePrompt());
        } else if ((key.equalsIgnoreCase("c")) && tui.clusterManagementEnabled() && !tui.readOnly()) {
            open(tui.prompts().createNewClusterPrompt());
        } else if ((key.equalsIgnoreCase("a")) && !tui.readOnly()) {
            open(tui.prompts().allocateClusterToGatewayPrompt());
        } else if ((key.equalsIgnoreCase("t")) && state.activePanel == PANEL_CLUSTERS && !tui.readOnly()) {
            toggleGatewayTransport("Telnet");
        } else if ((key.equalsIgnoreCase("h")) && state.activePanel == PANEL_CLUSTERS && !tui.readOnly()) {
            toggleGatewayTransport("HTTP");
        } else if ((key.equalsIgnoreCase("w")) && state.activePanel == PANEL_CLUSTERS && !tui.readOnly()) {
            toggleGatewayTransport("WS");
        } else if (key.equalsIgnoreCase("l")) {
            openFullLogs();
        } else if (key.equalsIgnoreCase("q")) {
            state.running = false;
        }
    }

    private static int nextPanel(int current, int direction) {
        int[] panels = {PANEL_CLUSTERS, PANEL_NODES, PANEL_LOGS};
        int index = 0;
        for (int i = 0; i < panels.length; i++) {
            if (panels[i] == current) {
                index = i;
                break;
            }
        }
        return panels[Math.floorMod(index + direction, panels.length)];
    }

    private void moveDashboardSelection(int delta) {
        TuiState state = tui.state();
        switch (state.activePanel) {
            case PANEL_NODES -> {
                if (!state.nodes.isEmpty()) {
                    state.selectedNodeIndex = Math.floorMod(
                            state.selectedNodeIndex + delta, state.nodes.size());
                }
            }
            case PANEL_LOGS -> {
                int size = DebugUtils.getDashboardLogs().size();
                if (size > 0) {
                    int current = state.dashboardLogIndex < 0
                            ? size - 1 : Math.min(state.dashboardLogIndex, size - 1);
                    state.dashboardLogIndex = Math.max(0, Math.min(size - 1, current + delta));
                }
            }
            default -> {
                if (!state.clusterNames.isEmpty()) {
                    int next = Math.floorMod(state.selectedClusterIndex + delta,
                            state.clusterNames.size());
                    selectCluster(next);
                }
            }
        }
    }

    private void selectCluster(int index) {
        TuiState state = tui.state();
        state.selectedClusterIndex = index;
        state.selectedClusterName = state.clusterNames.get(index);
        state.selectedNodeIndex = 0;
        for (int i = 0; i < state.gateways.size(); i++) {
            if (state.selectedClusterName.equals(state.gateways.get(i).clusterName)) {
                state.selectedGatewayIndex = i;
                break;
            }
        }
        tui.fetchNodeStatus();
        tui.fetchClusterConfig(state.selectedClusterName);
    }

    private void openDashboardSelection() {
        TuiState state = tui.state();
        switch (state.activePanel) {
            case PANEL_NODES -> {
                if (!state.nodes.isEmpty()) {
                    state.currentView = VIEW_NODE_CONFIG;
                }
            }
            case PANEL_LOGS -> openFullLogs();
            default -> {
                if (!state.clusterNames.isEmpty()) {
                    state.currentView = VIEW_CLUSTER_DETAIL;
                }
            }
        }
    }

    private void openFullLogs() {
        TuiState state = tui.state();
        state.currentView = VIEW_FULL_LOGS;
        state.selectedLogIndex = Math.max(0, DebugUtils.getAllLogs().size() - 1);
        state.logViewportStart = 0;
    }

    private void handleKeyPressClusterDetail(String key) {
        TuiState state = tui.state();
        if (key.equals("up")) {
            state.selectedNodeIndex--;
            if (state.selectedNodeIndex < 0) {
                state.selectedNodeIndex = Math.max(0, state.nodes.size() - 1);
            }
        } else if (key.equals("down")) {
            state.selectedNodeIndex++;
            if (state.selectedNodeIndex >= state.nodes.size()) {
                state.selectedNodeIndex = 0;
            }
        } else if (key.equals("enter")) { // Enter: Open Selected Node Config Screen
            if (!state.nodes.isEmpty() && tui.nodeConfigurationEnabled()) {
                state.currentView = VIEW_NODE_CONFIG;
            }
        } else if ((key.equalsIgnoreCase("g")) && tui.gatewayManagementEnabled() && !tui.readOnly()) {
            open(tui.prompts().manageGatewayPrompt());
        } else if ((key.equalsIgnoreCase("a")) && tui.nodeManagementEnabled() && !tui.readOnly()) {
            open(tui.prompts().addNewNodePrompt());
        } else if ((key.equalsIgnoreCase("d")) && tui.nodeManagementEnabled() && !tui.readOnly()) {
            if (!state.nodes.isEmpty()) {
                deregisterSelectedNode();
            }
        } else if ((key.equalsIgnoreCase("i")) && !tui.readOnly()) {
            open(tui.prompts().changeAllowedIpsPrompt());
        } else if ((key.equalsIgnoreCase("t")) && !tui.readOnly()) {
            open(tui.prompts().changeTimeoutPrompt());
        } else if ((key.equalsIgnoreCase("l")) && !tui.readOnly()) {
            open(tui.prompts().changeRateLimitPrompt());
        } else if ((key.equalsIgnoreCase("k")) && !tui.readOnly() && tui.tokenManagementEnabled()) {
            open(tui.prompts().changeSecretPrompt());
        } else if ((key.equalsIgnoreCase("s")) && !tui.readOnly() && tui.tokenManagementEnabled()) {
            Cluster c = ClusterRegistry.getInstance().getCluster(state.selectedClusterName);
            if (c != null) {
                c.setRequireToken(!c.isRequireToken());
                tui.fetchClusterConfig(state.selectedClusterName);
            }
        } else if (key.equals("backspace") || key.equals("esc")) {
            state.currentView = VIEW_DASHBOARD;
        }
    }

    private void handleKeyPressFullLogs(String key) {
        TuiState state = tui.state();
        List<DebugUtils.LogEntry> logs = DebugUtils.getAllLogs();
        if (key.equals("up")) {
            state.selectedLogIndex--;
            if (state.selectedLogIndex < 0) {
                state.selectedLogIndex = Math.max(0, logs.size() - 1);
            }
        } else if (key.equals("down")) {
            state.selectedLogIndex++;
            if (state.selectedLogIndex >= logs.size()) {
                state.selectedLogIndex = 0;
            }
        } else if (key.equals("backspace") || key.equals("esc")) {
            state.currentView = VIEW_DASHBOARD;
        }
    }

    private void handleKeyPressNodeConfig(String key) {
        TuiState state = tui.state();
        if (state.nodes.isEmpty() || state.selectedNodeIndex >= state.nodes.size()) {
            state.currentView = VIEW_CLUSTER_DETAIL;
            return;
        }

        if (key.equals("backspace") || key.equals("esc")) {
            state.currentView = VIEW_CLUSTER_DETAIL;
            return;
        }

        if (tui.readOnly() || !tui.nodeConfigurationEnabled()) {
            return;
        }

        Cluster cluster = ClusterRegistry.getInstance().getCluster(state.selectedClusterName);
        if (cluster == null) return;

        ServerNode node = state.nodes.get(state.selectedNodeIndex);

        if (key.equalsIgnoreCase("p")) {
            hexacloud.core.model.PingProtocol nextProto = nextProtocol(node.pingProtocol());
            ServerNode updated = node.withPingProtocol(nextProto);
            cluster.updateServerNode(updated);
            tui.fetchNodeStatus();
        } else if (key.equalsIgnoreCase("e")) {
            open(tui.prompts().changeNodePingPathPrompt(cluster, node));
        } else if (key.equalsIgnoreCase("h")) {
            open(tui.prompts().changeNodePingHeaderNamePrompt(cluster, node));
        } else if (key.equalsIgnoreCase("v")) {
            open(tui.prompts().changeNodePingHeaderValuePrompt(cluster, node));
        }
    }

    private hexacloud.core.model.PingProtocol nextProtocol(hexacloud.core.model.PingProtocol current) {
        hexacloud.core.model.PingProtocol[] values = hexacloud.core.model.PingProtocol.values();
        int nextOrdinal = (current.ordinal() + 1) % values.length;
        return values[nextOrdinal];
    }

    private void deregisterSelectedNode() {
        TuiState state = tui.state();
        Cluster c = ClusterRegistry.getInstance().getCluster(state.selectedClusterName);
        if (c != null && !state.nodes.isEmpty()) {
            ServerNode node = state.nodes.get(state.selectedNodeIndex);
            c.deregisterServer(node.getId());
            tui.fetchNodeStatus();
            state.selectedNodeIndex = 0;
        }
    }

    private void toggleGatewayTransport(String type) {
        TuiState state = tui.state();
        if (state.gateways.isEmpty() || state.selectedGatewayIndex >= state.gateways.size()) {
            return;
        }
        TuiState.GatewayConfig gw = state.gateways.get(state.selectedGatewayIndex);
        if (type.equals("Telnet")) gw.telnetEnabled = !gw.telnetEnabled;
        else if (type.equals("HTTP")) gw.httpEnabled = !gw.httpEnabled;
        else if (type.equals("WS")) gw.wsEnabled = !gw.wsEnabled;

        if (gw.running && !gw.clusterName.isEmpty()) {
            RunningGatewayPort activeGw = tui.activeGateways().get(gw.clusterName);
            if (activeGw != null) {
                activeGw.stop();
                
                RunningGatewayPort newGw = hexacloud.infra.gateway.GatewayFactory.createGateway(gw.clusterName)
                    .gatewayName(gw.gatewayName)
                    .port(gw.port)
                    .pingInterval(gw.pingInterval)
                    .enableTelnet(gw.telnetEnabled)
                    .enableHttp(gw.httpEnabled)
                    .enableWs(gw.wsEnabled)
                    .listen()
                    .startPingScheduler();
                tui.activeGateways().put(gw.clusterName, newGw);
            }
        }
        tui.fetchClusterNames();
    }
}
