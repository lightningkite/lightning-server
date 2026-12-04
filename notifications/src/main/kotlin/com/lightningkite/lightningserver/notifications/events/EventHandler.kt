package com.lightningkite.lightningserver.notifications.events

import com.lightningkite.lightningserver.LightningServerDsl
import com.lightningkite.lightningserver.definition.Task
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.invoke
import com.lightningkite.lightningserver.typed.ModelInfo
import com.lightningkite.lightningserver.typed.sdk.kabobCase
import com.lightningkite.services.database.HasId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Interface for handling typed events in the notification system.
 *
 * Implementations define how events are processed, typically by determining
 * which users should be notified and generating notification content.
 *
 * @param E The event type this handler accepts, such as [EventType] or an application enum
 */
public interface EventHandler<E> {
    /** Key to register and get registered events for this handler. Must reference a single instance, as keys are compared by identity. */
    public val eventsKey: EventRegistry.Key<E>

    context(runtime: ServerRuntime)
    public suspend fun <T : HasId<ID>, ID : Comparable<ID>> handle(event: Event<E, T, ID>)
}

/**
 * Provides task-based event launching capabilities for a specific event type.
 *
 * This is created by the `EventHandler.event(...)` dsl.
 *
 * This class creates a task endpoint that can process events either inline (immediate handling)
 * or asynchronously through the task system. Events can be triggered by calling the task
 * directly or using the invoke operator.
 *
 * **Important:** The [task] endpoint is automatically mounted at `/events/{event-name}`, the kebab-cased event name.
 *
 * ## Usage
 *
 * You use an [EventLauncher] by simply invoking it to notify an event has occurred. Ex.
 *
 * ```kotlin
 * object AppNotifications : NotificationEndpoints(...) {   // Notification Event Handler
 *    ...
 * }
 *
 * object ModelEndpoints : ServerBuilder() {
 *    val info = Server.database.modelInfo(
 *        ...,
 *        signals = { table ->
 *           table.postCreate { notifyCreated(it) } // invoke the launcher to launch the event
 *        }
 *    )
 *
 *    // Define an event (returns an `EventLauncher`)
 *    val notifyCreated = AppNotifications.event("Model Created", info) {
 *        ... // setup
 *    }
 * }
 * ```
 *
 * @param E The event type
 * @param T The subject entity type
 * @param ID The ID type of the subject entity
 * @property event The event type definition
 * @property handler The event handler that processes this event type
 * @property name Convenience accessor for the event type name
 * @property task The task endpoint for asynchronous event processing
 */
public class EventLauncher<E, H : EventHandler<E>, T : HasId<ID>, ID : Comparable<ID>> internal constructor(
    public val event: EventDefinition<E, T, ID>,
    public val handler: H,
    timeout: Duration = 5.minutes,
) : ServerBuilder() {
    public val name: EventType.Name get() = event.name

    /**
     * Handles the event inline without going through the task system.
     * Useful for immediate processing or in unit tests.
     */
    context(_: ServerRuntime)
    public suspend fun handleInline(subject: T) {
        handler.handle(Event(event, subject))
    }

    public val task: Task<T> = path bind Task(event.info.serializer, timeout) { handleInline(it) }

    /**
     * Launches the event asynchronously through the task system.
     */
    context(_: ServerRuntime)
    public suspend operator fun invoke(subject: T): Unit = task(subject)
}

/**
 * Defines an event whose type is an application-defined value such as an enum constant, registers it, and returns
 * its [EventLauncher].
 *
 * Otherwise the same as the overload taking a name, which uses [EventType].
 *
 * @param type The event type value; its `toString()` is the event's name and must be unique within this handler
 */
@Suppress("DSL_MARKER_APPLIED_TO_WRONG_TARGET")
@LightningServerDsl
context(builder: ServerBuilder)
public fun <E, HANDLER : EventHandler<E>, T : HasId<ID>, ID : Comparable<ID>> HANDLER.event(
    type: E,
    info: ModelInfo<*, T, ID>,
    timeout: Duration = 5.minutes,
    additionalSetup: HANDLER.(EventDefinition<E, T, ID>) -> Unit,
): EventLauncher<E, HANDLER, T, ID> {
    val definition = EventDefinition(type, info)

    builder.extensions[eventsKey].register(definition)

    additionalSetup(definition)

    val launcher = EventLauncher(definition, this, timeout)

    with(builder) {
        path.path("events").path(definition.name.raw.kabobCase()) include launcher
    }

    return launcher
}