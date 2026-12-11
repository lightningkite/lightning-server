# Events Package

Server-side implementation for type-safe event handling in the notification system.

## Files

### Event.kt

- **EventDefinition**: A type-safe event definition, pairing an event type value of type `E` (`EventType`, or any
  type such as an enum, identified by its `toString()`) with the model information for its subject
- **Event**: A type-safe event occurrence carrying the full subject entity, not just its ID. Converts to an untyped
  `EventData` for storage

### EventHandler.kt

- **EventHandler**: Interface for handling events. `NotificationEndpoints` implements it
- **EventLauncher**: Launches one event type, either through its task (`launcher(subject)`) or inline
  (`handleInline(subject)`)
- **`EventHandler.event(name, info) { ... }`**: Defines an event type, registers it, and returns its `EventLauncher`. The
  setup block is where content generators and subscribers are attached. `event(value, info) { ... }` does the same
  for an application-defined event type, such as an enum constant

### EventRegistry.kt

- **EventRegistry**: The event definitions one `EventHandler` handles. Each handler has its own `EventRegistry.Key`; `event(...)` registers into the declaring builder's extensions, and the built server holds the sealed, merged map

### EventEndpoints.kt

- **EventEndpoints**: REST API for querying registered event types with permissions

Each event's task is mounted at `/events/{event-name}`, so launching an event is a queued task that runs as a child of
whatever launched it.
