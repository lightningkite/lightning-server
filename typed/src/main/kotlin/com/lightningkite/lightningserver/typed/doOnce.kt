package com.lightningkite.lightningserver.typed

import com.lightningkite.lightningserver.definition.PreDeployTask
import com.lightningkite.lightningserver.definition.Runtime
import com.lightningkite.lightningserver.definition.StartupTask
import com.lightningkite.lightningserver.runtime.*
import com.lightningkite.services.data.Queryable
import com.lightningkite.services.database.*
import com.lightningkite.services.database.optics.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Queryable
public data class ActionHasOccurred(
    override val _id: String,
    val started: Instant? = null,
    val completed: Instant? = null,
    val errorMessage: String? = null,
) : HasId<String>

private val actionHasOccurredTable = DatabaseTableDefinition<ActionHasOccurred>()

/**
 * Runs [action] unless it has already completed under [key], recording completion in [database].
 *
 * If [action] throws, the error is recorded, the key is released so a later call retries, and the
 * exception propagates, so a failed [startupOnce] fails startup and a failed [predeployOnce] fails the deploy.
 * */
context(runtime: ServerRuntime)
public suspend fun doOnce(
    key: String,
    database: Runtime<Database>,
    timeout: Duration = 60.seconds,
    action: suspend context(ServerRuntime) () -> Unit,
) {
    val table = database().prepare(actionHasOccurredTable)

    val existing = table.get(key)
    if (existing == null) {
        try {
            table.insertOne(ActionHasOccurred(_id = key, started = now()))
        } catch (_: UniqueViolationException) {
            return // Another instance started it since the read above.
        }
    } else {
        val lock = table.updateOne(
            Condition<ActionHasOccurred> {
                it._id.eq(key) and it.completed.eq(null) and (it.started.eq(null) or it.started.notNull.lt(now() - timeout))
            },
            Modification { it.started assign now() }
        )
        if (lock.new == null) return
    }

    try {
        action(runtime)
        table.updateOneById(
            key,
            Modification {
                it.completed assign now()
                it.errorMessage assign null
            }
        )
    } catch (e: Exception) {
        table.updateOneById(
            key,
            Modification {
                (it.errorMessage assign e.message)
                (it.started assign null)
            }
        )
        throw e
    }
}

/**
 * Creates a [StartupTask] that calls [doOnce] with its bound path as its key.
 * */
public fun startupOnce(
    database: Runtime<Database>,
    migrateKey: Boolean = false,
    dependencies: List<StartupTask> = emptyList(),
    timeout: Duration = 60.seconds,
    action: suspend context(ServerRuntime) () -> Unit,
): StartupTask =
    StartupTask(dependencies, timeout) {
        if (migrateKey) {
            val oldKey = location.segments.lastOrNull()?.toString() ?: ""
            val newKey = location.toString()

            val table = database().prepare(actionHasOccurredTable)

            if (table.get(newKey) == null) table.get(oldKey)?.let { old ->
                try {
                    table.insertOne(old.copy(_id = newKey))
                } catch (_: UniqueViolationException) {
                    // Another instance migrated it since the read above.
                }
            }
        }

        doOnce(
            key = location.toString(),
            database = database,
            timeout = timeout,
            action = action
        )
    }

/**
 * Creates a [PreDeployTask] that calls [doOnce] with its bound path as its key.
 * */
public fun predeployOnce(
    database: Runtime<Database>,
    migrateKey: Boolean = false,
    dependencies: () -> List<PreDeployTask> = { emptyList() },
    timeout: Duration = 60.seconds,
    action: suspend context(ServerRuntime) () -> Unit,
): PreDeployTask =
    PreDeployTask(dependencies, timeout) {
        if (migrateKey) {
            val oldKey = location.segments.lastOrNull()?.toString() ?: ""
            val newKey = location.toString()

            val table = database().prepare(actionHasOccurredTable)

            if (table.get(newKey) == null) table.get(oldKey)?.let { old ->
                try {
                    table.insertOne(old.copy(_id = newKey))
                } catch (_: UniqueViolationException) {
                    // Another instance migrated it since the read above.
                }
            }
        }

        doOnce(
            key = location.toString(),
            database = database,
            timeout = timeout,
            action = action
        )
    }