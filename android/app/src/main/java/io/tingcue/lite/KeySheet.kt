package io.tingcue.lite

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** Keep credentials in a secure native window and outside the WebView. */
internal fun Activity.showKeySheet(
    en: Boolean,
    configured: Boolean,
    bean: Boolean = false,
    save: (String) -> Unit,
) {
    fun text(zh: String, english: String) = if (en) english else zh
    fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
    fun surface(hex: String, r: Int = 14) =
        GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(r).toFloat()
        }
    val dialog = Dialog(this)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val window = checkNotNull(dialog.window)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    window.setGravity(Gravity.BOTTOM)
    window.setDimAmount(.4f)
    window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    val panel =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(18))
            background = surface("#ffffff", 24)
        }
    val title =
        TextView(this).apply {
            textSize = 21f
            setTextColor(Color.parseColor("#132140"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
    val detail =
        TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#586985"))
            setPadding(0, dp(10), 0, dp(16))
        }
    val input =
        EditText(this).apply {
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = if (bean) text("32 位配对码", "32 hex digits") else "DeepSeek API Key"
            textSize = 16f
            background = surface("#f3f6fd").apply { setStroke(dp(1), Color.parseColor("#c3d5ff")) }
            setTextColor(Color.parseColor("#132140"))
            setHintTextColor(Color.parseColor("#687996"))
            setPadding(dp(14), dp(15), dp(14), dp(15))
        }
    fun button(label: String, fg: String, bg: String) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            stateListAnimator = null
            minHeight = dp(50)
            minimumWidth = 0
            setTextColor(Color.parseColor(fg))
            background = surface(bg)
        }
    val actions = LinearLayout(this).apply { setPadding(0, dp(18), 0, 0) }
    val cancel = button(text("取消", "Cancel"), "#344666", "#eff3fa")
    val done = button("", "#ffffff", "#2858ee")
    val remove =
        button(
            if (bean) text("解除配对", "Forget device") else text("移除密钥", "Remove key"),
            "#c5304c",
            "#ffffff",
        )
    val lp = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
    actions.addView(cancel, lp)
    actions.addView(
        done,
        LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.3f).apply { marginStart = dp(12) },
    )
    listOf(title, detail, input, actions, remove).forEach {
        panel.addView(it, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }
    dialog.setContentView(ScrollView(this).apply { addView(panel) })
    var deleting = false
    fun display(confirm: Boolean) {
        deleting = confirm
        title.text =
            if (bean) {
                if (confirm) text("解除录音豆配对？", "Forget TingCue Bean?")
                else text("配对录音豆", "Pair TingCue Bean")
            } else if (confirm) text("移除密钥？", "Remove API key?")
            else text("配置 DeepSeek 密钥", "DeepSeek API key")
        detail.text =
            if (bean) {
                if (confirm) text("该设备的测试记录将被清空，已保存的录音不受影响。", "Test history will be cleared. Saved recordings will stay on this phone.")
                else
                    text(
                        "输入烧录时生成的配对码。配对码加密保存在本机，开始会话时才连接。",
                        "Enter the code from the firmware build. It is stored encrypted on this phone. The connection starts with a session.",
                    )
            } else if (confirm)
                text(
                    "移除后，转写、回复和播报将暂停，已保存的笔记不受影响。",
                    "Transcription, replies and speech will be unavailable. Saved notes will stay.",
                )
            else
                text(
                    "密钥在本机加密保存，用于转写、回复和播报。",
                    "Stored encrypted on this device for transcription, replies and speech.",
                )
        input.visibility = if (confirm) View.GONE else View.VISIBLE
        remove.visibility = if (configured && !confirm) View.VISIBLE else View.GONE
        done.text = if (confirm) text("确认移除", "Remove key") else text("保存", "Save")
        done.background = surface(if (confirm) "#d32b4c" else "#2858ee")
    }
    display(false)
    remove.setOnClickListener { display(true) }
    cancel.setOnClickListener { if (deleting) display(false) else dialog.dismiss() }
    done.setOnClickListener {
        val value = if (deleting) "" else input.text.toString().trim()
        if (bean && !deleting && !value.matches(Regex("[0-9a-fA-F]{32}"))) {
            input.error = text("请输入 32 位十六进制配对码", "Enter 32 hex digits")
            return@setOnClickListener
        }
        if (!deleting && value.isEmpty()) {
            input.error = text("请输入密钥", "Enter an API key")
            return@setOnClickListener
        }
        save(value)
        dialog.dismiss()
    }
    dialog.setOnDismissListener { input.text.clear() }
    dialog.show()
    window.setLayout(
        minOf(resources.displayMetrics.widthPixels - dp(24), dp(520)),
        LayoutParams.WRAP_CONTENT,
    )
    window.attributes = window.attributes.apply { y = dp(12) }
}
