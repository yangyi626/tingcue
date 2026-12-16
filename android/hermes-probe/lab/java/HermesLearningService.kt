// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import com.chaquo.python.Python
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Function
import org.json.JSONObject

/** One dedicated interpreter lifetime per job. Hermes caches paths at module import time. */
class HermesLearningService : Service() {
    private val busy = AtomicBoolean()
    private val api =
        object : ILearningWorker.Stub() {
            override fun execute(
                profile: String,
                scope: String,
                operation: String,
                payload: String,
                broker: ILearningBroker,
            ) {
                if (Binder.getCallingUid() != Process.myUid() || !busy.compareAndSet(false, true))
                    return
                val response =
                    runCatching {
                            require(payload.length <= 65536)
                            val app = application as HermesApplication
                            check(app.learningPort != null)
                            val json = JSONObject(payload)
                            val files = LearningFiles(app)
                            fun call(home: File): String {
                                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                                val root = app.runtime(File(noBackupFilesDir, "hermes-engine"))
                                val relay =
                                    Function<String, String> { body ->
                                        require(operation == "review" && body.length <= 65536)
                                        broker.exchange(body)
                                    }
                                val out =
                                    Python.getInstance()
                                        .getModule("tc_learning")
                                        .callAttr(
                                            "run",
                                            root.absolutePath,
                                            home.absolutePath,
                                            operation,
                                            payload,
                                            relay,
                                        )
                                        .toString()
                                require(out.length <= 65536)
                                return JSONObject(out).put("pid", Process.myPid()).toString()
                            }
                            when (operation) {
                                "publish" ->
                                    files.stage(profile, scope, json.getString("token"), ::call)
                                "search" ->
                                    call(
                                        files.locate(profile, scope, json.getString("token")).also {
                                            check(it.isDirectory)
                                        }
                                    )
                                "review" -> files.temporary(profile, scope, ::call)
                                else -> error("UNSUPPORTED")
                            }
                        }
                        .getOrElse { obj("error" to "UNAVAILABLE").toString() }
                runCatching { broker.complete(response) }
            }
        }

    override fun onBind(intent: Intent): IBinder = api

    override fun onUnbind(intent: Intent): Boolean {
        // Do not leave Python holding stale profiles, log handlers or a model transport.
        // A remote worker has a distinct PID even on API 26.
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            check(android.app.Application.getProcessName() == packageName + ":learning")
        } else {
            check(
                File("/proc/self/cmdline").readText().substringBefore('\u0000') ==
                    packageName + ":learning"
            )
        }
        Process.killProcess(Process.myPid())
        return false
    }
}
