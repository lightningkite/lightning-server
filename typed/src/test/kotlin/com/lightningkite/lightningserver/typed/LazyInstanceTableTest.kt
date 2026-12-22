package com.lightningkite.lightningserver.typed

import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.services.database.*
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LazyInstanceTableTest {
    object TestServer : ServerBuilder() {
        val database = setting("database", Database.Settings())
    }

    private val a = Sample(_id = "a", name = "", note = "open")
    private val b = Sample(_id = "b", name = "", note = "open")
    private val open = Condition<Sample> { it.note eq "open" }
    private val claim = Modification<Sample> { it.note assign "mine" }

    /** Runs [action] on an intercepted table where another request changes row a after the interceptor reads it. */
    private fun whenRowIsTaken(
        permissions: ModelPermissions<Sample> = ModelPermissions.allowAll(),
        action: suspend (Table<Sample>) -> Unit,
    ) = runBlocking {
        TestServer.test({}) {
            execute {
                val raw = TestServer.database().table(DatabaseTableDefinition<Sample>())
                raw.insert(listOf(a, b))
                var taken = false
                action(raw.interceptChangeWithLazyInstance { instance, mod ->
                    instance.await()
                    if (!taken) {
                        taken = true
                        raw.updateOneById("a", Modification { it.note assign "theirs" })
                    }
                    mod
                }.withPermissions(permissions))
                assertEquals("theirs", raw.get("a")?.note)
            }
        }
    }

    private val aIfOpen = Condition<Sample> { (it._id eq "a") and (it.note eq "open") }

    @Test
    fun `updateOne keeps the condition`() = whenRowIsTaken {
        assertEquals(EntryChange<Sample>(null, null), it.updateOne(aIfOpen, claim))
    }

    @Test
    fun `updateOneIgnoringResult keeps the condition`() = whenRowIsTaken {
        assertEquals(false, it.updateOneIgnoringResult(aIfOpen, claim))
    }

    @Test
    fun `replaceOne keeps the condition`() = whenRowIsTaken {
        assertEquals(EntryChange<Sample>(null, null), it.replaceOne(aIfOpen, a.copy(note = "mine")))
    }

    @Test
    fun `replaceOneIgnoringResult keeps the condition`() = whenRowIsTaken {
        assertEquals(false, it.replaceOneIgnoringResult(aIfOpen, a.copy(note = "mine")))
    }

    // Like an upsert without an interceptor, it inserts when nothing matches, and the ID is in use.
    @Test
    fun `upsertOne keeps the condition`() = whenRowIsTaken {
        assertFailsWith<UniqueViolationException> { it.upsertOne(aIfOpen, claim, a.copy(note = "mine")) }
    }

    @Test
    fun `upsertOneIgnoringResult keeps the condition`() = whenRowIsTaken {
        assertFailsWith<UniqueViolationException> { it.upsertOneIgnoringResult(aIfOpen, claim, a.copy(note = "mine")) }
    }

    @Test
    fun `updateMany keeps the condition and reports only changed rows`() = whenRowIsTaken {
        assertEquals(listOf(EntryChange(b, b.copy(note = "mine"))), it.updateMany(open, claim).changes)
    }

    @Test
    fun `updateManyIgnoringResult keeps the condition`() = whenRowIsTaken {
        assertEquals(1, it.updateManyIgnoringResult(open, claim))
    }

    @Test
    fun `update permissions still apply when the row changes`() = whenRowIsTaken(
        ModelPermissions(create = Condition.Always, read = Condition.Always, update = open, delete = Condition.Always)
    ) {
        assertEquals(EntryChange<Sample>(null, null), it.updateOneById("a", claim))
    }

    @Test
    fun `an unconditional update still applies when the row changes`() = runBlocking {
        TestServer.test({}) {
            execute {
                val raw = TestServer.database().table(DatabaseTableDefinition<Sample>())
                raw.insert(listOf(a))
                val change = raw.interceptChangeWithLazyInstance { instance, mod ->
                    instance.await()
                    raw.updateOneById("a", Modification { it.note assign "theirs" })
                    mod
                }.updateOneById("a", claim)
                assertEquals("theirs", change.old?.note)
                assertEquals("mine", raw.get("a")?.note)
            }
        }
    }
}
