package io.tingcue.lite

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONArray

class ProbeActivity : Activity() {
    companion object {
        private val executor = Executors.newSingleThreadExecutor()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 20)
        }
        val result = TextView(this).apply {
            text = "正在运行 Hermes 端侧自测…"
            textSize = 16f
        }
        column.addView(Button(this).apply {
            text = "打开 TingCue"
            setOnClickListener { startActivity(Intent(this@ProbeActivity, MainActivity::class.java)) }
        })
        column.addView(result)
        setContentView(ScrollView(this).apply { addView(column) })

        executor.execute {
            val report = try {
                runProbe()
            } catch (e: Exception) {
                "Runtime FAIL: ${e.javaClass.simpleName}: ${e.message}"
            }
            File(filesDir, "probe-report.txt").writeText(report)
            android.util.Log.i("TingCueHermesProbe", report)
            runOnUiThread { if (!isDestroyed) result.text = report }
        }
    }

    private fun runProbe(): String {
        if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
        val zip = File(cacheDir, "hermes-runtime.zip")
        assets.open(zip.name).use { input ->
            zip.outputStream().use { output -> input.copyTo(output) }
        }
        val probe = Python.getInstance().getModule("probe")
        val rows = JSONArray(probe.callAttr("run", zip.absolutePath, filesDir.absolutePath).toString())
        return (0 until rows.length()).joinToString("\n\n") { i ->
            val row = rows.getJSONArray(i)
            "${row.getString(0)} · ${row.getString(1)}\n${row.getString(2)}"
        }
    }
}
