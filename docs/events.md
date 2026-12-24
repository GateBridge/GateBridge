# Custom Events

GateBridge includes a lightweight event system in `java/src/hexacloud/core/event/`.

## Core event concepts

- `Event` — marker interface for all event types.
- `EventController` — marker interface for listener containers.
- `@Subscribe` — annotates event handler methods.
- `EventBusManager` — event registration and dispatch manager.

## Registering event listeners

Create a controller class and annotate methods with `@Subscribe`.
Each subscribed method must accept exactly one parameter that implements `Event`.

Example:

```java
record UserCustomEvent(String message) implements Event {}

class CustomEventListener implements EventController {
    @Subscribe
    public void onCustomEvent(UserCustomEvent event) {
        DebugUtils.info("UserCustomEvent received: " + event.message());
    }
}
```

### 1. Automatic Registration (Recommended)

The framework automatically scans the classpath at startup for any public class implementing `EventController` (that has a default no-argument constructor) and registers it automatically to the event bus. No manual registration is needed!

### 2. Manual Registration (Alternative)

If you prefer to control instantiation, you can register the listener instance manually with a gateway event manager:

```java
runningGateway.eventManager().registerListener(new CustomEventListener());
```

## Dispatching events

Events are dispatched through the same event manager:

```java
runningGateway.eventManager().dispatch(new UserCustomEvent("Hello from Hexacloud"));
```

The event bus finds all registered subscribers for the event type and invokes them.

## Built-in events

The event subsystem can also handle framework events such as cluster and node lifecycle events.

For example, `NodeRegistered` is dispatched when a node is successfully registered with the cluster:

```java
@Subscribe
public void onNodeRegistered(NodeRegistered event) {
    DebugUtils.info("Node registered: " + event.node().getFullHost());
}
```

Service nodes can also submit custom named events through the telemetry endpoint by sending the optional `event` parameter:

```text
/v1/telemetry?host=localhost&port=3004&event=cache.warmed&protocol=grpc&format=json&detail=products
```

This dispatches `ClusterEvent.NodeEventSubmitted`, which can be handled like any other framework event:

```java
@Subscribe
public void onNodeEvent(ClusterEvent.NodeEventSubmitted event) {
    DebugUtils.info("Node event: " + event.event() + " from " + event.host());
    DebugUtils.info("Protocol/format: " + event.protocol() + "/" + event.format());
    DebugUtils.info("Attributes: " + event.attributes());
}
```

The event payload includes the registered node host, port, protocol, format, event name, and non-sensitive attributes submitted by the service. If `protocol` is omitted, GateBridge uses the node's configured ping protocol as the default.

## Best practices

- register event listeners before performing actions that emit events
- keep event handlers stateless where possible
- use event records for simple payloads

## Example from `Main.java`

Event examples are available in [Examples](examples.md), including custom event records and controller registration.
