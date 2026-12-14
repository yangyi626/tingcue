package io.tingcue.lite

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class SpeechOutputTest {
    @Test
    fun noLocalSpeechModelsInInstalledApk() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val root = assets.list("")!!.toSet()
        for (name in listOf("asr", "asr-en", "tts", "tts-en")) assertFalse(name, name in root)
        assertTrue("silero_vad.onnx" in assets.list("vad")!!)
        assertTrue("campplus.onnx" in assets.list("speaker")!!)
    }

    @Test
    fun verdictReuseRequiresUnchangedWording() {
        assertTrue(sameWording("计划有变化吗", "计划，有变化吗？"))
        assertFalse(sameWording("保留", "不保留"))
        assertFalse(sameWording("减少1.5万", "减少15万"))
        assertFalse(sameWording("now here", "nowhere"))
        assertFalse(sameWording("下降5%", "下降5"))
    }
}
