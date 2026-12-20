package hexacloud.core.tui;

import java.util.ArrayList;
import java.util.List;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.RunningGatewayPort;

/**
 * Builds the interactive prompt flows for the Terminal UI. Each method
 * returns a {@link TuiPrompt} modal flow instead of blocking on line input;
 * questions, defaults, validation and side effects match the previous
 * line-reader prompts.
 */
public class TuiPrompts {

    private final TerminalUI tui;

    public TuiPrompts(TerminalUI tui) {
        this.tui = tui;
    }

    private static boolean isYes(String answer) {
        return answer != null && answer.equalsIgnoreCase("y");
    }

    private static boolean isNo(String answer) {
        return answer != null && answer.equalsIgnoreCase("n");
    }

    public TuiPrompt createNewClusterPrompt() {
        return new TuiPrompt("Create Cluster",
                List.of(new TuiPrompt.Step("name", ">> Enter unique name for new cluster:")),
                answers -> {
                    String name = answers.get("name");
                    if (name.isEmpty()) {
                        return TuiPrompt.Outcome.message("Operation cancelled.");
                    }
                    if (ClusterRegistry.getInstance().getCluster(name) != null) {
                        return TuiPrompt.Outcome.message("ERROR: Cluster '" + name + "' already exists.");
                    }
                    ClusterRegistry.getInstance().createCluster(name);
                    tui.fetchClusterNames();
                    tui.state().selectedClusterIndex = 0;
                    if (tui.gatewayManagementEnabled() && !tui.isGatewayActive(name)) {
                        return new TuiPrompt.Outcome(
                                "SUCCESS: Created cluster '" + name + "'",
                                configureGatewayQuestion(name));
                    }
                    return TuiPrompt.Outcome.message("SUCCESS: Created cluster '" + name + "'");
                });
    }

    private TuiPrompt configureGatewayQuestion(String clusterName) {
        return new TuiPrompt("Gateway Setup",
                List.of(new TuiPrompt.Step("configure",
                        "Do you want to configure and start a gateway for this cluster now? (y/n):")),
                answers -> {
                    if (isYes(answers.get("configure"))) {
                        tui.state().selectedClusterName = clusterName;
                        return TuiPrompt.Outcome.next(manageGatewayPrompt());
                    }
                    return TuiPrompt.Outcome.message("Operation cancelled.");
                });
    }

    public TuiPrompt manageGatewayPrompt() {
        TuiState state = tui.state();
        if (state.selectedClusterName.isEmpty()) {
            return notice("Gateway Setup", "Please select or create a cluster first.");
        }
        String clusterName = state.selectedClusterName;
        RunningGatewayPort currentGw = tui.activeGateways().get(clusterName);
        String title = "Gateway Setup for Cluster: " + clusterName;
        if (currentGw != null) {
            return new TuiPrompt(title, List.of("Status: ONLINE"),
                    List.of(new TuiPrompt.Step("stop", "Do you want to STOP the gateway? (y/n):")),
                    answers -> {
                        if (!isYes(answers.get("stop"))) {
                            return TuiPrompt.Outcome.message("Operation cancelled.");
                        }
                        currentGw.stop();
                        tui.activeGateways().remove(clusterName);
                        tui.fetchClusterNames();
                        tui.fetchNodeStatus();
                        return TuiPrompt.Outcome.message("SUCCESS: Gateway stopped.");
                    });
        }
        return new TuiPrompt(title, List.of("Status: OFFLINE"),
                List.of(new TuiPrompt.Step("start", "Do you want to START the gateway? (y/n):")),
                answers -> {
                    if (!isYes(answers.get("start"))) {
                        return TuiPrompt.Outcome.message("Operation cancelled.");
                    }
                    return TuiPrompt.Outcome.next(startGatewayPrompt(clusterName));
                });
    }

    private TuiPrompt startGatewayPrompt(String clusterName) {
        return new TuiPrompt("Start Gateway",
                List.of(
                        new TuiPrompt.Step("port", "Enter base port (default 3000):"),
                        new TuiPrompt.Step("name", "Enter gateway name (default gw-<port>):"),
                        new TuiPrompt.Step("interval", "Enter ping check interval in seconds (default 5):"),
                        new TuiPrompt.Step("telnet", "Enable Telnet? (y/n, default y):"),
                        new TuiPrompt.Step("http", "Enable HTTP? (y/n, default y):"),
                        new TuiPrompt.Step("ws", "Enable WS? (y/n, default y):")),
                answers -> {
                    try {
                        int port = answers.get("port").isEmpty() ? 3000 : Integer.parseInt(answers.get("port"));
                        String gwName = answers.get("name").isEmpty() ? "gw-" + port : answers.get("name");
                        int pingInt = answers.get("interval").isEmpty() ? 5
                                : Integer.parseInt(answers.get("interval"));
                        RunningGatewayPort newGw = hexacloud.infra.gateway.GatewayFactory.createGateway(clusterName)
                                .gatewayName(gwName)
                                .port(port)
                                .pingInterval(pingInt)
                                .enableTelnet(!isNo(answers.get("telnet")))
                                .enableHttp(!isNo(answers.get("http")))
                                .enableWs(!isNo(answers.get("ws")))
                                .listen()
                                .startPingScheduler();
                        tui.activeGateways().put(clusterName, newGw);
                        tui.fetchClusterNames();
                        tui.fetchNodeStatus();
                        return TuiPrompt.Outcome.message("SUCCESS: Gateway started successfully.");
                    } catch (Exception e) {
                        return TuiPrompt.Outcome.message("ERROR: Failed to start gateway: " + e.getMessage());
                    }
                });
    }

    public TuiPrompt addNewNodePrompt() {
        TuiState state = tui.state();
        if (state.selectedClusterName.isEmpty()) {
            return notice("Add Node", "Please select or create a cluster first.");
        }
        String clusterName = state.selectedClusterName;
        return new TuiPrompt("Add Node",
                List.of(new TuiPrompt.Step("port",
                        ">> Enter port to register new service node in " + clusterName + ":")),
                answers -> {
                    String input = answers.get("port");
                    if (input.isEmpty()) {
                        return TuiPrompt.Outcome.message("Operation cancelled.");
                    }
                    try {
                        int port = Integer.parseInt(input);
                        Cluster c = ClusterRegistry.getInstance().getCluster(clusterName);
                        if (c != null) {
                            c.registerServer(port);
                        }
                        tui.fetchNodeStatus();
                        return TuiPrompt.Outcome.message("SUCCESS: Registered service node.");
                    } catch (NumberFormatException e) {
                        return TuiPrompt.Outcome.message("Invalid port format.");
                    }
                });
    }

    public TuiPrompt changeAllowedIpsPrompt() {
        String clusterName = tui.state().selectedClusterName;
        return new TuiPrompt("Allowed IPs",
                List.of(new TuiPrompt.Step("ips", ">> Enter Allowed IPs (comma-separated):")),
                answers -> {
                    Cluster c = ClusterRegistry.getInstance().getCluster(clusterName);
                    if (c != null) {
                        c.setAllowedIps(answers.get("ips"));
                    }
                    tui.fetchClusterConfig(clusterName);
                    return TuiPrompt.Outcome.message("SUCCESS: Allowed IPs updated.");
                });
    }

    public TuiPrompt changeTimeoutPrompt() {
        String clusterName = tui.state().selectedClusterName;
        return new TuiPrompt("Timeout",
                List.of(new TuiPrompt.Step("timeout", ">> Enter Timeout in ms:")),
                answers -> {
                    String input = answers.get("timeout");
                    if (input.isEmpty()) {
                        return TuiPrompt.Outcome.message("Operation cancelled.");
                    }
                    try {
                        int timeout = Integer.parseInt(input);
                        Cluster c = ClusterRegistry.getInstance().getCluster(clusterName);
                        if (c != null) {
                            c.setTimeoutMs(timeout);
                        }
                        tui.fetchClusterConfig(clusterName);
                        return TuiPrompt.Outcome.message("SUCCESS: Timeout updated.");
                    } catch (NumberFormatException e) {
                        return TuiPrompt.Outcome.message("Invalid timeout format.");
                    }
                });
    }

    public TuiPrompt changeRateLimitPrompt() {
        String clusterName = tui.state().selectedClusterName;
        return new TuiPrompt("Rate Limit",
                List.of(new TuiPrompt.Step("limit",
                        ">> Enter Rate Limit (format: <requests> <durationSeconds>):")),
                answers -> {
                    String line = answers.get("limit");
                    if (line.isEmpty()) {
                        return TuiPrompt.Outcome.message("Operation cancelled.");
                    }
                    try {
                        String[] parts = line.split("\\s+");
                        if (parts.length < 2) {
                            return TuiPrompt.Outcome.message(
                                    "Invalid format. Expected: <requests> <durationSeconds>");
                        }
                        int requests = Integer.parseInt(parts[0]);
                        int duration = Integer.parseInt(parts[1]);
                        Cluster c = ClusterRegistry.getInstance().getCluster(clusterName);
                        if (c != null) {
                            c.setRateLimit(requests, duration);
                        }
                        tui.fetchClusterConfig(clusterName);
                        return TuiPrompt.Outcome.message("SUCCESS: Rate limit updated.");
                    } catch (Exception e) {
                        return TuiPrompt.Outcome.message("ERROR: Update failed.");
                    }
                });
    }

    public TuiPrompt changeNodePingPathPrompt(Cluster cluster, ServerNode node) {
        return new TuiPrompt("Ping Path",
                List.of(new TuiPrompt.Step("path", ">> Enter new ping endpoint route:")),
                answers -> {
                    ServerNode updated = new ServerNode(
                            node.host(), node.port(), node.status(), node.isExternal(),
                            node.pingEnabled(), answers.get("path"),
                            node.pingHeaderName(), node.pingHeaderValue());
                    cluster.updateServerNode(updated);
                    tui.fetchNodeStatus();
                    return TuiPrompt.Outcome.message("SUCCESS: Ping endpoint path updated.");
                });
    }

    public TuiPrompt changeNodePingHeaderNamePrompt(Cluster cluster, ServerNode node) {
        return new TuiPrompt("Ping Header Name",
                List.of(new TuiPrompt.Step("name",
                        ">> Enter new ping auth header name (empty for None):")),
                answers -> {
                    String name = answers.get("name");
                    String val = name.isEmpty() ? null : node.pingHeaderValue();
                    ServerNode updated = new ServerNode(
                            node.host(), node.port(), node.status(), node.isExternal(),
                            node.pingEnabled(), node.pingPath(),
                            name.isEmpty() ? null : name, val);
                    cluster.updateServerNode(updated);
                    tui.fetchNodeStatus();
                    return TuiPrompt.Outcome.message("SUCCESS: Ping header name updated.");
                });
    }

    public TuiPrompt changeNodePingHeaderValuePrompt(Cluster cluster, ServerNode node) {
        return new TuiPrompt("Ping Header Value",
                List.of(new TuiPrompt.Step("value",
                        ">> Enter new ping header token value (empty for None):", "", true)),
                answers -> {
                    String val = answers.get("value");
                    ServerNode updated = new ServerNode(
                            node.host(), node.port(), node.status(), node.isExternal(),
                            node.pingEnabled(), node.pingPath(), node.pingHeaderName(),
                            val.isEmpty() ? null : val);
                    cluster.updateServerNode(updated);
                    tui.fetchNodeStatus();
                    return TuiPrompt.Outcome.message("SUCCESS: Ping header value updated.");
                });
    }

    public TuiPrompt changeSecretPrompt() {
        String clusterName = tui.state().selectedClusterName;
        return new TuiPrompt("Cluster Secret",
                List.of(new TuiPrompt.Step("secret",
                        ">> Enter new cluster secret API token:", "", true)),
                answers -> {
                    Cluster c = ClusterRegistry.getInstance().getCluster(clusterName);
                    if (c != null) {
                        c.setSecret(answers.get("secret"));
                    }
                    tui.fetchClusterConfig(clusterName);
                    return TuiPrompt.Outcome.message("SUCCESS: Cluster secret API token updated.");
                });
    }

    public TuiPrompt allocateClusterToGatewayPrompt() {
        TuiState state = tui.state();
        if (state.gateways.isEmpty() || state.selectedGatewayIndex >= state.gateways.size()) {
            return notice("Allocate Cluster", "Please configure a gateway first.");
        }
        TuiState.GatewayConfig gw = state.gateways.get(state.selectedGatewayIndex);
        List<String> intro = new ArrayList<>();
        intro.add("Current Target Cluster: " + (gw.clusterName.isEmpty() ? "None" : gw.clusterName));
        intro.add("Available Clusters:");
        for (int i = 0; i < state.clusterNames.size(); i++) {
            intro.add("  [" + (i + 1) + "] " + state.clusterNames.get(i));
        }
        intro.add("  [0] None / Deallocate");
        List<String> clusterNames = new ArrayList<>(state.clusterNames);
        return new TuiPrompt("Allocate Cluster to Gateway (Port " + gw.port + ")", intro,
                List.of(new TuiPrompt.Step("option",
                        "Select cluster number (1-" + clusterNames.size() + ") or 0 to deallocate:")),
                answers -> {
                    try {
                        int option = Integer.parseInt(answers.get("option"));
                        if (option == 0) {
                            if (gw.running) {
                                RunningGatewayPort activeGw = tui.activeGateways().remove(gw.clusterName);
                                if (activeGw != null) {
                                    activeGw.stop();
                                }
                            }
                            gw.clusterName = "";
                            tui.fetchClusterNames();
                            return TuiPrompt.Outcome.message("SUCCESS: Cluster deallocated from gateway.");
                        }
                        if (option < 1 || option > clusterNames.size()) {
                            return TuiPrompt.Outcome.message("Invalid option.");
                        }
                        String targetCluster = clusterNames.get(option - 1);
                        if (gw.running) {
                            RunningGatewayPort oldGw = tui.activeGateways().remove(gw.clusterName);
                            if (oldGw != null) {
                                oldGw.stop();
                            }
                            RunningGatewayPort newGw = hexacloud.infra.gateway.GatewayFactory
                                    .createGateway(targetCluster)
                                    .port(gw.port)
                                    .pingInterval(gw.pingInterval)
                                    .enableTelnet(gw.telnetEnabled)
                                    .enableHttp(gw.httpEnabled)
                                    .enableWs(gw.wsEnabled)
                                    .listen()
                                    .startPingScheduler();
                            tui.activeGateways().put(targetCluster, newGw);
                        }
                        gw.clusterName = targetCluster;
                        tui.fetchClusterNames();
                        return TuiPrompt.Outcome.message(
                                "SUCCESS: Gateway now routes to cluster '" + targetCluster + "'.");
                    } catch (Exception e) {
                        return TuiPrompt.Outcome.message("ERROR: Failed to allocate cluster: " + e.getMessage());
                    }
                });
    }

    private TuiPrompt notice(String title, String message) {
        return new TuiPrompt(title, List.of(), answers -> TuiPrompt.Outcome.message(message));
    }
}
