package hexacloud.core.tui;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import dev.watashi.tui4j.Program;
import dev.watashi.tui4j.runtime.ManualScheduler;
import dev.watashi.tui4j.terminal.VirtualTerminal;
import dev.watashi.tui4j.view.View;
import hexacloud.core.tui.view.DashboardViewRenderer;

/**
 * Exercises the tui4j-based console through a {@link VirtualTerminal}:
 * dashboard rendering, full-logs navigation, modal prompt flow and quit.
 */
public class GateBridgeTuiAppTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    @Test
    void dashboardViewRendersPanels() {
        TerminalUI tui = new TerminalUI("GateBridge Control Plane");
        View view = new DashboardViewRenderer(tui).view(120, 40);
        String plain = view.plain();
        assertTrue(plain.contains("GateBridge Control Plane"), plain);
        assertTrue(plain.contains("Clusters"), plain);
        assertTrue(plain.contains("Logs"), plain);
        assertTrue(plain.contains("System"), plain);
        assertTrue(plain.contains("RAM"), plain);
        assertTrue(plain.contains("Tab"), plain);
        assertTrue(plain.contains("q quit"), plain);
    }

    @Test
    void dashboardRendersAtAllSizesWithoutOverflow() {
        TerminalUI tui = new TerminalUI("GateBridge Control Plane");
        DashboardViewRenderer dashboard = new DashboardViewRenderer(tui);
        for (int[] size : new int[][]{{80, 24}, {120, 40}, {200, 50}, {40, 15}}) {
            View view = dashboard.view(size[0], size[1]);
            assertEquals(size[0], view.width(), size[0] + "x" + size[1]);
            assertEquals(size[1], view.height(), size[0] + "x" + size[1]);
            String plain = view.plain();
            assertTrue(plain.contains("Clusters"), plain);
            assertTrue(plain.contains("Logs"), plain);
            assertTrue(plain.contains("q quit"), plain);
            for (String line : plain.split("\n", -1)) {
                assertTrue(line.length() <= size[0] + 8,
                        size[0] + "x" + size[1] + " line too long: " + line);
            }
        }
        // Focused panel title is accent-colored, unfocused is not.
        tui.state().activePanel = TuiConstants.PANEL_NODES;
        View view = dashboard.view(120, 40);
        boolean accentFound = false;
        for (int y = 0; y < view.height() && !accentFound; y++) {
            for (int x = 0; x < view.width(); x++) {
                if (dev.watashi.tui4j.style.Color.hex("#a855f7")
                        .equals(view.cellAt(x, y).style().fg())) {
                    accentFound = true;
                    break;
                }
            }
        }
        assertTrue(accentFound, view.plain());
    }

    @Test
    void programNavigatesLogsPromptAndQuits() throws Exception {
        TerminalUI tui = new TerminalUI("GateBridge Control Plane");
        VirtualTerminal terminal = new VirtualTerminal(120, 40);
        ManualScheduler scheduler = new ManualScheduler();
        Program<GateBridgeTuiApp.Model> program = Program
                .<GateBridgeTuiApp.Model>builder(new GateBridgeTuiApp(tui))
                .terminal(terminal)
                .scheduler(scheduler)
                .build();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                program.run();
            } catch (Throwable t) {
                error.set(t);
            }
        }, "gatebridge-tui-test");
        thread.start();
        try {
            assertTrue(terminal.awaitOutput("Clusters", TIMEOUT),
                    terminal.plainOutput());
            // External refresh injection (event bus / log listener path).
            program.send(new GateBridgeTuiApp.ExternalRefreshMsg());
            // L opens full logs, Esc returns.
            terminal.sendKey("l");
            assertTrue(terminal.awaitOutput("DETAILED SYSTEM LOGS", TIMEOUT),
                    terminal.plainOutput());
            terminal.sendKey("backspace");
            assertTrue(terminal.awaitOutput("System", TIMEOUT), terminal.plainOutput());
            // C opens the create-cluster modal; Esc cancels it.
            terminal.sendKey("c");
            assertTrue(terminal.awaitOutput("Enter unique name for new cluster", TIMEOUT),
                    terminal.plainOutput());
            terminal.sendKey("esc");
            Thread.sleep(150);
            scheduler.advance(Duration.ofMillis(200));
            assertTrue(terminal.awaitOutput("Operation cancelled.", TIMEOUT),
                    terminal.plainOutput());
            terminal.sendKey("enter");
            // Q quits.
            terminal.sendKey("q");
            thread.join(TIMEOUT.toMillis());
            assertFalse(thread.isAlive(), "program did not quit");
            assertNull(error.get(), () -> String.valueOf(error.get()));
            assertFalse(tui.state().running);
        } finally {
            if (thread.isAlive()) {
                terminal.sendKey("ctrl+c");
                thread.join(TIMEOUT.toMillis());
            }
        }
    }
}
