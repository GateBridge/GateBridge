package hexacloud.core.tui;

import java.time.Duration;

import dev.watashi.tui4j.App;
import dev.watashi.tui4j.Step;
import dev.watashi.tui4j.cmd.Cmd;
import dev.watashi.tui4j.msg.KeyMsg;
import dev.watashi.tui4j.msg.Msg;
import dev.watashi.tui4j.msg.TickMsg;
import dev.watashi.tui4j.msg.WindowSizeMsg;
import dev.watashi.tui4j.view.View;

import hexacloud.core.tui.view.ClusterDetailViewRenderer;
import hexacloud.core.tui.view.DashboardViewRenderer;
import hexacloud.core.tui.view.FullLogsViewRenderer;
import hexacloud.core.tui.view.NodeConfigViewRenderer;

import static hexacloud.core.tui.TuiConstants.VIEW_CLUSTER_DETAIL;
import static hexacloud.core.tui.TuiConstants.VIEW_FULL_LOGS;
import static hexacloud.core.tui.TuiConstants.VIEW_NODE_CONFIG;

/**
 * tui4j {@link App} for the GateBridge DevOps console. The mutable
 * {@link TuiState} remains the domain state (shared with the event-bus
 * interceptor); the model carries terminal size and the active prompt flow.
 *
 * <p>Refresh is driven by a periodic tick plus {@link ExternalRefreshMsg}
 * injected through {@code Program.send} from event-bus and log listeners,
 * replacing the previous semaphore redraw loop and input-reader thread.
 */
public final class GateBridgeTuiApp implements App<GateBridgeTuiApp.Model> {

    /** Injected when cluster events or logs arrive outside the UI thread. */
    public record ExternalRefreshMsg() implements Msg {
    }

    public record Model(int width, int height, TuiPrompt prompt) {
        Model withSize(int w, int h) {
            return new Model(w, h, prompt);
        }

        Model withPrompt(TuiPrompt newPrompt) {
            return new Model(width, height, newPrompt);
        }
    }

    private static final String REFRESH_TAG = "gatebridge-refresh";

    private static final Duration REFRESH_INTERVAL = Duration.ofMillis(500);

    private final TerminalUI tui;

    private final DashboardViewRenderer dashboard;

    private final ClusterDetailViewRenderer clusterDetail;

    private final FullLogsViewRenderer fullLogs;

    private final NodeConfigViewRenderer nodeConfig;

    public GateBridgeTuiApp(TerminalUI tui) {
        this.tui = tui;
        this.dashboard = new DashboardViewRenderer(tui);
        this.clusterDetail = new ClusterDetailViewRenderer(tui);
        this.fullLogs = new FullLogsViewRenderer(tui);
        this.nodeConfig = new NodeConfigViewRenderer(tui);
    }

    @Override
    public Step<Model> init() {
        return Step.with(new Model(80, 24, null), Cmd.tick(REFRESH_INTERVAL, REFRESH_TAG));
    }

    @Override
    public Step<Model> update(Model model, Msg msg) {
        if (msg instanceof WindowSizeMsg size) {
            return Step.of(model.withSize(size.width(), size.height()));
        }
        if (msg instanceof TickMsg tick && tick.is(REFRESH_TAG)) {
            tui.refreshState();
            return Step.with(model, Cmd.tick(REFRESH_INTERVAL, REFRESH_TAG));
        }
        if (msg instanceof ExternalRefreshMsg) {
            tui.refreshState();
            return Step.of(model);
        }
        if (msg instanceof KeyMsg key) {
            return handleKey(model, key);
        }
        if (model.prompt() != null) {
            model.prompt().update(msg);
            return Step.of(advancePrompt(model));
        }
        return Step.of(model);
    }

    private Step<Model> handleKey(Model model, KeyMsg key) {
        if (model.prompt() != null) {
            model.prompt().update(key);
            return Step.of(advancePrompt(model));
        }
        if (key.is("ctrl+c")) {
            tui.state().running = false;
            return Step.with(model, Cmd.quit());
        }
        String name = keyName(key);
        if (name == null) {
            return Step.of(model);
        }
        TuiPrompt[] opened = new TuiPrompt[1];
        tui.keyHandler().setPromptOpener(prompt -> opened[0] = prompt);
        tui.keyHandler().handleKeyPress(name);
        tui.refreshState();
        Model next = opened[0] != null ? model.withPrompt(opened[0]) : model;
        if (!tui.state().running) {
            return Step.with(next, Cmd.quit());
        }
        return Step.of(next);
    }

    private Model advancePrompt(Model model) {
        TuiPrompt prompt = model.prompt();
        if (prompt != null && prompt.isFinished()) {
            tui.refreshState();
            return model.withPrompt(prompt.nextFlow());
        }
        return model;
    }

    /** Maps a tui4j key to the names {@link TuiKeyHandler} understands. */
    static String keyName(KeyMsg key) {
        if (key.alt()) {
            return null;
        }
        return switch (key.key()) {
            case "up", "down", "left", "right", "enter", "esc", "backspace", "tab", "shift+tab" -> key.key();
            default -> key.isRune() ? (" ".equals(key.text()) ? "space" : key.text()) : null;
        };
    }

    @Override
    public View view(Model model) {
        View screen = switch (tui.state().currentView) {
            case VIEW_CLUSTER_DETAIL -> clusterDetail.view(model.width(), model.height());
            case VIEW_FULL_LOGS -> fullLogs.view(model.width(), model.height());
            case VIEW_NODE_CONFIG -> nodeConfig.view(model.width(), model.height());
            default -> dashboard.view(model.width(), model.height());
        };
        return model.prompt() != null ? model.prompt().view(screen) : screen;
    }
}
