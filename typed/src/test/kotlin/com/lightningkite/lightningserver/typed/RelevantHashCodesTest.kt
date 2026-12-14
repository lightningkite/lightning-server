package com.lightningkite.lightningserver.typed

import com.lightningkite.services.data.Queryable
import com.lightningkite.services.database.*
import com.lightningkite.services.database.optics.*
import kotlin.test.*

@Queryable
data class KeyHolder(val inner: KeyInner, val other: String = "")

@Queryable
data class KeyInner(val name: String)

class RelevantHashCodesTest {
    private val key = KeyHolder.inner + KeyInner.name

    @Test
    fun nestedKeyMatchesNestedCondition() {
        val condition = Condition.And(listOf(key eq "a", KeyHolder.other eq "x"))
        assertEquals(setOf("a".hashCode()), condition.relevantHashCodes(key.fields))
    }

    @Test
    fun nestedKeyIgnoresOtherPaths() {
        assertNull((KeyHolder.other eq "a").relevantHashCodes(key.fields))
        assertNull((KeyHolder.inner eq KeyInner("a")).relevantHashCodes(key.fields))
    }

    @Test
    fun singleFieldKey() {
        val condition = KeyHolder.other inside listOf("a", "b")
        assertEquals(setOf("a".hashCode(), "b".hashCode()), condition.relevantHashCodes(KeyHolder.other.fields))
    }
}
