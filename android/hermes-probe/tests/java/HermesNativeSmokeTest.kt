// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run alone in a fresh interpreter so the upstream import-time home is the disposable one. */
class HermesNativeSmokeTest {
    @Test
    fun fiveNativeApisWithAnOfflineModel() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nativeSmoke") == "1")
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val root = File(app.cacheDir, "qa-" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val driver = File(root, "fixture.py")
            ins.context.assets.open("native_smoke.py").use { src ->
                driver.outputStream().use { src.copyTo(it) }
            }
            val runtime = app.runtime(root)
            val result =
                Python.getInstance()
                    .getModule("runpy")
                    .callAttr("run_path", driver.absolutePath)
                    .callAttr("get", "exercise")
                    .call(runtime.absolutePath, root.absolutePath)
            assertEquals(
                "MemoryStore,SessionDB,session_search,skill_manage,background_review",
                result.toString(),
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
