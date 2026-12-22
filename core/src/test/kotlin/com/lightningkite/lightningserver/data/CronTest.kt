package com.lightningkite.lightningserver.data

import kotlinx.datetime.*
import kotlin.test.*

class CronTest {
    @Test
    fun testEveryMinute() {
        val pattern = CronPattern(
            minutes = (0..<60),
            hours = listOf(10),
            days = CronDays.All,
            months = listOf(Month.JANUARY)
        )

        // The + operator advances to the next valid time, even if current time matches
        val start = LocalDateTime(2024, 1, 15, 10, 5, 0)
        val next = start + pattern
        // Since the current time already matches the pattern (Jan 15, 10:05),
        // it should stay the same or advance minimally
        assertTrue(next >= start)
        assertEquals(10, next.hour)
        assertEquals(Month.JANUARY, next.month)
    }

    @Test
    fun testHourlyAt30Minutes() {
        val pattern = CronPattern(
            minutes = listOf(30),
            hours = (0..<24),
            days = CronDays.All,
            months = Month.entries
        )

        val start = LocalDateTime(2024, 1, 15, 10, 0)
        val next = start + pattern
        assertEquals(LocalDateTime(2024, 1, 15, 10, 30), next)
    }

    @Test
    fun testDailyAt3AM() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(3),
            days = CronDays.All,
            months = Month.entries
        )

        val start = LocalDateTime(2024, 1, 15, 10, 0)
        val next = start + pattern
        assertEquals(LocalDateTime(2024, 1, 16, 3, 0), next)
    }

    @Test
    fun testSpecificDaysOfMonth() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9),
            days = CronDays.DaysOfMonth(1, 15),
            months = Month.entries
        )

        val start = LocalDateTime(2024, 1, 10, 10, 0)
        val next = start + pattern
        assertEquals(LocalDateTime(2024, 1, 15, 9, 0), next)
    }

    @Test
    fun testWeekdays() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9),
            days = CronDays.DaysOfWeek(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
            months = Month.entries
        )

        // January 15, 2024 is a Monday
        val start = LocalDateTime(2024, 1, 15, 10, 0)
        val next = start + pattern
        // Should go to Friday January 19
        assertEquals(LocalDateTime(2024, 1, 19, 9, 0), next)
    }

    @Test
    fun testCrossMonthBoundary() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9),
            days = CronDays.All,
            months = listOf(Month.FEBRUARY)
        )

        val start = LocalDateTime(2024, 1, 31, 10, 0)
        val next = start + pattern
        assertEquals(LocalDateTime(2024, 2, 1, 9, 0), next)
    }

    @Test
    fun testCrossYearBoundary() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(0),
            days = CronDays.All,
            months = listOf(Month.JANUARY)
        )

        val start = LocalDateTime(2024, 12, 31, 23, 0)
        val next = start + pattern
        assertEquals(LocalDateTime(2025, 1, 1, 0, 0), next)
    }

    @Test
    fun testValidationNoMinutes() {
        assertFailsWith<IllegalArgumentException> {
            CronPattern(
                minutes = emptyList(),
                hours = listOf(0),
                days = CronDays.All,
                months = Month.entries
            )
        }
    }

    @Test
    fun testValidationNoHours() {
        assertFailsWith<IllegalArgumentException> {
            CronPattern(
                minutes = listOf(0),
                hours = emptyList(),
                days = CronDays.All,
                months = Month.entries
            )
        }
    }

    @Test
    fun testValidationNoDays() {
        assertFailsWith<IllegalArgumentException> {
            CronPattern(
                minutes = listOf(0),
                hours = listOf(0),
                days = CronDays.DaysOfMonth(emptyList()),
                months = Month.entries
            )
        }
    }

    @Test
    fun testToString() {
        val pattern = CronPattern(
            minutes = listOf(0, 30),
            hours = listOf(9),
            days = CronDays.DaysOfWeek(DayOfWeek.MONDAY),
            months = listOf(Month.JANUARY)
        )
        val str = pattern.toString()
        // Format: minute hour day-of-month month day-of-week
        // Should have 5 space-separated fields
        assertEquals(5, str.split(' ').size)
    }

    @Test
    fun testToStringWritesConsecutiveValuesAsRanges() {
        val pattern = CronPattern(
            minutes = listOf(0, 1, 2, 5, 58, 59),
            hours = listOf(9),
            months = listOf(Month.JANUARY, Month.FEBRUARY, Month.MARCH, Month.DECEMBER),
        )
        assertEquals("0-2,5,58-59 9 * 1-3,12 ?", pattern.toString())
    }

    @Test
    fun testDayOfWeekRange() {
        val range = DayOfWeek.MONDAY..DayOfWeek.FRIDAY
        val list = range.toList()
        assertEquals(5, list.size)
        assertEquals(DayOfWeek.MONDAY, list.first())
        assertEquals(DayOfWeek.FRIDAY, list.last())
    }

    @Test
    fun testMultipleHoursInDay() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9, 17),  // 9 AM and 5 PM
            days = CronDays.All,
            months = Month.entries
        )

        val start = LocalDateTime(2024, 1, 15, 10, 0)
        val next = start + pattern
        assertEquals(LocalDateTime(2024, 1, 15, 17, 0), next)
    }

    // ========== Additional validation tests (by Claude) ==========

    @Test
    fun `testValidationNoMonths`() {
        // by Claude
        assertFailsWith<IllegalArgumentException> {
            CronPattern(
                minutes = listOf(0),
                hours = listOf(0),
                days = CronDays.All,
                months = emptyList()
            )
        }
    }

    @Test
    fun `testValidationNoDaysOfWeek`() {
        // by Claude
        assertFailsWith<IllegalArgumentException> {
            CronPattern(
                minutes = listOf(0),
                hours = listOf(0),
                days = CronDays.DaysOfWeek(emptyList<DayOfWeek>()),
                months = Month.entries
            )
        }
    }

    @Test
    fun `testCronDayOfMonthToString`() {
        // by Claude
        val day = CronDayOfMonth.Day(15)
        assertEquals("15", day.toString())
    }

    @Test
    fun `testCronDayOfWeekToString`() {
        // by Claude
        // Quartz / EventBridge numbering: Sunday = 1 ... Saturday = 7.
        assertEquals("1", CronDayOfWeek(DayOfWeek.SUNDAY).toString())
        assertEquals("2", CronDayOfWeek(DayOfWeek.MONDAY).toString())
        assertEquals("7", CronDayOfWeek(DayOfWeek.SATURDAY).toString())
        assertEquals("6L", CronDayOfWeek(DayOfWeek.FRIDAY, last = true).toString())
        assertEquals("2#2", CronDayOfWeek(DayOfWeek.MONDAY, recurrence = 2).toString())
    }

    @Test
    fun weekdaysPatternInEventBridgeSyntax() {
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9),
            days = CronDays.DaysOfWeek(DayOfWeek.MONDAY..DayOfWeek.FRIDAY),
        )
        assertEquals("0 9 ? * 2,3,4,5,6", pattern.toString())
    }

    @Test
    fun `testDaysOfMonthFromIntRange`() {
        // by Claude
        val days = CronDays.DaysOfMonth(listOf(1, 15, 28))
        assertEquals(3, days.days.size)
    }

    @Test
    fun `testFebruaryBoundary`() {
        // by Claude - test for day 31 in pattern when Feb only has 28/29 days
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9),
            days = CronDays.DaysOfMonth(31),
            months = Month.entries
        )

        // Start in February, which doesn't have 31 days
        val start = LocalDateTime(2024, 2, 1, 10, 0)
        val next = start + pattern
        // Should advance to March 31
        assertEquals(LocalDateTime(2024, 3, 31, 9, 0), next)
    }

    @Test
    fun `testWeekdayPatternWrapToNextWeek`() {
        // by Claude - test weekday wrapping to next week
        val pattern = CronPattern(
            minutes = listOf(0),
            hours = listOf(9),
            days = CronDays.DaysOfWeek(DayOfWeek.MONDAY),
            months = Month.entries
        )

        // January 17, 2024 is a Wednesday
        val start = LocalDateTime(2024, 1, 17, 10, 0)
        val next = start + pattern
        // Should go to next Monday, January 22
        assertEquals(LocalDateTime(2024, 1, 22, 9, 0), next)
    }

    // ========== W17: advanced day-of-month / day-of-week modifiers ==========

    @Test
    fun testLastDayOfMonth() {
        val pattern = CronPattern(
            minutes = listOf(0), hours = listOf(9),
            days = CronDays.DaysOfMonth(setOf(CronDayOfMonth.Last)),
            months = Month.entries,
        )
        // January has 31 days
        assertEquals(LocalDateTime(2024, 1, 31, 9, 0), LocalDateTime(2024, 1, 10, 10, 0) + pattern)
        // February 2024 is a leap year -> 29 days
        assertEquals(LocalDateTime(2024, 2, 29, 9, 0), LocalDateTime(2024, 2, 10, 10, 0) + pattern)
    }

    @Test
    fun testNearestWeekday() {
        fun pattern(day: Int) = CronPattern(
            minutes = listOf(0), hours = listOf(9),
            days = CronDays.DaysOfMonth(setOf(CronDayOfMonth.NearestWeekday(day))),
            months = Month.entries,
        )
        // Jan 13 2024 is a Saturday -> nearest weekday is Friday the 12th
        assertEquals(LocalDateTime(2024, 1, 12, 9, 0), LocalDateTime(2024, 1, 1, 0, 0) + pattern(13))
        // Jan 14 2024 is a Sunday -> nearest weekday is Monday the 15th
        assertEquals(LocalDateTime(2024, 1, 15, 9, 0), LocalDateTime(2024, 1, 1, 0, 0) + pattern(14))
        // Jun 1 2024 is a Saturday, and there's no preceding weekday in June -> Monday the 3rd
        assertEquals(LocalDateTime(2024, 6, 3, 9, 0), LocalDateTime(2024, 6, 1, 0, 0) + pattern(1))
    }

    @Test
    fun testLastWeekdayOfMonth() {
        val pattern = CronPattern(
            minutes = listOf(0), hours = listOf(9),
            days = CronDays.DaysOfWeek(setOf(CronDayOfWeek(DayOfWeek.FRIDAY, last = true))),
            months = Month.entries,
        )
        // Fridays in Jan 2024: 5, 12, 19, 26 -> last is the 26th
        assertEquals(LocalDateTime(2024, 1, 26, 9, 0), LocalDateTime(2024, 1, 1, 0, 0) + pattern)
    }

    @Test
    fun testNthWeekdayOfMonth() {
        val pattern = CronPattern(
            minutes = listOf(0), hours = listOf(9),
            days = CronDays.DaysOfWeek(setOf(CronDayOfWeek(DayOfWeek.MONDAY, recurrence = 2))),
            months = Month.entries,
        )
        // Mondays in Jan 2024: 1, 8, 15, 22, 29 -> the 2nd is the 8th
        assertEquals(LocalDateTime(2024, 1, 8, 9, 0), LocalDateTime(2024, 1, 1, 0, 0) + pattern)
    }

    @Test
    fun testDayOfMonthValidation() {
        assertFailsWith<IllegalArgumentException> { CronDayOfMonth.Day(0) }
        assertFailsWith<IllegalArgumentException> { CronDayOfMonth.Day(32) }
        assertFailsWith<IllegalArgumentException> { CronDayOfWeek(DayOfWeek.MONDAY, last = true, recurrence = 1) }
    }

    @Test
    fun testSkippingMonthsStartsAtTheFirstTimeOfTheDay() {
        val everyMinuteInJanuary = CronPattern(months = listOf(Month.JANUARY))
        assertEquals(LocalDateTime(2025, 1, 1, 0, 0), LocalDateTime(2024, 7, 15, 10, 20) + everyMinuteInJanuary)

        val twiceADayInJanuary = CronPattern(minutes = listOf(0), hours = listOf(3, 10), months = listOf(Month.JANUARY))
        assertEquals(LocalDateTime(2025, 1, 1, 3, 0), LocalDateTime(2024, 7, 15, 9, 0) + twiceADayInJanuary)
    }
}
