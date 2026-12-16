// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.ComponentName
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherTest {
    @Test
    fun iconAndOldProbeShortcutOpenTheSameHomeScreen() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = app.packageManager
        val main = MainActivity::class.java.name
        val intent =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(app.packageName)
        val entries = pm.queryIntentActivities(intent, 0)
        assertEquals(listOf(main), entries.map { it.activityInfo.name })
        val old = ComponentName(app.packageName, "io.tingcue.lite.ProbeActivity")
        assertEquals(main, pm.getActivityInfo(old, 0).targetActivity)
    }
}
