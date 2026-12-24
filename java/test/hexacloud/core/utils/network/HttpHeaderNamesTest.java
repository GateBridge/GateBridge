package hexacloud.core.utils.network;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class HttpHeaderNamesTest {

    @Test
    public void testHopByHopHeaderNamesCaseInsensitive() {
        assertTrue(HttpHeaderNames.isHopByHop("connection"));
        assertTrue(HttpHeaderNames.isHopByHop("Connection"));
        assertTrue(HttpHeaderNames.isHopByHop("keep-alive"));
        assertTrue(HttpHeaderNames.isHopByHop("Proxy-Authenticate"));
        assertTrue(HttpHeaderNames.isHopByHop("proxy-authorization"));
        assertTrue(HttpHeaderNames.isHopByHop("TE"));
        assertTrue(HttpHeaderNames.isHopByHop("trailer"));
        assertTrue(HttpHeaderNames.isHopByHop("Transfer-Encoding"));
        assertTrue(HttpHeaderNames.isHopByHop("upgrade"));
        assertTrue(HttpHeaderNames.isHopByHop("Proxy-Connection"));
        assertFalse(HttpHeaderNames.isHopByHop("content-length"));
        assertFalse(HttpHeaderNames.isHopByHop("x-custom-header"));
        assertFalse(HttpHeaderNames.isHopByHop("te1"));
        assertFalse(HttpHeaderNames.isHopByHop(null));
    }

    @Test
    public void testConnectionHeaderTokenMatching() {
        List<String> values = Arrays.asList("keep-alive", " X-Drop , Other ", null);
        assertTrue(HttpHeaderNames.isConnectionHeaderToken("x-drop", values));
        assertTrue(HttpHeaderNames.isConnectionHeaderToken("X-DROP", values));
        assertTrue(HttpHeaderNames.isConnectionHeaderToken("keep-alive", values));
        assertTrue(HttpHeaderNames.isConnectionHeaderToken("other", values));
        assertFalse(HttpHeaderNames.isConnectionHeaderToken("drop", values));
        assertFalse(HttpHeaderNames.isConnectionHeaderToken("x-drop", Collections.emptyList()));
        assertFalse(HttpHeaderNames.isConnectionHeaderToken("x-drop", Collections.singletonList((String) null)));
        assertFalse(HttpHeaderNames.isConnectionHeaderToken(null, values));
        assertFalse(HttpHeaderNames.isConnectionHeaderToken("x-drop", null));
    }

    @Test
    public void testContainsIgnoreCase() {
        assertTrue(HttpHeaderNames.containsIgnoreCase("keep-alive, close", "close"));
        assertTrue(HttpHeaderNames.containsIgnoreCase("CLOSE", "close"));
        assertTrue(HttpHeaderNames.containsIgnoreCase("x-chunked", "chunk"));
        assertFalse(HttpHeaderNames.containsIgnoreCase("keep-alive", "close"));
        assertFalse(HttpHeaderNames.containsIgnoreCase(null, "close"));
        assertFalse(HttpHeaderNames.containsIgnoreCase("close", null));
        assertFalse(HttpHeaderNames.containsIgnoreCase("close", "longer-than-value"));
    }
}
