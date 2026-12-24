package hexacloud.core.tui;

import dev.watashi.tui4j.msg.KeyMsg;
import dev.watashi.tui4j.msg.PasteMsg;
import dev.watashi.tui4j.style.Style;
import dev.watashi.tui4j.view.View;
import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.RunningGatewayPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class TuiPromptsTest {

    private TerminalUI tui;

    @BeforeEach
    public void setUp() {
        ClusterRegistry.getInstance().clear();
        TerminalUITestSupport.clearActiveGateways();
        tui = new TerminalUI("Test TUI");
    }

    @AfterEach
    public void tearDown() {
        ClusterRegistry.getInstance().clear();
        TerminalUITestSupport.clearActiveGateways();
    }

    private static final View BACKGROUND = View.canvas(120, 40,
            canvas -> canvas.text(0, 0, "background", Style.of()));

    private static String text(TuiPrompt prompt) {
        return prompt.view(BACKGROUND).plain();
    }

    private static void answerAll(TuiPrompt prompt, String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                assertTrue(prompt.update(new PasteMsg(value)));
            }
            assertTrue(prompt.update(KeyMsg.of("enter")));
        }
    }

    @Test
    public void createClusterFlowHandlesCancelDuplicateAndConfigureChoices() {
        TuiPrompt cancel = tui.prompts().createNewClusterPrompt();
        answerAll(cancel, "");
        assertTrue(text(cancel).contains("Operation cancelled."), text(cancel));
        assertNull(cancel.nextFlow());

        ClusterRegistry.getInstance().createCluster("existing");
        TuiPrompt duplicate = tui.prompts().createNewClusterPrompt();
        answerAll(duplicate, "existing");
        assertTrue(text(duplicate).contains("already exists"), text(duplicate));

        TuiPrompt created = tui.prompts().createNewClusterPrompt();
        answerAll(created, "fresh");
        assertTrue(text(created).contains("SUCCESS: Created cluster 'fresh'"), text(created));
        TuiPrompt configure = created.nextFlow();
        assertNotNull(configure);
        assertTrue(text(configure).contains("configure and start a gateway"), text(configure));
        answerAll(configure, "n");
        assertTrue(text(configure).contains("Operation cancelled."), text(configure));

        TuiPrompt createdYes = tui.prompts().createNewClusterPrompt();
        answerAll(createdYes, "fresh2");
        TuiPrompt configureYes = createdYes.nextFlow();
        assertNotNull(configureYes);
        answerAll(configureYes, "y");
        TuiPrompt gatewaySetup = configureYes.nextFlow();
        assertNotNull(gatewaySetup);
        String setupText = text(gatewaySetup);
        assertTrue(setupText.contains("Status: OFFLINE"), setupText);
        assertTrue(setupText.contains("START the gateway"), setupText);

        RunningGatewayPort existingGw = mock(RunningGatewayPort.class);
        tui.activeGateways().put("preactive", existingGw);
        TuiPrompt activeCreated = tui.prompts().createNewClusterPrompt();
        answerAll(activeCreated, "preactive");
        assertTrue(text(activeCreated).contains("SUCCESS: Created cluster 'preactive'"), text(activeCreated));
        assertNull(activeCreated.nextFlow());
    }

    @Test
    public void manageGatewayPromptStopsRunningGatewayAndHandlesOfflineStart() {
        TuiPrompt noCluster = tui.prompts().manageGatewayPrompt();
        assertTrue(text(noCluster).contains("Please select or create a cluster first."), text(noCluster));

        tui.state().selectedClusterName = "c1";
        RunningGatewayPort gw = mock(RunningGatewayPort.class);
        tui.activeGateways().put("c1", gw);

        TuiPrompt declineStop = tui.prompts().manageGatewayPrompt();
        assertTrue(text(declineStop).contains("Status: ONLINE"), text(declineStop));
        answerAll(declineStop, "n");
        assertTrue(text(declineStop).contains("Operation cancelled."));
        verify(gw, never()).stop();

        TuiPrompt stop = tui.prompts().manageGatewayPrompt();
        answerAll(stop, "y");
        assertTrue(text(stop).contains("SUCCESS: Gateway stopped."), text(stop));
        verify(gw).stop();
        assertFalse(tui.activeGateways().containsKey("c1"));

        tui.state().selectedClusterName = "c2";
        TuiPrompt declineStart = tui.prompts().manageGatewayPrompt();
        assertTrue(text(declineStart).contains("Status: OFFLINE"), text(declineStart));
        answerAll(declineStart, "n");
        assertTrue(text(declineStart).contains("Operation cancelled."));

        TuiPrompt start = tui.prompts().manageGatewayPrompt();
        answerAll(start, "y");
        TuiPrompt startGateway = start.nextFlow();
        assertNotNull(startGateway);
        assertTrue(text(startGateway).contains("Enter base port"), text(startGateway));
        answerAll(startGateway, "not-a-port", "", "", "", "", "");
        assertTrue(text(startGateway).contains("ERROR: Failed to start gateway"), text(startGateway));
    }

    @Test
    public void addNodePromptHandlesMissingClusterInvalidPortAndRegistration() {
        TuiPrompt noCluster = tui.prompts().addNewNodePrompt();
        assertTrue(text(noCluster).contains("Please select or create a cluster first."), text(noCluster));

        ClusterRegistry.getInstance().createCluster("nodes");
        tui.state().selectedClusterName = "nodes";

        TuiPrompt empty = tui.prompts().addNewNodePrompt();
        answerAll(empty, "");
        assertTrue(text(empty).contains("Operation cancelled."));

        TuiPrompt invalid = tui.prompts().addNewNodePrompt();
        answerAll(invalid, "notaport");
        assertTrue(text(invalid).contains("Invalid port format."));

        TuiPrompt valid = tui.prompts().addNewNodePrompt();
        answerAll(valid, "32123");
        assertTrue(text(valid).contains("SUCCESS: Registered service node."));
        Cluster nodes = ClusterRegistry.getInstance().getCluster("nodes");
        assertTrue(nodes.getCluster().stream().anyMatch(n -> n.port() == 32123));

        tui.state().selectedClusterName = "missing-cluster";
        TuiPrompt missing = tui.prompts().addNewNodePrompt();
        answerAll(missing, "12345");
        assertTrue(text(missing).contains("SUCCESS: Registered service node."));
    }

    @Test
    public void clusterSettingsPromptsValidateAndUpdateCluster() {
        ClusterRegistry.getInstance().createCluster("cfg");
        tui.state().selectedClusterName = "cfg";
        Cluster cluster = ClusterRegistry.getInstance().getCluster("cfg");

        TuiPrompt ips = tui.prompts().changeAllowedIpsPrompt();
        answerAll(ips, "10.0.0.1, 10.0.0.2");
        assertTrue(text(ips).contains("Allowed IPs updated."));
        assertEquals("10.0.0.1, 10.0.0.2", cluster.getAllowedIps());

        TuiPrompt timeoutEmpty = tui.prompts().changeTimeoutPrompt();
        answerAll(timeoutEmpty, "");
        assertTrue(text(timeoutEmpty).contains("Operation cancelled."));

        TuiPrompt timeoutInvalid = tui.prompts().changeTimeoutPrompt();
        answerAll(timeoutInvalid, "abc");
        assertTrue(text(timeoutInvalid).contains("Invalid timeout format."));

        TuiPrompt timeoutValid = tui.prompts().changeTimeoutPrompt();
        answerAll(timeoutValid, "2500");
        assertTrue(text(timeoutValid).contains("Timeout updated."));
        assertEquals(2500, cluster.getTimeoutMs());

        TuiPrompt rateEmpty = tui.prompts().changeRateLimitPrompt();
        answerAll(rateEmpty, "");
        assertTrue(text(rateEmpty).contains("Operation cancelled."));

        TuiPrompt rateMalformed = tui.prompts().changeRateLimitPrompt();
        answerAll(rateMalformed, "10");
        assertTrue(text(rateMalformed).contains("Invalid format"), text(rateMalformed));

        TuiPrompt rateNaN = tui.prompts().changeRateLimitPrompt();
        answerAll(rateNaN, "a b");
        assertTrue(text(rateNaN).contains("ERROR: Update failed."));

        TuiPrompt rateValid = tui.prompts().changeRateLimitPrompt();
        answerAll(rateValid, "12 30");
        assertTrue(text(rateValid).contains("Rate limit updated."));
        assertEquals(12, cluster.getRateLimitRequests());
        assertEquals(30, cluster.getRateLimitDurationSeconds());

        TuiPrompt secret = tui.prompts().changeSecretPrompt();
        answerAll(secret, "s3cr3t");
        assertTrue(text(secret).contains("Cluster secret API token updated."));
        assertEquals("s3cr3t", cluster.getSecret());

        tui.state().selectedClusterName = "missing";
        TuiPrompt missingIps = tui.prompts().changeAllowedIpsPrompt();
        answerAll(missingIps, "1.2.3.4");
        assertTrue(text(missingIps).contains("Allowed IPs updated."));
        TuiPrompt missingTimeout = tui.prompts().changeTimeoutPrompt();
        answerAll(missingTimeout, "999");
        assertTrue(text(missingTimeout).contains("Timeout updated."));
        TuiPrompt missingRate = tui.prompts().changeRateLimitPrompt();
        answerAll(missingRate, "5 15");
        assertTrue(text(missingRate).contains("Rate limit updated."));
        TuiPrompt missingSecret = tui.prompts().changeSecretPrompt();
        answerAll(missingSecret, "ignored");
        assertTrue(text(missingSecret).contains("Cluster secret API token updated."));
    }

    @Test
    public void nodePingConfigurationPromptsUpdateServerNode() {
        Cluster cluster = mock(Cluster.class);
        ServerNode node = new ServerNode("node-1", "http://127.0.0.1", 8080, NodeStatus.ONLINE,
                false, true, "/ping", "X-Key", "old-value");

        TuiPrompt pathPrompt = tui.prompts().changeNodePingPathPrompt(cluster, node);
        answerAll(pathPrompt, "/health");
        ArgumentCaptor<ServerNode> captor = ArgumentCaptor.forClass(ServerNode.class);
        verify(cluster).updateServerNode(captor.capture());
        ServerNode pathUpdated = captor.getValue();
        assertEquals("http://127.0.0.1", pathUpdated.host());
        assertEquals(8080, pathUpdated.port());
        assertEquals(NodeStatus.ONLINE, pathUpdated.status());
        assertFalse(pathUpdated.isExternal());
        assertTrue(pathUpdated.pingEnabled());
        assertEquals("/health", pathUpdated.pingPath());
        assertEquals("X-Key", pathUpdated.pingHeaderName());
        assertEquals("old-value", pathUpdated.pingHeaderValue());
        assertTrue(text(pathPrompt).contains("Ping endpoint path updated."));

        reset(cluster);
        TuiPrompt headerNamePrompt = tui.prompts().changeNodePingHeaderNamePrompt(cluster, node);
        answerAll(headerNamePrompt, "X-Auth");
        verify(cluster).updateServerNode(captor.capture());
        ServerNode headerUpdated = captor.getValue();
        assertEquals("X-Auth", headerUpdated.pingHeaderName());
        assertEquals("old-value", headerUpdated.pingHeaderValue());
        assertEquals("/ping", headerUpdated.pingPath());

        reset(cluster);
        TuiPrompt clearHeaderName = tui.prompts().changeNodePingHeaderNamePrompt(cluster, node);
        answerAll(clearHeaderName, "");
        verify(cluster).updateServerNode(captor.capture());
        assertNull(captor.getValue().pingHeaderName());
        assertNull(captor.getValue().pingHeaderValue());

        reset(cluster);
        TuiPrompt headerValuePrompt = tui.prompts().changeNodePingHeaderValuePrompt(cluster, node);
        answerAll(headerValuePrompt, "new-token");
        verify(cluster).updateServerNode(captor.capture());
        assertEquals("new-token", captor.getValue().pingHeaderValue());
        assertEquals("X-Key", captor.getValue().pingHeaderName());

        reset(cluster);
        TuiPrompt clearHeaderValue = tui.prompts().changeNodePingHeaderValuePrompt(cluster, node);
        answerAll(clearHeaderValue, "");
        verify(cluster).updateServerNode(captor.capture());
        assertNull(captor.getValue().pingHeaderValue());
        assertTrue(text(clearHeaderValue).contains("Ping header value updated."));
    }

    @Test
    public void allocateClusterPromptHandlesDeallocateInvalidOptionAndAssignment() {
        TuiPrompt noGateways = tui.prompts().allocateClusterToGatewayPrompt();
        assertTrue(text(noGateways).contains("Please configure a gateway first."), text(noGateways));

        ClusterRegistry.getInstance().createCluster("alpha");
        ClusterRegistry.getInstance().createCluster("beta");
        TuiState.GatewayConfig cfg = installGateway(false, "", 3210);

        TuiPrompt prompt = tui.prompts().allocateClusterToGatewayPrompt();
        String intro = text(prompt);
        assertTrue(intro.contains("Available Clusters"), intro);
        assertTrue(intro.contains("alpha"), intro);
        assertTrue(intro.contains("beta"), intro);
        TuiPrompt invalidOption = tui.prompts().allocateClusterToGatewayPrompt();
        answerAll(invalidOption, "9");
        assertTrue(text(invalidOption).contains("Invalid option."), text(invalidOption));

        TuiPrompt badNumber = tui.prompts().allocateClusterToGatewayPrompt();
        answerAll(badNumber, "x");
        assertTrue(text(badNumber).contains("ERROR: Failed to allocate cluster"), text(badNumber));

        TuiPrompt assign = tui.prompts().allocateClusterToGatewayPrompt();
        answerAll(assign, "1");
        assertTrue(text(assign).contains("Gateway now routes to cluster 'alpha'."), text(assign));
        assertEquals("alpha", cfg.clusterName);

        TuiState.GatewayConfig toDeallocate = installGateway(false, "", 3210);
        TuiPrompt deallocate = tui.prompts().allocateClusterToGatewayPrompt();
        answerAll(deallocate, "0");
        assertTrue(text(deallocate).contains("Cluster deallocated"), text(deallocate));
        assertEquals("", toDeallocate.clusterName);

        TuiState.GatewayConfig runningCfg = installGateway(true, "alpha", 3211);
        RunningGatewayPort active = mock(RunningGatewayPort.class);
        tui.activeGateways().put("alpha", active);

        TuiPrompt deallocateRunning = tui.prompts().allocateClusterToGatewayPrompt();
        answerAll(deallocateRunning, "0");
        verify(active).stop();
        assertFalse(tui.activeGateways().containsKey("alpha"));
        assertEquals("", runningCfg.clusterName);
    }

    @Test
    public void promptFlowHandlesCancelImmediateOutcomeErrorsAndRendering() {
        TuiPrompt flow = new TuiPrompt("Flow", List.of(new TuiPrompt.Step("x", "Value:")), answers ->
                TuiPrompt.Outcome.next(new TuiPrompt("FollowUp", List.of(),
                        a -> TuiPrompt.Outcome.message("follow-up-done"))));
        answerAll(flow, "go");
        assertTrue(flow.isFinished());
        TuiPrompt followUp = flow.nextFlow();
        assertNotNull(followUp);
        answerAll(followUp, "");
        assertTrue(followUp.isFinished());
        assertTrue(text(followUp).contains("follow-up-done"), text(followUp));

        TuiPrompt instantNotice = new TuiPrompt("Notice", List.of(),
                a -> TuiPrompt.Outcome.message("instant-message"));
        assertFalse(instantNotice.isFinished());
        assertTrue(text(instantNotice).contains("instant-message"), text(instantNotice));
        assertTrue(instantNotice.update(KeyMsg.of("enter")));
        assertTrue(instantNotice.isFinished());

        TuiPrompt masked = new TuiPrompt("Secret", List.of("intro line"),
                List.of(new TuiPrompt.Step("secret", "Enter secret:", "", true)), answers -> null);
        assertTrue(text(masked).contains("intro line"));
        assertTrue(text(masked).contains("Enter secret:"));
        masked.update(KeyMsg.of("esc"));
        assertTrue(text(masked).contains("Operation cancelled."));
        assertFalse(masked.isFinished());
        assertTrue(masked.update(KeyMsg.of("enter")));
        assertTrue(masked.isFinished());
        assertFalse(masked.update(KeyMsg.of("enter")));

        TuiPrompt slashCancel = new TuiPrompt("Cancel", List.of(new TuiPrompt.Step("x", "Value:")),
                answers -> TuiPrompt.Outcome.message("unreachable"));
        slashCancel.update(new PasteMsg("/cancel"));
        slashCancel.update(KeyMsg.of("enter"));
        assertTrue(text(slashCancel).contains("Operation cancelled."));

        TuiPrompt boom = new TuiPrompt("Boom", List.of(new TuiPrompt.Step("x", "Value:")), answers -> {
            throw new RuntimeException("kaput");
        });
        answerAll(boom, "abc");
        assertTrue(text(boom).contains("ERROR: kaput"), text(boom));

        TuiPrompt nullOutcome = new TuiPrompt("Null", List.of(new TuiPrompt.Step("x", "Value:")), answers -> null);
        answerAll(nullOutcome, "");
        assertTrue(text(nullOutcome).contains("Done."), text(nullOutcome));

        List<String> answersSeen = new ArrayList<>();
        TuiPrompt chained = new TuiPrompt("Chain", List.of(new TuiPrompt.Step("a", "A:"),
                new TuiPrompt.Step("b", "B:", "init")), result -> {
            answersSeen.add(result.get("a"));
            answersSeen.add(result.get("b"));
            return TuiPrompt.Outcome.message("chain-done");
        });
        assertFalse(chained.isFinished());
        answerAll(chained, "one", "");
        assertEquals(Arrays.asList("one", "init"), answersSeen);
        assertTrue(text(chained).contains("chain-done"));

        TuiPrompt smallBg = new TuiPrompt("Tiny", List.of("intro"), List.of(new TuiPrompt.Step("s", "S:")),
                a -> TuiPrompt.Outcome.message("ok"));
        View view = smallBg.view(View.text("x"));
        assertTrue(view.width() > 0);
        assertTrue(text(smallBg).contains("Tiny"), text(smallBg));
        assertTrue(text(smallBg).contains("S:"), text(smallBg));
    }

    private TuiState.GatewayConfig installGateway(boolean running, String clusterName, int port) {
        tui.state().clusterNames = new ArrayList<>(Arrays.asList("alpha", "beta"));
        tui.state().gateways.clear();
        TuiState.GatewayConfig cfg = new TuiState.GatewayConfig();
        cfg.port = port;
        cfg.running = running;
        cfg.clusterName = clusterName;
        tui.state().gateways.add(cfg);
        tui.state().selectedGatewayIndex = 0;
        return cfg;
    }

    private static final class TerminalUITestSupport {
        private static void clearActiveGateways() {
            new TerminalUI("cleanup").activeGateways().clear();
        }
    }
}
