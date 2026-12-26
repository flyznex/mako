package com.rama.mako.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrefsDefaultsTest {
    @Test
    fun `new installs collapse groups when returning home`() {
        val prefs = PrefsManager.getInstance(ApplicationProvider.getApplicationContext<Context>())
        prefs.initPrefs(sync = true)
        assertThat(prefs.shouldCollapseGroupsOnHomeFocus()).isTrue()
    }

    @Test
    fun `new installs show the search bar`() {
        val prefs = PrefsManager.getInstance(ApplicationProvider.getApplicationContext<Context>())
        prefs.initPrefs(sync = true)
        assertThat(prefs.isSearchVisible()).isTrue()
    }
}
