// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.os.Build
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeRuntimeTest {
    @Test
    fun damagedCodeIsRebuiltWithoutFollowingLinksOrLosingAuthorizedMemory() {
        val app =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as HermesApplication
        assumeTrue(InstrumentationRegistry.getArguments().getString("isolatedRuntime") == "1")
        check(Build.HARDWARE in listOf("ranchu", "goldfish") && !app.keys.configured())
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        val profile = UUID.randomUUID().toString()
        val scope = learningKey("runtime")
        val token = UUID.randomUUID().toString()
        val files = LearningFiles(app)
        val outside = File.createTempFile("runtime-boundary", ".txt", app.cacheDir)
        try {
            val saved =
                app.learningPort.execute(
                    profile,
                    scope,
                    "publish",
                    obj("token" to token, "preferences" to jsonList(listOf("QA example"))),
                    { true },
                )
            val root = File(app.noBackupFilesDir, "hermes-engine")
            val runtime = root.listFiles()!!.single { it.name.startsWith("runtime-") }
            val source = File(runtime, "upstream/run_agent.py")
            val expected = source.readBytes()
            val data = "synthetic only"
            outside.writeText(data)
            val link = File(runtime, "deps/qa-extra")
            Files.createSymbolicLink(link.toPath(), outside.toPath())
            val partial = File(root, ".install-qa")
            check(partial.mkdir())
            File(partial, "incomplete").writeText(data)
            fun reopen() {
                val result =
                    app.learningPort.execute(
                        profile,
                        scope,
                        "search",
                        obj("token" to token),
                        { true },
                    )
                assertEquals(saved.getString("memory"), result.getString("memory"))
                assertFalse(Files.isSymbolicLink(link.toPath()))
                assertEquals(data, outside.readText())
                assertArrayEquals(expected, source.readBytes())
                assertFalse(partial.exists())
            }
            reopen()
            source.writeBytes(
                expected.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            )
            val caches = {
                app.cacheDir.listFiles()!!.filter { it.name.startsWith("hermes-runtime-") }.toSet()
            }
            val prior = caches()
            var interrupted = false
            val cancelled = runCatching {
                app.learningPort.execute(
                    profile,
                    scope,
                    "search",
                    obj("token" to token),
                    {
                        if (root.listFiles()?.any { it.name.startsWith(".install-") } == true)
                            interrupted = true
                        !interrupted
                    },
                )
            }
            assertTrue(interrupted && cancelled.isFailure)
            assertEquals(prior, caches())
            reopen()
            assertEquals(prior, caches())
            assertFalse(root.listFiles()!!.any { it.name.startsWith(".install-") })
            assertFalse(runtime.walkTopDown().any { it.extension == "pyc" })
        } finally {
            files.erase(profile, scope)
            outside.delete()
        }
    }
}
