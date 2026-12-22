// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** A synchronous interface for the dedicated idle worker only. No database lock across IPC. */
internal class HermesLearningPort(private val app: Context) : LearningPort {
    @Synchronized
    override fun execute(
        profile: String,
        scope: String,
        operation: String,
        payload: JSONObject,
        current: () -> Boolean,
        exchange: (String) -> String,
    ): JSONObject {
        check(Looper.myLooper() != Looper.getMainLooper() && current()) { "BUSY" }
        val answer = AtomicReference<String?>()
        val done = CountDownLatch(1)
        val dead = CountDownLatch(1)
        val attached = AtomicBoolean()
        val open = AtomicBoolean(true)
        val until = SystemClock.elapsedRealtime() + 45000
        fun valid() = open.get() && SystemClock.elapsedRealtime() < until && current()
        val broker =
            object : ILearningBroker.Stub() {
                override fun exchange(request: String): String {
                    if (operation != "review" || request.length > 65536 || !valid()) return ""
                    return runCatching {
                            exchange
                                .invoke(request)
                                .takeIf { it.length <= 65536 && valid() }
                                .orEmpty()
                        }
                        .getOrDefault("")
                }

                override fun complete(result: String) {
                    if (open.get() && result.length <= 65536) answer.compareAndSet(null, result)
                    done.countDown()
                }
            }
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, worker: IBinder) {
                    if (!open.get() || !attached.compareAndSet(false, true)) return
                    runCatching {
                            worker.linkToDeath(
                                {
                                    dead.countDown()
                                    done.countDown()
                                },
                                0,
                            )
                            ILearningWorker.Stub.asInterface(worker)
                                .execute(profile, scope, operation, payload.toString(), broker)
                        }
                        .onFailure { done.countDown() }
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    done.countDown()
                }

                override fun onBindingDied(name: ComponentName) {
                    done.countDown()
                }

                override fun onNullBinding(name: ComponentName) {
                    done.countDown()
                }
            }
        val intent = Intent(app, HermesLearningService::class.java)
        check(app.bindService(intent, connection, Context.BIND_AUTO_CREATE)) { "UNAVAILABLE" }
        try {
            while (!done.await(50, TimeUnit.MILLISECONDS)) check(valid()) { "CANCELLED" }
            check(valid()) { "CANCELLED" }
            val json = JSONObject(answer.get() ?: error("UNAVAILABLE"))
            check(!json.has("error")) { "UNAVAILABLE" }
            return json
        } finally {
            open.set(false)
            app.unbindService(connection)
            if (attached.get()) dead.await(LEARNING_WORKER_EXIT_MS, TimeUnit.MILLISECONDS)
            if (operation == "review") LearningFiles(app).clearTemporary(profile, scope)
        }
    }
}
