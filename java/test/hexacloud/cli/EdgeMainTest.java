package hexacloud.cli;

import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingProtocol;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.PerformanceProfile;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class EdgeMainTest {

    @SuppressWarnings("unchecked")
    private static List<ServerNode> parseUpstreams(String raw) throws Exception {
        Method method = EdgeMain.class.getDeclaredMethod("parseUpstreams", String.class);
        method.setAccessible(true);
        return (List<ServerNode>) method.invoke(null, raw);
    }

    private static PerformanceProfile parseProfile(String value) throws Exception {
        Method method = EdgeMain.class.getDeclaredMethod("parseProfile", String.class);
        method.setAccessible(true);
        try {
            return (PerformanceProfile) method.invoke(null, value);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    private static Throwable parseUpstreamsFailure(String raw) throws Exception {
        Method method = EdgeMain.class.getDeclaredMethod("parseUpstreams", String.class);
        method.setAccessible(true);
        try {
            method.invoke(null, raw);
            fail("Expected IllegalArgumentException for " + raw);
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    @Test
    public void testHelpArgumentsPrintUsageAndReturn() throws Exception {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            EdgeMain.main(new String[]{"--help"});
            EdgeMain.main(new String[]{"-h"});
        } finally {
            System.setOut(originalOut);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("Usage: java -jar"), out);
        assertTrue(out.contains("GB_* environment variables"), out);
    }

    @Test
    public void testParseUpstreamsHandlesSchemesDefaultsAndWhitespace() throws Exception {
        assertTrue(parseUpstreams(null).isEmpty());
        assertTrue(parseUpstreams("  ").isEmpty());
        assertTrue(parseUpstreams(" , , ").isEmpty());

        List<ServerNode> nodes = parseUpstreams(
                " localhost:8080, https://secure.example/path, http://plain.example:9000, plain.example, HTTPS://UPPER.example ");
        assertEquals(5, nodes.size());

        ServerNode plainHttp = nodes.get(0);
        assertEquals("upstream-1", plainHttp.name());
        assertEquals("http://localhost", plainHttp.host());
        assertEquals(8080, plainHttp.port());
        assertEquals(NodeStatus.ONLINE, plainHttp.status());
        assertFalse(plainHttp.isExternal());
        assertEquals(PingProtocol.NONE, plainHttp.pingProtocol());
        assertEquals("/", plainHttp.pingPath());

        ServerNode https = nodes.get(1);
        assertEquals("upstream-2", https.name());
        assertEquals("https://secure.example", https.host());
        assertEquals(443, https.port());

        ServerNode explicit = nodes.get(2);
        assertEquals("http://plain.example", explicit.host());
        assertEquals(9000, explicit.port());

        ServerNode defaultHttp = nodes.get(3);
        assertEquals("http://plain.example", defaultHttp.host());
        assertEquals(80, defaultHttp.port());

        ServerNode lowercased = nodes.get(4);
        assertEquals("upstream-5", lowercased.name());
        assertEquals("https://UPPER.example", lowercased.host());
        assertEquals(443, lowercased.port());
    }

    @Test
    public void testParseUpstreamsRejectsInvalidEntries() throws Exception {
        assertTrue(parseUpstreamsFailure("http:///path").getMessage().contains("missing host"));
        assertTrue(parseUpstreamsFailure(":8080").getMessage().contains("Invalid GB_UPSTREAMS entry"));
        assertTrue(parseUpstreamsFailure("bad host:8080").getMessage().contains("Invalid GB_UPSTREAMS entry"));
    }

    @Test
    public void testParseProfileAndHelpers() throws Exception {
        assertEquals(PerformanceProfile.BALANCED_1GB, parseProfile("balanced_1gb"));
        assertEquals(PerformanceProfile.STANDARD, parseProfile("  standard "));
        assertEquals(PerformanceProfile.MAX_PERFORMANCE, parseProfile("MAX_PERFORMANCE"));
        assertThrows(IllegalArgumentException.class, () -> parseProfile("unknown"));

        Method firstNonBlank = EdgeMain.class.getDeclaredMethod("firstNonBlank", String.class, String.class);
        firstNonBlank.setAccessible(true);
        assertEquals("first", firstNonBlank.invoke(null, " first ", "second"));
        assertEquals("second", firstNonBlank.invoke(null, "  ", " second "));
        assertNull(firstNonBlank.invoke(null, null, "  "));
        assertNull(firstNonBlank.invoke(null, null, null));

        Method env = EdgeMain.class.getDeclaredMethod("env", String.class, String.class);
        env.setAccessible(true);
        assertEquals("default", env.invoke(null, "GB_UNSET_TEST_VARIABLE", "default"));
        assertEquals(" fallback ", env.invoke(null, "PATH_TEST_UNSET_VARIABLE", " fallback "));

        Method envInt = EdgeMain.class.getDeclaredMethod("envInt", String.class, int.class);
        envInt.setAccessible(true);
        assertEquals(1234, envInt.invoke(null, "GB_UNSET_TEST_INTEGER", 1234));
    }
}
