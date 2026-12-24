package hexacloud.core.server.route;

import org.junit.jupiter.api.Test;
import java.io.PrintWriter;
import static org.junit.jupiter.api.Assertions.*;

public class PathResolverTest {
    @Test
    public void testCleanSlashesAndResolveLocal() {
        RouteRegistry registry = new RouteRegistry();
        registry.registerController(new RouteController() {
            @RouteMapping("/v1/list_clusters")
            public void test(String args, java.io.PrintWriter out) {}
        });

        RouteResolution res = PathResolver.resolve("//v1//list_clusters", "localhost", registry);
        assertTrue(res.isLocal());
        assertEquals("/V1/LIST_CLUSTERS", res.localRouteName());
        assertFalse(res.isProxy());
        assertFalse(res.matchedRouteRule());
    }

    @Test
    public void testResolveProxyWithVersionPrefix() {
        RouteRegistry registry = new RouteRegistry();
        RouteResolution res = PathResolver.resolve("/v1/clusters/watata/get_nodes", "localhost", registry);
        assertTrue(res.isProxy());
        assertEquals("watata", res.targetClusterName());
        assertEquals("/get_nodes", res.targetSubpath());
        assertEquals("/V1/GET_NODES", res.resolveTargetRouteKey());
    }

    @Test
    public void testLocalRouteRegistration() {
        RouteRegistry registry = new RouteRegistry();
        registry.registerController(new RouteController() {
            @RouteMapping(value = "/hello")
            public void test(String args, java.io.PrintWriter out) {}
        });

        RouteResolution res = PathResolver.resolve("/hello", "localhost", registry);
        assertTrue(res.isLocal());
        assertEquals("/HELLO", res.localRouteName());

        RouteResolution upper = PathResolver.resolve("/HELLO", "localhost", registry);
        assertTrue(upper.isLocal());
        assertEquals("/HELLO", upper.localRouteName());
    }

    @Test
    public void testNullAndEmptyPathsReturnEmptyResolution() {
        RouteRegistry registry = new RouteRegistry();
        RouteResolution fromNull = PathResolver.resolve(null, "localhost", registry);
        assertFalse(fromNull.isLocal());
        assertFalse(fromNull.isProxy());
        assertNull(fromNull.localRouteName());
        assertNull(fromNull.targetClusterName());

        RouteResolution fromEmpty = PathResolver.resolve("", "localhost", registry);
        assertFalse(fromEmpty.isLocal());
        assertFalse(fromEmpty.isProxy());
    }

    @Test
    public void testLocalDirectExactKeyAndUpperFallback() {
        RouteRegistry registry = new RouteRegistry();
        registry.getRoutes().put("CUSTOM_PATH", (args, out) -> out.print("custom"));
        registry.getRoutes().put("/Mixed_Case", (args, out) -> out.print("mixed"));

        RouteResolution direct = PathResolver.resolve("/CUSTOM_PATH", null, registry);
        assertTrue(direct.isLocal());
        assertEquals("CUSTOM_PATH", direct.localRouteName());

        RouteResolution exact = PathResolver.resolve("/Mixed_Case", null, registry);
        assertTrue(exact.isLocal());
        assertEquals("/MIXED_CASE", exact.localRouteName());

        RouteResolution noLeadingSlash = PathResolver.resolve("custom_path", null, registry);
        assertTrue(noLeadingSlash.isLocal());
        assertEquals("CUSTOM_PATH", noLeadingSlash.localRouteName());
    }

    @Test
    public void testVersionedAliases() {
        RouteRegistry registry = new RouteRegistry();
        registry.registerController(new RouteController() {
            @RouteMapping("/v1/get_nodes")
            public void getNodes(String args, PrintWriter out) {}
        });
        RouteResolution withoutV1 = PathResolver.resolve("/get_nodes", "localhost", registry);
        assertTrue(withoutV1.isLocal());
        assertEquals("/V1/GET_NODES", withoutV1.localRouteName());

        RouteRegistry rootRegistry = new RouteRegistry();
        rootRegistry.registerController(new RouteController() {
            @RouteMapping("/")
            public void root(String args, PrintWriter out) {}
        });
        RouteResolution rootAlias = PathResolver.resolve("/V1", "localhost", rootRegistry);
        assertTrue(rootAlias.isLocal());
        assertEquals("/", rootAlias.localRouteName());
    }

    @Test
    public void testLocalRouteNotFoundAndProxyPrefix() {
        RouteRegistry registry = new RouteRegistry();
        RouteResolution missing = PathResolver.resolve("/unknown", "localhost", registry);
        assertFalse(missing.isLocal());
        assertFalse(missing.isProxy());

        RouteResolution prefixed = PathResolver.resolve("/prefix/clusters/cluster-a/api/v1", "localhost", registry);
        assertTrue(prefixed.isProxy());
        assertEquals("cluster-a", prefixed.targetClusterName());
        assertEquals("/api/v1", prefixed.targetSubpath());
        assertEquals("/prefix", prefixed.versionPrefix());
        assertEquals("/PREFIX/API/V1", prefixed.resolveTargetRouteKey());

        RouteResolution noSubpath = PathResolver.resolve("/clusters/cluster-a", "localhost", registry);
        assertTrue(noSubpath.isProxy());
        assertEquals("cluster-a", noSubpath.targetClusterName());
        assertEquals("/", noSubpath.targetSubpath());
    }

    @Test
    public void testIngressRouteRuleMatchingOrderAndRewrite() {
        RouteRegistry registry = new RouteRegistry();
        registry.addRouteRule(new RouteRule("localhost", "/auth/**", "auth-cluster", "/"));
        registry.addRouteRule(new RouteRule("*", "/auth/admin/**", "admin-cluster", "/admin"));
        registry.addRouteRule(new RouteRule("localhost", "/exact", "exact-cluster"));

        RouteResolution first = PathResolver.resolve("/auth/login", "localhost:4001", registry);
        assertTrue(first.isProxy());
        assertTrue(first.matchedRouteRule());
        assertEquals("auth-cluster", first.targetClusterName());
        assertEquals("/login", first.targetSubpath());

        RouteResolution admin = PathResolver.resolve("/auth/admin/x", "localhost", registry);
        assertEquals("auth-cluster", admin.targetClusterName());

        RouteResolution exactRule = PathResolver.resolve("/exact", "localhost", registry);
        assertTrue(exactRule.matchedRouteRule());
        assertEquals("exact-cluster", exactRule.targetClusterName());
        assertEquals("/", exactRule.targetSubpath());
    }

    @Test
    public void testNoRegistryAndRouteRuleHostMismatch() {
        RouteResolution noRegistry = PathResolver.resolve("/foo/clusters/c/x", "localhost", null);
        assertTrue(noRegistry.isProxy());
        assertEquals("c", noRegistry.targetClusterName());
        assertEquals("/x", noRegistry.targetSubpath());

        RouteRegistry registry = new RouteRegistry();
        registry.addRouteRule(new RouteRule("example.com", "/app/**", "cluster"));
        RouteResolution mismatch = PathResolver.resolve("/app/x", "localhost", registry);
        assertFalse(mismatch.isLocal());
        assertFalse(mismatch.isProxy());
    }
}
