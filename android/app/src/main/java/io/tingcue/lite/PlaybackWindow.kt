// SPDX-License-Identifier: AGPL-3.0-only
package io.tingcue.lite

/** Main-thread only. Snapshot only the cues that actually intersect this capture. */
internal class PlaybackWindow {
    private data class Cue(val text: String, val start: Long, var stop: Long = Long.MAX_VALUE)

    // A segment may close after a replacement cue has already started. The snapshot
    // travels with that segment, never with the (possibly much later) ASR callback.
    private val recent = ArrayDeque<Cue>()

    fun started(text: String, at: Long) {
        finished(at)
        if (recent.size == 3) recent.removeFirst()
        recent.addLast(Cue(text.replace('\n', ' '), at))
    }

    fun finished(at: Long) {
        val cue = recent.lastOrNull() ?: return
        if (cue.stop == Long.MAX_VALUE && at >= cue.start) cue.stop = at + 450
    }

    fun overlapping(begin: Long, end: Long): String {
        if (end < begin || recent.isEmpty()) return ""
        return recent.filter { end >= it.start && begin <= it.stop }.joinToString("\n") { it.text }
    }

    companion object {
        private val filler = Regex("""^(?:[嗯呃啊]+|uh|um)[，,。.\s]+""", RegexOption.IGNORE_CASE)
        private val sentenceEnd = Regex("""[。！？?!；;]|\.(?=\s|$)""")
        private val boundary = Regex("""(?<!\d)[，,]|[，,](?!\d)|[。！？?!；;]|\.(?=\s|$)""")
        private val changesMeaning =
            Regex(
                """[不没未别无负减\d%]|取消|改为|改到|只有|仅|[一二两三四五六七八九十百千万亿]+(?:元|万|亿|天|周|月|日|号|年|个|人|件|%|点)|(?:星期|周)[一二三四五六日天]|""" +
                    """\b(?:not|never|don't|no|only|except|instead|minus)\b"""
            )

        private fun han(c: Char) = c in '\u3400'..'\u9fff'

        // Ignore ASR pauses between Han characters. Keep Latin word boundaries,
        // signs, decimal points and separators inside dates, times and amounts.
        private fun key(text: String) = buildString {
            var space = false
            for ((i, c) in text.withIndex()) {
                val numeric =
                    c in ".,，:：" &&
                        i > 0 &&
                        i + 1 < text.length &&
                        text[i - 1].isDigit() &&
                        text[i + 1].isDigit()
                if (!numeric && (c.isWhitespace() || c in "，。！？,.!?、；;：:…")) {
                    space = true
                    continue
                }
                if (space && isNotEmpty() && !han(last()) && !han(c)) append(' ')
                append(c.lowercaseChar())
                space = false
            }
        }

        private fun matches(words: String, phrase: String): Boolean {
            val ref = key(phrase)
            if (ref.isBlank()) return false
            if (words == ref || words == ref + ref || words == "$ref $ref") return true
            // A VAD boundary can leave just one clause of the cue. Do not match
            // on an interior project keyword, a changed number or a missing negative.
            if (words.length >= ref.length) return false
            val prefix = ref.startsWith(words)
            if (!prefix && !ref.endsWith(words)) return false
            val omitted = if (prefix) ref.drop(words.length) else ref.dropLast(words.length)
            if (!safeFragment(words, omitted)) return false
            for (pause in boundary.findAll(phrase)) {
                val clause =
                    if (prefix) phrase.take(pause.range.first)
                    else phrase.drop(pause.range.last + 1)
                if (key(clause) == words) return true
            }
            // An unpunctuated prefix needs substantial coverage and a real word boundary.
            return prefix &&
                words.length >= 9 &&
                words.length * 5 >= ref.length * 3 &&
                (han(words.last()) || omitted.startsWith(' '))
        }

        private fun safeFragment(words: String, omitted: String) =
            (words.count(::han) >= 6 || words.count { it == ' ' } >= 2) &&
                !changesMeaning.containsMatchIn(omitted)

        private fun enough(words: String) = words.length >= 6 || words.count(::han) >= 4

        fun isEcho(candidate: String, playback: String): Boolean {
            if (playback.isBlank() || candidate.length > 1200) return false
            val words = key(candidate.trim().replaceFirst(filler, ""))
            if (!enough(words)) return false
            return playback.lineSequence().any { matches(words, it) } ||
                ('\n' in playback && words == key(playback))
        }

        // A VAD split may leave one *punctuated* edge clause next to a question.
        // Unlike a standalone echo, a cut must never rely on prefix coverage alone.
        private fun clauseKeys(playback: String): Set<String> = buildSet {
            for (line in playback.lineSequence()) {
                for (pause in boundary.findAll(line).take(24)) {
                    val head = key(line.take(pause.range.first))
                    val tail = key(line.drop(pause.range.last + 1))
                    if (head.isEmpty() || tail.isEmpty()) continue
                    if (safeFragment(head, tail)) add(head)
                    if (safeFragment(tail, head)) add(tail)
                }
            }
        }

        // A complete cue can share one ASR result with a real question. Only remove
        // whole known phrases at an edge. Never cut on a keyword, a changed number
        // or a negative lead-in such as “不对，…”. Return one literal substring.
        fun roomText(candidate: String, playback: String): String? {
            if (playback.isBlank() || candidate.length > 1200) return candidate
            if (isEcho(candidate, playback)) return ""
            val complete = playback.lineSequence().map(::key).filter(::enough).toSet()
            if (complete.isEmpty()) return candidate
            val refs = complete + clauseKeys(playback)
            var room = candidate
            repeat(3) {
                val cut =
                    boundary.findAll(room).take(24).lastOrNull { pause ->
                        val head = room.take(pause.range.first).trim().replaceFirst(filler, "")
                        val words = key(head)
                        // A comma may introduce an alternative to the first clause.
                        words in complete || (pause.value[0] !in "，," && words in refs)
                    }
                if (cut != null) room = room.drop(cut.range.last + 1).trim()
                else {
                    val split =
                        sentenceEnd.findAll(room).take(24).firstOrNull { pause ->
                            key(room.drop(pause.range.last + 1)) in refs
                        }
                            ?: return if (
                                sentenceEnd.splitToSequence(room).any { key(it) in refs }
                            ) {
                                // A known cue splits two real statements. Joining the fragments
                                // could discard an instruction or change who owns the question.
                                null
                            } else room
                    room = room.take(split.range.last + 1).trim()
                }
                if (room.isEmpty() || isEcho(room, playback)) return ""
            }
            return room
        }
    }
}
