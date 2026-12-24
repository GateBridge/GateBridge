package hexacloud.core.tui.view;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import dev.watashi.tui4j.style.Border;
import dev.watashi.tui4j.style.Color;
import dev.watashi.tui4j.style.Style;
import dev.watashi.tui4j.style.Width;
import dev.watashi.tui4j.view.Canvas;

import hexacloud.core.utils.common.DebugUtils;

/**
 * Shared panel painting for the GateBridge screens, on top of the tui4j
 * {@link Canvas}. Coordinates are 0-based cells.
 *
 * <p>Color discipline: neutral text, one accent (Kaelith purple) for the
 * focused panel border, titles and selection, gray for unfocused borders
 * and muted text, green/red only for status, yellow only for warnings.
 */
final class TuiPanels {

    static final Style PLAIN = Style.of();

    static final Style WHITE_BOLD = Style.of().bold().fg(Color.ansi(15));

    static final Style GREEN = Style.of().fg(Color.ansi(2));

    static final Style RED = Style.of().fg(Color.ansi(1));

    static final Style YELLOW = Style.of().fg(Color.ansi(3));

    static final Style CYAN = Style.of().fg(Color.ansi(6));

    static final Style MAGENTA = Style.of().fg(Color.ansi(5));

    static final Style GRAY = Style.of().fg(Color.ansi(8));

    static final Style MUTED = GRAY;

    static final Color ACCENT_COLOR = Color.hex("#a855f7");

    static final Style ACCENT = Style.of().fg(ACCENT_COLOR);

    static final Style ACCENT_BOLD = Style.of().bold().fg(ACCENT_COLOR);

    static final Style BORDER = Style.of().fg(Color.indexed(240));

    static final Style SELECTED = Style.of().bold().bg(Color.indexed(238));

    static final Style SELECTED_FOCUSED = Style.of().bold().bg(Color.indexed(54));

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private TuiPanels() {
    }

    /** Draws a titled panel from (x1,y1) to (x2,y2), inclusive. */
    static void panel(Canvas canvas, int x1, int y1, int x2, int y2, String title, boolean focused) {
        if (x2 - x1 < 2 || y2 - y1 < 2) {
            return;
        }
        Style boxStyle = focused ? ACCENT : BORDER;
        canvas.box(x1, y1, x2 - x1 + 1, y2 - y1 + 1, Border.NORMAL, boxStyle);
        if (title != null && !title.isEmpty()) {
            String label = "┤ " + title + " ├";
            int max = x2 - x1 - 3;
            if (Width.of(label) > max) {
                label = Width.truncate(label, Math.max(0, max));
            }
            canvas.text(x1 + 2, y1, label, boxStyle);
            String inner = " " + title + " ";
            if (Width.of(inner) <= max - 2) {
                canvas.text(x1 + 3, y1, inner, focused ? ACCENT_BOLD : WHITE_BOLD);
            }
        }
    }

    /** Draws the double-line centered header occupying rows 0..2. */
    static void header(Canvas canvas, int width, String viewTitle) {
        int w = Math.max(40, width);
        canvas.box(0, 0, w, 3, Border.DOUBLE, BORDER);
        int padding = Math.max(0, (w - 2 - Width.of(viewTitle)) / 2);
        canvas.text(1 + padding, 1, Width.truncate(viewTitle, Math.max(0, w - 2)), WHITE_BOLD);
    }

    /** Writes text clipped to {@code maxWidth} cells; returns cells written. */
    static int text(Canvas canvas, int x, int y, String text, Style style, int maxWidth) {
        if (text == null || maxWidth <= 0) {
            return 0;
        }
        String clipped = Width.truncate(text, maxWidth);
        canvas.text(x, y, clipped, style);
        return Width.of(clipped);
    }

    /**
     * Paints one log line: muted timestamp, level token colored by severity,
     * message in neutral text. Optionally highlights the whole row.
     */
    static void logLine(Canvas canvas, int x, int y, DebugUtils.LogEntry entry,
                        int maxWidth, boolean selected) {
        if (maxWidth <= 0) {
            return;
        }
        if (selected) {
            canvas.fill(x, y, maxWidth, 1, ' ', SELECTED);
        }
        Style base = selected ? SELECTED : PLAIN;
        int cx = x;
        String time = CLOCK.format(Instant.ofEpochMilli(entry.getTimestamp())
                .atZone(ZoneId.systemDefault()));
        cx += text(canvas, cx, y, time + " ", selected ? SELECTED : MUTED, maxWidth - (cx - x));
        String level = String.format("%-5s", entry.getLevel().name());
        Style levelStyle = switch (entry.getLevel()) {
            case ERROR -> RED;
            case WARN -> YELLOW;
            case DEBUG -> MUTED;
            case INFO -> PLAIN;
        };
        if (selected) {
            levelStyle = Style.ink(levelStyle.fg(), SELECTED.bg(), true, false, false, false, false, false);
        }
        cx += text(canvas, cx, y, level + " ", levelStyle, maxWidth - (cx - x));
        text(canvas, cx, y, entry.getMessage(), base, maxWidth - (cx - x));
    }

    static Style statusStyle(String status) {
        if ("ONLINE".equals(status)) {
            return GREEN;
        }
        if ("UNSTABLE".equals(status)) {
            return YELLOW;
        }
        return RED;
    }

    static Style logStyle(DebugUtils.LogLevel level) {
        return switch (level) {
            case ERROR -> RED;
            case WARN -> YELLOW;
            case DEBUG -> MUTED;
            case INFO -> PLAIN;
        };
    }
}
