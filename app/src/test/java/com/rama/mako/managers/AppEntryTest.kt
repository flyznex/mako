package com.rama.mako.managers

import android.os.Process
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppEntryTest {

    private var loads = 0

    private val entry = AppsProvider.ActivityEntry(
        packageName = "com.example.app",
        label = lazy { loads++; "Example" },
        userHandle = Process.myUserHandle(),
        activityInfo = mockk(relaxed = true),
        profileInitial = null
    )

    @Test
    fun `label is loaded once, when first read`() {
        assertThat(loads).isEqualTo(0)
        assertThat(entry.label).isEqualTo("Example")
        assertThat(entry.displayLabel).isEqualTo("Example")
        assertThat(loads).isEqualTo(1)
    }

    @Test
    fun `key matches the key used in preferences`() {
        assertThat(entry.key).isEqualTo(PrefsManager.FileKeys.appKey(entry))
        assertThat(loads).isEqualTo(0)
    }
}
