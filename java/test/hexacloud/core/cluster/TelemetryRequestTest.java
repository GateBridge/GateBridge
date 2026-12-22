package hexacloud.core.cluster;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #3: allocation-light telemetry argument parser.
 */
public class TelemetryRequestTest {

    @Test
    public void testKeyValueParsingAndDecoding() {
        TelemetryRequest req = TelemetryRequest.parse("c",
                "host=127.0.0.1&port=7001&cpu=33.5&ram=77.25&language=Java&latency=42"
                        + "&status=ONLINE&event=cache+warmed&protocol=HTTP&format=JSON&detail=products&token=secret");

        assertEquals("127.0.0.1", req.getHost());
        assertEquals(7001, req.getPort());
        assertEquals(33.5, req.getCpu());
        assertEquals(77.25, req.getRam());
        assertEquals("Java", req.getLang());
        assertEquals(42, req.getLatency());
        assertEquals("ONLINE", req.getStatusStr());
        assertEquals("cache warmed", req.getEventName());
        assertEquals("HTTP", req.getEventProtocol());
        assertEquals("JSON", req.getEventFormat());

        Map<String, String> attrs = req.getEventAttributes();
        assertEquals("products", attrs.get("detail"));
        assertFalse(attrs.containsKey("host"));
        assertFalse(attrs.containsKey("port"));
        assertFalse(attrs.containsKey("event"));
        assertFalse(attrs.containsKey("protocol"));
        assertFalse(attrs.containsKey("format"));
        assertFalse(attrs.containsKey("token"));
        assertTrue(attrs.containsKey("cpu"));
    }

    @Test
    public void testPositionalParsing() {
        TelemetryRequest req = TelemetryRequest.parse("c",
                "127.0.0.1 8080 cpu=12.5 ram=40 lang=java latency=9 status=ONLINE"
                        + " event=cache.warmed protocol=TCP format=JSON detail=products");

        assertEquals("127.0.0.1", req.getHost());
        assertEquals(8080, req.getPort());
        assertEquals(12.5, req.getCpu());
        assertEquals(40.0, req.getRam());
        assertEquals("java", req.getLang());
        assertEquals(9, req.getLatency());
        assertEquals("ONLINE", req.getStatusStr());
        assertEquals("cache.warmed", req.getEventName());
        assertEquals("TCP", req.getEventProtocol());
        assertEquals("JSON", req.getEventFormat());
        assertEquals("products", req.getEventAttributes().get("detail"));
    }

    @Test
    public void testCaseInsensitiveKeysAndWhitespace() {
        TelemetryRequest req = TelemetryRequest.parse("c",
                "HOST=localhost&PORT=9000&CPU=1.5&RAM=2.5&LANG=Kotlin&LATENCY=3&STATUS=OFFLINE&Extra=Value");

        assertEquals("localhost", req.getHost());
        assertEquals(9000, req.getPort());
        assertEquals(1.5, req.getCpu());
        assertEquals(2.5, req.getRam());
        assertEquals("Kotlin", req.getLang());
        assertEquals(3, req.getLatency());
        assertEquals("OFFLINE", req.getStatusStr());
        assertEquals("Value", req.getEventAttributes().get("extra"));
    }

    @Test
    public void testEmptyAndMalformedInputsDoNotThrow() {
        TelemetryRequest empty = TelemetryRequest.parse("c", "   ");
        assertNull(empty.getHost());
        assertEquals(0, empty.getPort());
        assertTrue(empty.getEventAttributes().isEmpty());

        TelemetryRequest malformed = TelemetryRequest.parse("c",
                "host=localhost&port=not-a-port&cpu=abc&ram=abc&latency=xyz");
        assertEquals("localhost", malformed.getHost());
        assertEquals(0, malformed.getPort());
        assertNull(malformed.getCpu());
        assertNull(malformed.getRam());
        assertNull(malformed.getLatency());

        assertNull(TelemetryRequest.parse("c", null).getHost());
    }
}
