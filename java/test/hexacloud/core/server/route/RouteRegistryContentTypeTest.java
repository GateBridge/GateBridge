package hexacloud.core.server.route;

import org.junit.jupiter.api.Test;

import java.io.PrintWriter;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #41: content type is computed once per route and cached.
 */
public class RouteRegistryContentTypeTest {

    public static class JsonController implements RouteController {
        @RouteMapping("/v1/nodes_json")
        public void nodes(String args, PrintWriter out) {
            out.print("[]");
        }

        @RouteMapping("/health")
        public void health(String args, PrintWriter out) {
            out.print("{}");
        }

        @RouteMapping("/v1/plain")
        public void plain(String args, PrintWriter out) {
            out.print("ok");
        }
    }

    @Test
    public void testRegisteredRoutesHaveCachedContentTypes() {
        RouteRegistry registry = new RouteRegistry("test");
        registry.registerController(new JsonController());

        assertEquals("application/json; charset=utf-8", registry.getRouteContentType("/V1/NODES_JSON"));
        assertEquals("application/json; charset=utf-8", registry.getRouteContentType("/v1/nodes_json"));
        assertEquals("application/json; charset=utf-8", registry.getRouteContentType("/HEALTH"));
        assertEquals("text/plain", registry.getRouteContentType("/V1/PLAIN"));
    }

    @Test
    public void testDirectRouteFallbackIsCached() {
        RouteRegistry registry = new RouteRegistry("test");
        registry.getRoutes().put("/CUSTOM_JSON", (args, out) -> out.print("{}"));

        assertEquals("application/json; charset=utf-8", registry.getRouteContentType("/CUSTOM_JSON"));
        assertEquals("application/json; charset=utf-8", registry.getRouteContentType("/custom_json"));
        assertEquals("text/plain", registry.getRouteContentType("/unknown"));
        assertEquals("text/plain", registry.getRouteContentType(null));
    }

    @Test
    public void testAdminAndPublicRouteLookups() {
        RouteRegistry registry = new RouteRegistry("test");
        assertTrue(registry.isRouteAdmin("/v1/get_nodes"));
        assertTrue(registry.isRouteAdmin("/V1/GET_NODES_JSON"));
        assertFalse(registry.isRouteAdmin("/custom"));
        assertFalse(registry.isRouteAdmin(null));

        registry.registerController(new RouteController() {
            @RouteMapping(value = "/open", isPublic = true)
            public void open(String args, PrintWriter out) {
                out.print("ok");
            }
        });
        assertTrue(registry.isRoutePublic("/OPEN"));
        assertTrue(registry.isRoutePublic("/open"));
        assertFalse(registry.isRoutePublic("/other"));
    }
}
