# Events Package

This package contains shared data models for the event system in Lightning Server notifications.

## Files

### eventModels.kt

Core event data models:

- **EventType**: The standard event type, a unique name (`EventType.Name`) with optional tags. Applications may use
  their own type instead, such as an enum; any event type is identified by its `toString()`
- **EventData**: An event occurrence in untyped, serialized form, carried by stored notifications. Generic over the
  event type
- **UserEventType**: Composite key combining a user ID and event name, used for subscriptions

These models are the foundation for tracking events that trigger notifications. Events are stored in an untyped form,
with a JSON-serialized subject, so that one table can hold events about many entity types.
