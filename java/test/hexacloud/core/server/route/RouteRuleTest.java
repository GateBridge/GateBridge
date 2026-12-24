package hexacloud.core.server.route;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class RouteRuleTest {
    @Test
    public void testIngressRuleMatching() {
        RouteRule rule = new RouteRule("auth.hexacloud.net.br", "/api/payment/**", "payment-cluster");
        assertTrue(rule.matches("auth.hexacloud.net.br:3003", "/api/payment/checkout"));
        assertTrue(rule.matches("AUTH.HEXACLOUD.NET.BR:443", "/api/payment"));
        assertTrue(rule.matches("auth.hexacloud.net.br", "/api/payment/"));
        assertFalse(rule.matches("other.domain.com", "/api/payment/checkout"));
        assertFalse(rule.matches("auth.hexacloud.net.br.evil", "/api/payment/checkout"));
        assertFalse(rule.matches("auth.hexacloud.net.br:notaport", "/api/payment/checkout"));
        assertFalse(rule.matches(null, "/api/payment/checkout"));
        assertFalse(rule.matches("auth.hexacloud.net.br", "/api/auth/login"));
        assertFalse(rule.matches("auth.hexacloud.net.br", null));
    }

    @Test
    public void testWildcardAndNullHosts() {
        RouteRule wildcard = new RouteRule("*", "/app/**", "cluster");
        assertTrue(wildcard.matches(null, "/app/x"));
        assertTrue(wildcard.matches("anything.example:8080", "/app"));

        RouteRule anyHost = new RouteRule(null, "/exact", "cluster");
        assertTrue(anyHost.matches(null, "/exact"));
        assertFalse(anyHost.matches("anything", "/exact/"));
    }

    @Test
    public void testHostPortNormalizationAndIpv6() {
        RouteRule portRule = new RouteRule("localhost:8080", "/**", "cluster");
        assertEquals("localhost", portRule.getHost());
        assertTrue(portRule.matches("localhost:9090", "/anything"));
        assertTrue(portRule.matches("LOCALHOST", "/anything"));

        RouteRule ipv6Rule = new RouteRule("[::1]:8080", "/**", "cluster");
        assertEquals("[::1]", ipv6Rule.getHost());
        assertTrue(ipv6Rule.matches("[::1]:9091", "/x"));
        assertTrue(ipv6Rule.matches("[::1]", "/x"));
        assertFalse(ipv6Rule.matches("[::2]", "/x"));

        RouteRule rawIpv6 = new RouteRule("2001:db8::1", "/**", "cluster");
        assertEquals("2001:db8::1", rawIpv6.getHost());
        assertTrue(rawIpv6.matches("2001:db8::1", "/x"));

        RouteRule bracketedNoPort = new RouteRule("[::1]", "/**", "cluster");
        assertEquals("[::1]", bracketedNoPort.getHost());

        RouteRule nonNumericSuffix = new RouteRule("host:abc", "/**", "cluster");
        assertEquals("host:abc", nonNumericSuffix.getHost());
        RouteRule trailingColon = new RouteRule("host:", "/**", "cluster");
        assertEquals("host:", trailingColon.getHost());
    }

    @Test
    public void testSingleLevelWildcardMatching() {
        RouteRule rule = new RouteRule("localhost", "/app/*", "cluster");
        assertTrue(rule.matches("localhost", "/app"));
        assertTrue(rule.matches("localhost", "/app/"));
        assertTrue(rule.matches("localhost", "/app/one"));
        assertFalse(rule.matches("localhost", "/app/one/two"));
        assertFalse(rule.matches("localhost", "/application/one"));
        assertFalse(rule.matches("localhost", "/other"));
    }

    @Test
    public void testMatchAllAndExactPatterns() {
        assertTrue(new RouteRule("localhost", "/**", "c").matches("localhost", "/a/b"));
        assertTrue(new RouteRule("localhost", "/*", "c").matches("localhost", "/a"));
        assertTrue(new RouteRule("localhost", null, "c").matches("localhost", "/anything"));
        assertFalse(new RouteRule("localhost", null, "c").matches("localhost", null));

        RouteRule exact = new RouteRule("localhost", "/health", "c");
        assertTrue(exact.matches("localhost", "/health"));
        assertFalse(exact.matches("localhost", "/health/"));
        assertFalse(exact.matches("localhost", "/healthz"));
    }

    @Test
    public void testRewriteDefaultsToBackendRootWhenTargetPathIsMissing() {
        RouteRule rule = new RouteRule("localhost", "/auth/**", "auth-cluster");
        assertEquals("/", rule.rewritePath("/auth/a"));
        assertEquals("/", rule.rewritePath("/auth"));
        assertNull(rule.getTargetPath());
        assertNotNull(rule.rewritePath(null));
    }

    @Test
    public void testRewriteUsesTargetPathAsBackendBase() {
        RouteRule rule = new RouteRule("localhost", "/auth/**", "auth-cluster", "/api");
        assertEquals("/api/a", rule.rewritePath("/auth/a"));
        assertEquals("/api", rule.rewritePath("/auth"));
        assertEquals("/api/a/b", rule.rewritePath("/auth/a/b"));
        assertEquals("/api", rule.rewritePath("/other"));
    }

    @Test
    public void testRewriteRootTargetStripsMatchedPrefix() {
        RouteRule rule = new RouteRule("localhost", "/auth/**", "auth-cluster", "/");
        assertEquals("/a", rule.rewritePath("/auth/a"));
        assertEquals("/", rule.rewritePath("/auth"));
        assertEquals("/", rule.rewritePath("/auth/"));

        RouteRule rootNoTarget = new RouteRule("localhost", "/**", "auth-cluster", "/");
        assertEquals("/anything", rootNoTarget.rewritePath("/anything"));
    }

    @Test
    public void testSingleLevelRewriteAndTargetNormalization() {
        RouteRule single = new RouteRule("localhost", "/auth/*", "auth-cluster", " api/ ");
        assertEquals("/api", single.getTargetPath());
        assertEquals("/auth/*", single.getPathPattern());
        assertEquals("/api/one", single.rewritePath("/auth/one"));
        assertEquals("/api", single.rewritePath("/auth"));
        assertEquals("/api", single.rewritePath("/auth/"));
        assertEquals("/api", single.rewritePath("/other/one"));

        RouteRule emptyTarget = new RouteRule("localhost", "/auth/**", "auth-cluster", "   ");
        assertEquals("/", emptyTarget.getTargetPath());
        assertEquals("/a", emptyTarget.rewritePath("/auth/a"));

        RouteRule exactOnly = new RouteRule("localhost", "/exact", "auth-cluster", "/backend///");
        assertEquals("/backend", exactOnly.getTargetPath());
        assertEquals("/backend", exactOnly.rewritePath("/exact"));
    }

    @Test
    public void testGettersAndToString() {
        RouteRule rule = new RouteRule("localhost:80", "/app/**", "cluster-a", "/base");
        assertEquals("localhost", rule.getHost());
        assertEquals("/app/**", rule.getPathPattern());
        assertEquals("cluster-a", rule.getClusterName());
        assertEquals("/base", rule.getTargetPath());
        String text = rule.toString();
        assertTrue(text.contains("localhost"));
        assertTrue(text.contains("/app/**"));
        assertTrue(text.contains("cluster-a"));
        assertTrue(text.contains("/base"));
    }
}
