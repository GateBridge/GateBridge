package hexacloud.core.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class TelemetryParameterTest {

    @Test
    public void testFromKeyIsCaseInsensitiveAndTrims() {
        assertEquals(TelemetryParameter.CPU, TelemetryParameter.fromKey("cpu"));
        assertEquals(TelemetryParameter.CPU, TelemetryParameter.fromKey("  CPU  "));
        assertEquals(TelemetryParameter.RAM, TelemetryParameter.fromKey("Ram"));
        assertEquals(TelemetryParameter.LANGUAGE, TelemetryParameter.fromKey("language"));
        assertEquals(TelemetryParameter.LANG, TelemetryParameter.fromKey("LANG"));
        assertEquals(TelemetryParameter.LATENCY, TelemetryParameter.fromKey("latency"));
        assertEquals(TelemetryParameter.STATUS, TelemetryParameter.fromKey("status"));
        assertEquals(TelemetryParameter.EVENT, TelemetryParameter.fromKey("event"));
        assertEquals(TelemetryParameter.PROTOCOL, TelemetryParameter.fromKey("protocol"));
        assertEquals(TelemetryParameter.FORMAT, TelemetryParameter.fromKey("format"));
        assertEquals(TelemetryParameter.HOST, TelemetryParameter.fromKey("host"));
        assertEquals(TelemetryParameter.PORT, TelemetryParameter.fromKey("port"));
        assertEquals(TelemetryParameter.TOKEN, TelemetryParameter.fromKey("token"));
    }

    @Test
    public void testUnknownAndNullKeys() {
        assertNull(TelemetryParameter.fromKey(null));
        assertNull(TelemetryParameter.fromKey(""));
        assertNull(TelemetryParameter.fromKey("unknown"));
        assertNull(TelemetryParameter.fromKey("cpux"));
        assertNull(TelemetryParameter.fromKey("languageX"));
    }
}
