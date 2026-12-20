package hexacloud.core.tui.view;

import java.util.List;

import dev.watashi.tui4j.view.View;

import hexacloud.core.tui.TerminalUI;
import hexacloud.core.tui.TuiState;
import hexacloud.core.utils.common.DebugUtils;

/**
 * Renders the Full Logs screen as a tui4j {@link View}, preserving the
 * previous layout, selection cursor and scroll indicators.
 */
public class FullLogsViewRenderer {
    private final TerminalUI tui;

    public FullLogsViewRenderer(TerminalUI tui) {
        this.tui = tui;
    }

    public View view(int width, int height) {
        TuiState state = tui.state();
        int w = Math.max(80, width);
        int h = Math.max(24, height);

        return View.canvas(w, h, canvas -> {
            TuiPanels.header(canvas, w, "Detailed System Logs");
            TuiPanels.panel(canvas, 1, 4, w - 1, h - 3, "DETAILED SYSTEM LOGS", true);

            List<DebugUtils.LogEntry> logs = DebugUtils.getAllLogs();
            int viewportHeight = h - 9;
            tui.adjustLogsViewport(logs.size(), viewportHeight);

            if (logs.isEmpty()) {
                TuiPanels.text(canvas, 3, 5, "No logs recorded yet.", TuiPanels.PLAIN, w - 6);
            } else {
                for (int i = 0; i < viewportHeight; i++) {
                    int index = state.logViewportStart + i;
                    if (index >= logs.size()) break;
                    DebugUtils.LogEntry entry = logs.get(index);
                    TuiPanels.logLine(canvas, 3, 5 + i, entry, w - 6,
                            index == state.selectedLogIndex);
                }
                if (state.logViewportStart > 0) {
                    canvas.text(w - 3, 5, "▲", TuiPanels.MUTED);
                }
                if (state.logViewportStart + viewportHeight < logs.size()) {
                    canvas.text(w - 3, h - 4, "▼", TuiPanels.MUTED);
                }
            }

            int cx = 1 + write(canvas, 1, h - 2, "Controls:", TuiPanels.WHITE_BOLD, w - 2);
            write(canvas, cx, h - 2, " [Backspace] Back to Dashboard  [UP/DOWN] Scroll logs",
                    TuiPanels.PLAIN, w - 2 - (cx - 1));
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
