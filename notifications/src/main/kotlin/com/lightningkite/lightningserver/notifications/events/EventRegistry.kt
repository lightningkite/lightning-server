package com.lightningkite.lightningserver.notifications.events

import com.lightningkite.lightningserver.definition.MutableExtensions
import com.lightningkite.lightningserver.definition.builder.*
import com.lightningkite.services.data.toSealedMap

/**
 * The event definitions an [EventHandler] handles, keyed by their event type.
 *
 * Registering the same definition twice is allowed; registering a different definition for a taken type throws
 * [DuplicateRegistrationException].
 */
public class EventRegistry<E> private constructor(
    private val registry: MapRegistry<E, EventDefinition<E, *, *>>,
) : Map<E, EventDefinition<E, *, *>> by registry {
    public constructor() : this(MapRegistry())

    public fun register(definition: EventDefinition<E, *, *>) {
        registry[definition.type]?.let { registered ->
            if (registered != definition) throw DuplicateRegistrationException(
                "Event type ${registered.type} is already registered with a different definition.",
                registered,
                definition
            )
            return
        }
        registry.register(definition.type, definition)
    }

    /**
     * Identifies one [EventHandler]'s registry in server extensions.
     *
     * A builder's extensions hold a writable [EventRegistry]; a built server's hold a sealed [Map] of every event
     * registered anywhere in it. Each handler needs its own instance, since keys are compared by identity.
     */
    public class Key<E> : MutableExtensions.WritableKey<EventRegistry<E>, Map<E, EventDefinition<E, *, *>>> {
        override fun default(): EventRegistry<E> = EventRegistry()
        override fun EventRegistry<E>.include(other: Map<E, EventDefinition<E, *, *>>) {
            for (definition in other.values) register(definition)
        }

        override fun seal(data: Map<E, EventDefinition<E, *, *>>): Map<E, EventDefinition<E, *, *>> =
            data.toSealedMap()
    }
}
