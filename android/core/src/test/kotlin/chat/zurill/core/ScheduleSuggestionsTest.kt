package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.ZonedDateTime

class ScheduleSuggestionsTest {
    @Test fun `today drops out at the five minute boundary and Monday is only extra on Friday and Saturday`() {
        val friday = ZonedDateTime.parse("2023-12-29T08:54:59+05:45[Asia/Kathmandu]")
        val times = scheduleSuggestions(friday)
        assertEquals(SchedulePreset.entries.toList(), times.keys.toList())
        assertEquals(listOf("2023-12-29T09:00", "2023-12-29T16:00", "2023-12-30T09:00", "2023-12-30T16:00", "2024-01-01T09:00"),
            times.values.map { it.toLocalDateTime().toString() })
        assertFalse(SchedulePreset.ThisMorning in scheduleSuggestions(friday.plusSeconds(1)))
        assertFalse(SchedulePreset.ThisAfternoon in scheduleSuggestions(friday.plusHours(7).plusSeconds(1)))
        assertEquals(times[SchedulePreset.MondayMorning], scheduleSuggestions(friday.plusDays(1))[SchedulePreset.MondayMorning])
        val sunday = friday.plusDays(2).withHour(23)
        val late = scheduleSuggestions(sunday)
        assertEquals(listOf(SchedulePreset.TomorrowMorning, SchedulePreset.TomorrowAfternoon), late.keys.toList())
        assertEquals(times[SchedulePreset.MondayMorning], late[SchedulePreset.TomorrowMorning])
    }

    @Test fun `tomorrow uses the next local date across both daylight saving transitions`() {
        for ((start, hours) in listOf("2025-03-29T09:00+01:00[Europe/Madrid]" to 23L, "2025-10-25T09:00+02:00[Europe/Madrid]" to 25L)) {
            val now = ZonedDateTime.parse(start)
            val times = scheduleSuggestions(now)
            val morning = times.getValue(SchedulePreset.TomorrowMorning)
            assertEquals(now.toLocalDateTime().plusDays(1), morning.toLocalDateTime())
            assertEquals(Duration.ofHours(hours), Duration.between(now, morning))
            assertEquals(morning.plusHours(7), times[SchedulePreset.TomorrowAfternoon])
            assertTrue(times.values.all { it.isAfter(now) })
        }
    }

    @Test fun `a skipped calendar date is never offered as tomorrow`() {
        val beforeSkip = ZonedDateTime.parse("2011-12-29T12:00-10:00[Pacific/Apia]")
        assertEquals(setOf(SchedulePreset.ThisAfternoon), scheduleSuggestions(beforeSkip).keys)
    }
}
