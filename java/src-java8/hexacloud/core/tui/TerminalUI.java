package hexacloud.core.tui;

import hexacloud.core.ports.RunningGatewayPort;
import hexacloud.core.ports.TerminalUiPort;

/**
 * Java 8 stub: the interactive TUI is built on tui4j, which requires
 * Java 17, so on the Java 8 runtime the console is unavailable and the gateway
 * keeps running with standard logging.
 */
public class TerminalUI implements TerminalUiPort {

    private String displayName;
    private boolean tokenManagementEnabled = true;

    public TerminalUI(String displayName) {
        this.displayName = displayName != null ? displayName : "GateBridge Control Plane";
    }

    public static void startTerminal(String displayName) {
        new TerminalUI(displayName).start();
    }

    public static void startTerminal(String displayName, RunningGatewayPort gateway) {
        new TerminalUI(displayName).seedGateway(gateway).start();
    }

    @Override
    public TerminalUiPort displayName(String displayName) {
        this.displayName = displayName;
        return this;
    }

    @Override
    public TerminalUiPort readOnly(boolean readOnly) {
        return this;
    }

    @Override
    public TerminalUiPort gatewayManagementEnabled(boolean enabled) {
        return this;
    }

    @Override
    public TerminalUiPort clusterManagementEnabled(boolean enabled) {
        return this;
    }

    @Override
    public TerminalUiPort nodeManagementEnabled(boolean enabled) {
        return this;
    }

    @Override
    public TerminalUiPort nodeConfigurationEnabled(boolean enabled) {
        return this;
    }

    @Override
    public TerminalUiPort tokenManagementEnabled(boolean enabled) {
        this.tokenManagementEnabled = enabled;
        return this;
    }

    @Override
    public TerminalUiPort redirectSystemOut(boolean redirect) {
        return this;
    }

    @Override
    public TerminalUiPort seedGateway(RunningGatewayPort gateway) {
        return this;
    }

    @Override
    public void start() {
        System.out.println(">>> " + displayName + ": the DevOps TUI requires Java 17 (tui4j). "
                + "Gateway keeps running with standard logging.");
    }

    @Override
    public void startToggleMode() {
        start();
    }

    @Override
    public boolean tokenManagementEnabled() {
        return tokenManagementEnabled;
    }
}
