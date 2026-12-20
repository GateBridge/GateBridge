package hexacloud.core.tui;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;

/**
 * Dashboard panel-focus navigation: Tab cycles clusters/nodes/logs,
 * arrows move inside the focused panel, Enter opens the selection.
 */
public class TuiKeyHandlerDashboardNavigationTest {

    private TerminalUI tui;
    private TuiKeyHandler keyHandler;
    private TuiState state;

    @BeforeEach
    void setUp() {
        tui = new TerminalUI("Test Control Plane");
        keyHandler = tui.keyHandler();
        state = tui.state();
        state.clusterNames = List.of("alpha", "beta", "gamma");
        state.selectedClusterName = "alpha";
        state.selectedClusterIndex = 0;
        state.nodes = new java.util.ArrayList<>(List.of(
                new ServerNode("http://localhost", 3001, NodeStatus.ONLINE, false),
                new ServerNode("http://localhost", 3002, NodeStatus.OFFLINE, false)));
    }

    @Test
    void tabCyclesPanelFocusBothWays() {
        assertEquals(TuiConstants.PANEL_CLUSTERS, state.activePanel);
        keyHandler.handleKeyPress("tab");
        assertEquals(TuiConstants.PANEL_NODES, state.activePanel);
        keyHandler.handleKeyPress("tab");
        assertEquals(TuiConstants.PANEL_LOGS, state.activePanel);
        keyHandler.handleKeyPress("tab");
        assertEquals(TuiConstants.PANEL_CLUSTERS, state.activePanel);
        keyHandler.handleKeyPress("shift+tab");
        assertEquals(TuiConstants.PANEL_LOGS, state.activePanel);
        keyHandler.handleKeyPress("left");
        assertEquals(TuiConstants.PANEL_NODES, state.activePanel);
        keyHandler.handleKeyPress("right");
        assertEquals(TuiConstants.PANEL_LOGS, state.activePanel);
    }

    @Test
    void arrowsMoveClusterSelectionWithWrap() {
        keyHandler.handleKeyPress("down");
        assertEquals(1, state.selectedClusterIndex);
        assertEquals("beta", state.selectedClusterName);
        keyHandler.handleKeyPress("down");
        keyHandler.handleKeyPress("down");
        assertEquals(0, state.selectedClusterIndex);
        assertEquals("alpha", state.selectedClusterName);
        keyHandler.handleKeyPress("up");
        assertEquals(2, state.selectedClusterIndex);
        assertEquals("gamma", state.selectedClusterName);
        // Changing cluster resets node selection.
        state.selectedNodeIndex = 1;
        keyHandler.handleKeyPress("down");
        assertEquals(0, state.selectedNodeIndex);
    }

    @Test
    void arrowsMoveNodeSelectionWhenNodesFocused() {
        keyHandler.handleKeyPress("tab");
        keyHandler.handleKeyPress("down");
        assertEquals(1, state.selectedNodeIndex);
        assertEquals(0, state.selectedClusterIndex);
        keyHandler.handleKeyPress("down");
        assertEquals(0, state.selectedNodeIndex);
        keyHandler.handleKeyPress("up");
        assertEquals(1, state.selectedNodeIndex);
    }

    @Test
    void enterOpensFocusedSelection() {
        keyHandler.handleKeyPress("enter");
        assertEquals(TuiConstants.VIEW_CLUSTER_DETAIL, state.currentView);
        state.currentView = TuiConstants.VIEW_DASHBOARD;
        keyHandler.handleKeyPress("tab");
        keyHandler.handleKeyPress("enter");
        assertEquals(TuiConstants.VIEW_NODE_CONFIG, state.currentView);
        state.currentView = TuiConstants.VIEW_DASHBOARD;
        keyHandler.handleKeyPress("tab");
        keyHandler.handleKeyPress("enter");
        assertEquals(TuiConstants.VIEW_FULL_LOGS, state.currentView);
    }

    @Test
    void shortcutKeysStillWork() {
        assertTrue(state.running);
        keyHandler.handleKeyPress("l");
        assertEquals(TuiConstants.VIEW_FULL_LOGS, state.currentView);
        keyHandler.handleKeyPress("esc");
        assertEquals(TuiConstants.VIEW_DASHBOARD, state.currentView);
        keyHandler.handleKeyPress("q");
        assertFalse(state.running);
    }
}
