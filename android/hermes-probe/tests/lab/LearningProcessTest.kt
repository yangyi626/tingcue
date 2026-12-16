// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LearningProcessTest {
    @Test
    fun separateInterpretersReopenOneScopeWithoutCrossingIntoAnother() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val app = ins.targetContext.applicationContext as HermesApplication
        val port = app.learningPort
        val files = LearningFiles(app)
        val profile = UUID.randomUUID().toString()
        val scope = learningKey("one")
        val other = learningKey("two")
        val token = UUID.randomUUID().toString()
        val request = obj("token" to token)
        val pids = mutableSetOf<Int>()
        try {
            val published =
                port.execute(
                    profile,
                    scope,
                    "publish",
                    obj(
                        "token" to token,
                        "preferences" to jsonList(listOf("QA first give the conclusion")),
                    ),
                    { true },
                )
            val reopened = port.execute(profile, scope, "search", request, { true })
            val second = port.execute(profile, other, "publish", request, { true })
            assertEquals(published.getString("memory"), reopened.getString("memory"))
            assertNotEquals(published.getString("memory"), second.getString("memory"))
            for (row in listOf(published, reopened, second)) pids.add(row.getInt("pid"))
            assertEquals(3, pids.size)
            assertFalse(android.os.Process.myPid() in pids)
            assertTrue(
                runCatching { port.execute(profile, scope, "publish", request, { false }) }
                    .isFailure
            )
            val tooLarge = UUID.randomUUID().toString()
            assertTrue(
                runCatching {
                        port.execute(
                            profile,
                            scope,
                            "publish",
                            obj(
                                "token" to tooLarge,
                                "preferences" to jsonList(listOf("x".repeat(1400))),
                            ),
                            { true },
                        )
                    }
                    .isFailure
            )
            assertFalse(files.locate(profile, scope, tooLarge).exists())
            assertEquals(
                reopened.getString("memory"),
                port.execute(profile, scope, "search", request, { true }).getString("memory"),
            )
            files.erase(profile, scope)
            assertFalse(files.locate(profile, scope, token).exists())
            assertTrue(files.locate(profile, other, token).isDirectory)
        } finally {
            files.erase(profile, scope)
            files.erase(profile, other)
        }
    }
}
