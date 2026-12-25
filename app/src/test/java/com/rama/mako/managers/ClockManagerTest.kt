package com.rama.mako.managers

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ClockManagerTest {
    @Test
    fun delayLandsOnNextMinuteBoundary() {
        assertThat(millisUntilNextMinute(0L)).isEqualTo(60_000L)
        assertThat(millisUntilNextMinute(59_999L)).isEqualTo(1L)
        assertThat(millisUntilNextMinute(5 * 60_000L + 1_234L)).isEqualTo(58_766L)
    }
}
