package hexacloud.core.server.route;

import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

import hexacloud.core.utils.common.DebugUtils;

public class RouteRegistry {

    private final String name;
    private final Map<String, BiConsumer<String, PrintWriter>> routes = new HashMap<>();

    public RouteRegistry() {
        this("Global");
    }

    public RouteRegistry(String name) {
        this.name = name;
    }

    private final java.util.Set<String> publicRoutes = ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> fastPathRoutes = ConcurrentHashMap.newKeySet();
    private final Map<String, String> routeContentTypes = new ConcurrentHashMap<>();
    private final java.util.List<RouteRule> routeRules = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.Set<String> ADMIN_ROUTES = java.util.Collections.unmodifiableSet(
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "/V1/GET_NODES", "/V1/GET_NODES_JSON", "/V1/GET_CLUSTERS_JSON",
                    "/V1/REGISTER", "/V1/TELEMETRY", "/V1/DEREGISTER", "/V1/LIST_CLUSTERS",
                    "/V1/CREATE_CLUSTER", "/V1/GET_CLUSTER_CONFIG", "/V1/GET_GLOBAL_CONFIG",
                    "/V1/SET_ALLOWED_IPS", "/V1/SET_TIMEOUT")));

    public void addRouteRule(RouteRule rule) {
        if (rule != null) {
            this.routeRules.add(rule);
        }
    }

    public java.util.List<RouteRule> getRouteRulesList() {
        return routeRules;
    }

    public java.util.List<RouteRule> getRouteRules() {
        return routeRules;
    }

    public boolean isRoutePublic(String routeName) {
        if (routeName == null) return false;
        if (publicRoutes.contains(routeName)) return true;
        return publicRoutes.contains(routeName.toUpperCase());
    }

    public boolean isRouteFastPath(String routeName) {
        if (routeName == null) return false;
        if (fastPathRoutes.contains(routeName)) return true;
        return fastPathRoutes.contains(routeName.toUpperCase());
    }

    /**
     * Returns the precomputed response content type for a registered route so
     * the hot path does not upper-case route names per request.
     */
    public String getRouteContentType(String routeName) {
        if (routeName == null) {
            return "text/plain";
        }
        String contentType = routeContentTypes.get(routeName);
        if (contentType != null) {
            return contentType;
        }
        String upper = routeName.toUpperCase();
        contentType = routeContentTypes.get(upper);
        if (contentType != null) {
            return contentType;
        }
        // Routes inserted directly through getRoutes() are not registered via
        // annotations; compute once and cache the heuristic result.
        contentType = computeRouteContentType(routeName);
        routeContentTypes.putIfAbsent(routeName, contentType);
        routeContentTypes.putIfAbsent(upper, contentType);
        return contentType;
    }

    /**
     * Computes the JSON vs text/plain classification for a route name once.
     */
    public static String computeRouteContentType(String routeName) {
        if (routeName == null) {
            return "text/plain";
        }
        String upper = routeName.toUpperCase();
        if (upper.equals("/") || upper.endsWith("_JSON") || upper.endsWith("/HEALTH")) {
            return "application/json; charset=utf-8";
        }
        return "text/plain";
    }

    public boolean isRouteAdmin(String routeName) {
        if (routeName == null) return false;
        if (ADMIN_ROUTES.contains(routeName)) return true;
        String upper = routeName.toUpperCase();
        if (!upper.startsWith("/")) {
            upper = "/" + upper;
        }
        return ADMIN_ROUTES.contains(upper);
    }

    public void registerController(RouteController controller) {
        if(controller == null) return;
        
        Class<?> clazz = controller.getClass();
        for(Method method : clazz.getDeclaredMethods()) {
            if(method.isAnnotationPresent(RouteMapping.class)) {
                RouteMapping mapping = method.getAnnotation(RouteMapping.class);
                String raw = mapping.value();
                String pathKey = raw.startsWith("/") ? raw : "/" + raw;
                String upperKey = pathKey.toUpperCase();
                String lowerKey = pathKey.toLowerCase();

                String routeContentType = computeRouteContentType(raw);
                routeContentTypes.put(raw, routeContentType);
                routeContentTypes.put(pathKey, routeContentType);
                routeContentTypes.put(upperKey, routeContentType);
                routeContentTypes.put(lowerKey, routeContentType);
                if (mapping.isPublic()) {
                    publicRoutes.add(raw);
                    publicRoutes.add(pathKey);
                    publicRoutes.add(upperKey);
                    publicRoutes.add(lowerKey);
                }
                if (mapping.fastPath()) {
                    fastPathRoutes.add(raw);
                    fastPathRoutes.add(pathKey);
                    fastPathRoutes.add(upperKey);
                    fastPathRoutes.add(lowerKey);
                }
                
                Class<?>[] paramTypes = method.getParameterTypes();
                if(paramTypes.length == 2 && paramTypes[0] == String.class && paramTypes[1] == PrintWriter.class) {
                    method.setAccessible(true);
                    BiConsumer<String, PrintWriter> handler;
                    try {
                        java.lang.invoke.MethodHandles.Lookup lookup = java.lang.invoke.MethodHandles.lookup();
                        java.lang.invoke.MethodHandle mh = lookup.unreflect(method);
                        final java.lang.invoke.MethodHandle boundMh = mh.bindTo(controller);
                        handler = (args, out) -> {
                            try {
                                boundMh.invoke(args, out);
                            } catch(Throwable e) {
                                DebugUtils.error("Failed to invoke route method: " + method.getName(), e);
                                out.println("ERROR: Internal server error");
                            }
                        };
                    } catch (Exception ex) {
                        handler = (args, out) -> {
                            try {
                                method.invoke(controller, args, out);
                            } catch(Exception e) {
                                DebugUtils.error("Failed to invoke route method: " + method.getName(), e);
                                out.println("ERROR: Internal server error");
                            }
                        };
                    }
                    routes.put(raw, handler);
                    routes.put(pathKey, handler);
                    routes.put(upperKey, handler);
                    routes.put(lowerKey, handler);
                    DebugUtils.info("RouteScanner: [" + name + "] Registered route '" + raw + "' mapping to method " + clazz.getSimpleName() + "." + method.getName());
                } else {
                    DebugUtils.error("RouteScanner: Failed to register method " + clazz.getSimpleName() + "." + method.getName() + " -> Must accept parameters (String, PrintWriter)");
                }
            }
        }
    }

    public Map<String, BiConsumer<String, PrintWriter>> getRoutes() {
        return routes;
    }
}
