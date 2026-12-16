// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File

class HermesApplication : TingCue() {
    override val hasHermes = true
    override val deliveryLab = false

    override fun analyzeDelivery(payload: String, authorize: () -> Boolean) =
        runDelivery(payload, filesDir, authorize, keys::read)

    internal fun runDelivery(
        payload: String,
        base: File,
        authorize: () -> Boolean,
        credential: () -> String,
    ): String =
        synchronized(Python::class.java) {
            require(payload.length <= 1024)
            val files = runtime(base)
            val result =
                Python.getInstance()
                    .getModule("style")
                    .callAttr(
                        "extract",
                        files.absolutePath,
                        base.absolutePath,
                        credential(),
                        payload,
                        "",
                        java.util.function.BooleanSupplier { authorize() },
                        true,
                    )
                    .toString()
            check(result != "UNAVAILABLE") { "styleUnavailable" }
            result
        }

    override fun suggestStyle(sample: String, lang: String): String =
        runStyle(sample, lang, filesDir, credential = keys::read)

    override fun queuedStyle(sample: String, lang: String, authorize: () -> Boolean): String =
        runStyle(sample, lang, filesDir, authorize, keys::read)

    // The application process is replaced when its APK changes. Only cache
    // the path to its immutable runtime, never an agent, profile or API key.
    private var installed: File? = null

    internal fun runtime(base: File, learning: Boolean = false): File =
        synchronized(Python::class.java) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(this))
            val cached = installed
            if (
                !learning &&
                    cached != null &&
                    cached.parentFile == base &&
                    File(cached, "upstream/run_agent.py").isFile &&
                    File(cached, "deps").isDirectory
            )
                return@synchronized cached
            // The disposable process can be killed during any instruction. It reads the signed
            // APK on a cold install only. Never leave a per-job archive in the shared cache.
            val zip =
                if (learning) null else File.createTempFile("hermes-runtime-", ".zip", cacheDir)
            try {
                if (zip != null) {
                    assets.open("hermes-runtime.zip").use { input ->
                        zip.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val path =
                    Python.getInstance()
                        .getModule(if (learning) "tc_engine" else "style")
                        .callAttr(
                            "prepare",
                            zip?.absolutePath ?: applicationInfo.sourceDir,
                            base.absolutePath,
                        )
                        .toString()
                File(path).also { dir ->
                    check(
                        dir.parentFile == base &&
                            File(dir, "upstream/run_agent.py").isFile &&
                            File(dir, "deps").isDirectory
                    ) {
                        "styleUnavailable"
                    }
                    installed = dir
                }
            } finally {
                zip?.delete()
            }
        }

    internal fun runStyle(
        sample: String,
        lang: String,
        base: File,
        authorize: () -> Boolean = { true },
        credential: () -> String,
    ): String =
        synchronized(Python::class.java) {
            val files = runtime(base)
            val value =
                Python.getInstance()
                    .getModule("style")
                    .callAttr(
                        "extract",
                        files.absolutePath,
                        base.absolutePath,
                        credential(),
                        sample.take(1800),
                        lang,
                        java.util.function.BooleanSupplier { authorize() },
                    )
                    .toString()
            require(
                value !in setOf("NONE", "UNAVAILABLE") &&
                    value.isNotBlank() &&
                    value.length <= 180 &&
                    !Regex("""[\r\n\d]|https?://|sk-""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(value)
            ) {
                "styleUnavailable"
            }
            value
        }
}
