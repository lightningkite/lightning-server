package com.lightningkite.lightningserver.engine.local

import com.lightningkite.lightningserver.data.CronPattern
import com.lightningkite.lightningserver.definition.ScheduledTask
import com.lightningkite.lightningserver.definition.ServerDefinition
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.services.SettingContext
import com.lightningkite.services.cache.Cache
import com.lightningkite.services.cache.MapCache
import com.lightningkite.services.cache.get
import com.lightningkite.services.cache.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.serialization.KSerializer
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ScheduleCoordinationTest {

    class HourlyServer : ServerBuilder() {
        val runs = AtomicInteger(0)
        val hourly = path.path("hourly") bind ScheduledTask(frequency = 1.hours) { runs.incrementAndGet() }
    }

    class TestEngine(
        server: ServerDefinition,
        override val clock: Clock = Clock.System,
        engineCache: (SettingContext) -> Cache = { MapCache("test", it) },
    ) : LocalEngine(server) {
        override val scope: CoroutineScope = CoroutineScope(Job())

        init {
            settings.run {
                com.lightningkite.lightningserver.engine.local.engineCache setStatic engineCache(this@TestEngine)
                readyUsingDefaults()
            }
        }

        val nextRunKey = "${this.server.schedules.keys.single()}-nextRun"
        fun startSchedulesForTest() = startSchedules()
        fun shutdownForTest() = gracefulShutdown(1.seconds) {}
    }

    private fun waitUntil(timeout: Duration = 5.seconds, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeout.inWholeMilliseconds
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /** Reaches the lock only after the other instance has finished a short tick and released it. */
    private class SlowToLockCache(private val basis: Cache) : Cache by basis {
        override suspend fun <T> setIfNotExists(key: String, value: T, serializer: KSerializer<T>, timeToLive: Duration?): Boolean {
            delay(300.milliseconds)
            return basis.setIfNotExists(key, value, serializer, timeToLive)
        }
    }

    @Test
    fun instances_sharing_a_cache_run_a_short_tick_once() {
        val server = HourlyServer()
        lateinit var shared: Cache
        val first = TestEngine(server.build()) { context -> MapCache("test", context).also { shared = it } }
        val second = TestEngine(server.build()) { SlowToLockCache(shared) }
        runBlocking { first.cache.set<Long>(first.nextRunKey, System.currentTimeMillis() + 300) }

        first.startSchedulesForTest()
        second.startSchedulesForTest()
        try {
            assertTrue(waitUntil { server.runs.get() > 0 }, "the tick never ran")
            Thread.sleep(1_500)
            assertEquals(1, server.runs.get(), "one tick must run on one instance only")
        } finally {
            first.shutdownForTest()
            second.shutdownForTest()
        }
    }

    /** Fails the first read. */
    private class FirstReadFailsCache(private val basis: Cache) : Cache by basis {
        private val failed = AtomicBoolean(false)

        override suspend fun <T> get(key: String, serializer: KSerializer<T>): T? {
            if (failed.compareAndSet(false, true)) throw IOException("cache unreachable")
            return basis.get(key, serializer)
        }
    }

    @Test
    fun schedule_survives_the_cache_being_briefly_unreachable() {
        val server = HourlyServer()
        val engine = TestEngine(server.build()) { context -> FirstReadFailsCache(MapCache("test", context)) }
        runBlocking { engine.cache.set<Long>(engine.nextRunKey, 0L) }

        engine.startSchedulesForTest()
        try {
            assertTrue(waitUntil(15.seconds) { server.runs.get() > 0 }, "a failed cache read must not end the schedule")
        } finally {
            engine.shutdownForTest()
        }
    }

    @Test
    fun cron_does_not_rerun_continuously_in_the_repeated_hour() {
        class FiveMinuteServer : ServerBuilder() {
            val runs = AtomicInteger(0)
            val cron = path.path("cron") bind ScheduledTask(
                cron = CronPattern(minutes = (0..<60 step 5)),
                timeZone = TimeZone.of("America/Denver"),
            ) { runs.incrementAndGet() }
        }

        val server = FiveMinuteServer()
        // 2026-11-01 01:12 for the second time: the clocks went back at 08:00 UTC.
        val start = Instant.parse("2026-11-01T08:12:00Z")
        val began = Clock.System.now()
        val clock = object : Clock {
            override fun now(): Instant = start + (Clock.System.now() - began)
        }
        val engine = TestEngine(server.build(), clock = clock)

        engine.startSchedulesForTest()
        try {
            Thread.sleep(500)
            assertEquals(0, server.runs.get(), "every time from 01:00 to 02:00 already had its run the first time around")
            assertEquals(
                Instant.parse("2026-11-01T09:00:00Z"),
                Instant.fromEpochMilliseconds(runBlocking { engine.cache.get<Long>(engine.nextRunKey)!! })
            )
        } finally {
            engine.shutdownForTest()
        }
    }
}
