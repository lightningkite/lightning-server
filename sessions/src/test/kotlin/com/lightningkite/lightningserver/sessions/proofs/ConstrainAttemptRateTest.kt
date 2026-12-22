// by Claude
package com.lightningkite.lightningserver.sessions.proofs

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger
import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.test.execute
import com.lightningkite.lightningserver.runtime.test.test
import com.lightningkite.lightningserver.serialization.registerBasicMediaTypeCoders
import com.lightningkite.lightningserver.sessions.proofs.extensions.constrainAttemptRate
import com.lightningkite.services.cache.Cache
import com.lightningkite.services.cache.get
import com.lightningkite.services.withClock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Tests for [constrainAttemptRate]'s exponential backoff behavior.
 *
 * The RAM [Cache] evaluates TTL expiry against [Clock.default], which reads the coroutine-context
 * clock set by [withClock], while `now()` reads the [ServerRuntime] clock passed to `test`. Both are
 * driven by the same [MutableClock] here so advancing time expires cache entries deterministically.
 */
class ConstrainAttemptRateTest {

    object TestServer : ServerBuilder() {
        init { registerBasicMediaTypeCoders() }

        val cache = setting("cache", Cache.Settings("ram"))
    }

    /** A clock whose [now] can be moved forward to simulate elapsed time in tests. */
    private class MutableClock(var instant: Instant = Instant.parse("2024-01-01T00:00:00Z")) : Clock {
        override fun now(): Instant = instant
        fun advance(by: Duration) {
            instant += by
        }
    }

    /** Runs [failures] failing attempts (each below the block threshold), asserting each rethrows. */
    context(server: ServerRuntime)
    private suspend fun Cache.failN(key: String, count: Int, blocked: Duration, failures: Int) {
        repeat(failures) {
            assertFailsWith<IllegalStateException> {
                constrainAttemptRate(key, count = count, blocked = blocked, minFailureDuration = 0.seconds) {
                    throw IllegalStateException("simulated failure")
                }
            }
        }
    }

    /**
     * Drives the counter to the limit and returns the block message thrown by the next (blocked)
     * attempt. Assumes the counter starts empty for [key].
     */
    context(server: ServerRuntime)
    private suspend fun Cache.hitLimit(key: String, count: Int, blocked: Duration): String {
        failN(key, count, blocked, count)
        val ex = assertFailsWith<BadRequestException> {
            constrainAttemptRate(key, count = count, blocked = blocked, minFailureDuration = 0.seconds) { /* not reached */ }
        }
        return ex.message
    }

    @Test
    fun `first block matches configured blocked duration`() = runBlocking {
        val clock = MutableClock()
        TestServer.test(settings = {}, clock = { clock }) {
            withClock(clock) {
                val message = execute { TestServer.cache().hitLimit("first-block", count = 3, blocked = 10.minutes) }
                assertTrue(message.contains("10 minutes"), "Expected first block of 10 minutes, got: $message")
            }
        }
    }

    @Test
    fun `repeat offender across block windows gets exponentially longer block`() = runBlocking {
        val clock = MutableClock()
        TestServer.test(settings = {}, clock = { clock }) {
            withClock(clock) {
                val cache = TestServer.cache()
                val key = "popcorn"

                // Round 1: first offense -> base block (level 0).
                val first = execute { cache.hitLimit(key, count = 3, blocked = 10.minutes) }
                assertTrue(first.contains("10 minutes"), "Round 1 should be 10 minutes, got: $first")

                // Let the block window (and attempt counter) lapse, but not the long-lived strike level.
                clock.advance(11.minutes)

                // Round 2: returning attacker gets a fresh batch of attempts, but the remembered
                // strike level doubles the block -> 20 minutes. This is the popcorn defense.
                val second = execute { cache.hitLimit(key, count = 3, blocked = 10.minutes) }
                assertTrue(second.contains("20 minutes"), "Round 2 should be 20 minutes (exponential), got: $second")
            }
        }
    }

    @Test
    fun `successful action resets strike level only if there were recent failed attempts`() = runBlocking {
        val clock = MutableClock()
        TestServer.test(settings = {}, clock = { clock }) {
            withClock(clock) {
                val cache = TestServer.cache()
                val key = "reset"

                // Escalate to level 1.
                assertTrue(execute { cache.hitLimit(key, count = 3, blocked = 10.minutes) }.contains("10 minutes"))
                clock.advance(11.minutes)
                assertTrue(execute { cache.hitLimit(key, count = 3, blocked = 10.minutes) }.contains("20 minutes"))

                // Let the block lapse (attempt counter expires), then succeed.
                // Because failedAttempts == 0 at this point, the level is NOT cleared.
                // This is intentional: we optimize the happy path by skipping cache writes
                // when there are no recent failures to clear.
                clock.advance(21.minutes)
                val ok = execute { cache.constrainAttemptRate(key, count = 3, blocked = 10.minutes, minFailureDuration = 0.seconds) { "success" } }
                assertEquals("success", ok)

                // The strike level persists, so a later offense still faces escalated blocking.
                // This is "unforgiving" but maintains security and keeps the happy path fast.
                clock.advance(1.minutes)
                val stillEscalated = execute { cache.hitLimit(key, count = 3, blocked = 10.minutes) }
                assertTrue(stillEscalated.contains("40 minutes"), "Strike level should persist when success had no recent failures, got: $stillEscalated")
            }
        }
    }

    @Test
    fun `block is capped at maxBlocked`() = runBlocking {
        val clock = MutableClock()
        TestServer.test(settings = {}, clock = { clock }) {
            withClock(clock) {
                val cache = TestServer.cache()
                val key = "cap"
                val count = 1
                val blocked = 10.minutes
                val maxBlocked = 25.minutes

                // First failure fills the single allowed attempt.
                assertFailsWith<IllegalStateException> {
                    execute {
                        cache.constrainAttemptRate(key, count = count, blocked = blocked, maxBlocked = maxBlocked, minFailureDuration = 0.seconds) {
                            throw IllegalStateException("simulated failure")
                        }
                    }
                }

                // Hammer past the limit; the block escalates 10 -> 20 -> capped at 25 (not 40) minutes.
                val messages = (0 until 3).map {
                    assertFailsWith<BadRequestException> {
                        execute { cache.constrainAttemptRate(key, count = count, blocked = blocked, maxBlocked = maxBlocked, minFailureDuration = 0.seconds) { } }
                    }.message
                }
                assertTrue(messages[0].contains("10 minutes"), "First block should be 10 minutes, got: ${messages[0]}")
                assertTrue(messages[1].contains("20 minutes"), "Second block should be 20 minutes, got: ${messages[1]}")
                assertTrue(messages[2].contains("25 minutes"), "Third block should be capped at 25 minutes, got: ${messages[2]}")
            }
        }
    }

    @Test
    fun `attempts made at the same time share the limit`() = runBlocking {
        TestServer.test({}) {
            val ran = AtomicInteger()
            execute {
                coroutineScope {
                    repeat(50) {
                        launch {
                            runCatching {
                                TestServer.cache().constrainAttemptRate("together", count = 5, minFailureDuration = 0.seconds) {
                                    ran.incrementAndGet()
                                    delay(100)
                                    throw IllegalStateException("simulated failure")
                                }
                            }
                        }
                    }
                }
            }
            assertEquals(5, ran.get())
        }
    }

    @Test
    fun `attempts refused because others are running cause no strike`() = runBlocking {
        TestServer.test({}) {
            execute {
                val cache = TestServer.cache()
                val results = coroutineScope {
                    List(30) {
                        async { runCatching { cache.constrainAttemptRate("successes", count = 5) { delay(100) } } }
                    }.awaitAll()
                }
                val refusals = results.mapNotNull { it.exceptionOrNull()?.message }
                assertEquals(25, refusals.size)
                assertTrue(refusals.all { "at the same time" in it }, refusals.toString())
                assertEquals(null, cache.get<Int>("level-successes"))
                assertEquals("ran", cache.constrainAttemptRate("successes", count = 5) { "ran" })
            }
        }
    }

    @Test
    fun `cancelled attempts free their room`() = runBlocking {
        TestServer.test({}) {
            execute {
                val cache = TestServer.cache()
                repeat(10) {
                    withTimeoutOrNull(5) { cache.constrainAttemptRate("cancelled", count = 3) { delay(10_000) } }
                }
                assertEquals("ran", cache.constrainAttemptRate("cancelled", count = 3) { "ran" })
            }
        }
    }

    @Test
    fun `keys that extend another key are independent of it`() = runBlocking {
        val clock = MutableClock()
        TestServer.test(settings = {}, clock = { clock }) {
            withClock(clock) {
                val cache = TestServer.cache()
                execute { cache.hitLimit("name", count = 3, blocked = 10.minutes) }
                clock.advance(11.minutes)
                for (suffix in listOf("level", "start-time", "running"))
                    execute { cache.constrainAttemptRate("name-$suffix", count = 3) { } }
                val second = execute { cache.hitLimit("name", count = 3, blocked = 10.minutes) }
                assertTrue(second.contains("20 minutes"), second)
            }
        }
    }

    @Test
    fun `room held by a crashed server expires while attempts continue`() = runBlocking {
        val clock = MutableClock()
        TestServer.test(settings = {}, clock = { clock }) {
            withClock(clock) {
                val cache = TestServer.cache()
                execute { cache.add("running-crashed", 3, 5.minutes) }
                repeat(4) {
                    clock.advance(1.minutes)
                    assertFailsWith<BadRequestException> { execute { cache.constrainAttemptRate("crashed", count = 3) { } } }
                }
                clock.advance(2.minutes)
                assertEquals("ran", execute { cache.constrainAttemptRate("crashed", count = 3) { "ran" } })
            }
        }
    }

    context(server: ServerRuntime)
    private suspend fun Cache.returnFromAction(key: String): String {
        constrainAttemptRate(key, count = 3, minFailureDuration = 0.seconds) { return "returned" }
    }

    @Test
    fun `returning out of the action frees its room`() = runBlocking {
        TestServer.test({}) {
            repeat(10) {
                assertEquals("returned", execute { TestServer.cache().returnFromAction("return") })
            }
        }
    }
}
