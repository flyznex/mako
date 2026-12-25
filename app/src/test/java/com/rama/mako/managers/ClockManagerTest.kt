package com.rama.mako.managers

import com.google.common.truth.Truth.assertThat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Test

class ClockManagerTest {
    @Test
    fun delayLandsOnNextMinuteBoundary() {
        assertThat(millisUntilNextMinute(0L)).isEqualTo(60_000L)
        assertThat(millisUntilNextMinute(59_999L)).isEqualTo(1L)
        assertThat(millisUntilNextMinute(5 * 60_000L + 1_234L)).isEqualTo(58_766L)
    }

    @Test
    fun formatterCacheFollowsDefaultTimeZoneChanges() {
        val original = TimeZone.getDefault()
        try {
            val cache = FormatterCache()
            val instant = Date(1_700_000_000_000L) // 2023-11-14 22:13:20 UTC

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val inUtc = cache.get("HH:mm", Locale.US).format(instant)

            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            val inTokyo = cache.get("HH:mm", Locale.US).format(instant)

            assertThat(inUtc).isEqualTo("22:13")
            assertThat(inTokyo).isEqualTo("07:13")
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
