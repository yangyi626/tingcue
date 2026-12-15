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
    fun sessionVoiceIsExactBoundedAndDoesNotPublishInterruptedSpeech() {
        val bank = SessionVoice()
        val text = "周五提交。"
        val audio = ByteArray(9800) { it.toByte() }
        val copy = SessionVoice.Copy()
        val split =
            object : java.io.ByteArrayInputStream(audio) {
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, minOf(123, len))
            }
        val iterator = pcmChunks(split, copy).iterator()
        iterator.next()
        bank.played(text, copy)
        assertNull(bank.find(text))
        while (iterator.hasNext()) iterator.next()
        bank.played(text, copy)
        assertArrayEquals(audio, bank.find(text))
        for (other in listOf("周五不提交。", "周五提交？", "周五提交", "周三提交。")) assertNull(bank.find(other))
        for (n in listOf(499, 4801, PreparedVoice.maxBytes + 2)) {
            val bad = SessionVoice.Copy()
            bad.append(ByteArray(n), 0, n)
            bad.end()
            bank.played("other", bad)
            assertNull(bank.find("other"))
        }
        for (i in 1..3) bank.played("answer $i", copy)
        assertNull(bank.find(text))
        assertArrayEquals(audio, bank.find("answer 1"))
        bank.close()
        bank.played(text, copy)
        assertNull(bank.find(text))
        assertNull(bank.find("answer 2"))
        assertNull(SessionVoice().find("answer 1"))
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
