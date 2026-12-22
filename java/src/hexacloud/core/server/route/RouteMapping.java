package hexacloud.core.server.route;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RouteMapping {
    String value();
    boolean isPublic() default false;

    /**
     * Marks the route as eligible for the HTTP fast path. Fast-path handlers are
     * invoked directly on the transport I/O thread, so they must not block, sleep,
     * perform slow I/O or acquire contended locks. Keep them small and CPU-bound.
     */
    boolean fastPath() default false;
}
