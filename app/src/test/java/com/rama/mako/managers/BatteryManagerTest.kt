package com.rama.mako.managers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BatteryManagerTest {
    @Test
    fun registerAndUnregisterAreIdempotent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = BatteryManager(context) { }
        manager.register()
        manager.register()
        manager.unregister()
        manager.unregister()
        manager.unregister()
    }
}
