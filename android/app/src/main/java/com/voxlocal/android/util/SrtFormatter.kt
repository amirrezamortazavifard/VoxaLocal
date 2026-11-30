package com.voxlocal.android.util

data class WordTiming(
    val text: String,
    val start: Float,
    val end: Float,
    val join: Boolean
)

object SrtFormatter {
    fun wordsToString(words: List<WordTiming>): String {
        val sb = StringBuilder()
        for (i in words.indices) {
            if (i > 0 && !words[i].join) sb.append(' ')
            sb.append(words[i].text)
        }
        return sb.toString()
    }

    fun generateSrt(words: List<WordTiming>): String {
        if (words.isEmpty()) return ""
        val segments = mutableListOf<Triple<Float, Float, List<WordTiming>>>()
        var current = mutableListOf<WordTiming>()
        var segStart = words[0].start

        for (w in words) {
            if (current.isEmpty()) {
                segStart = w.start
                current.add(w)
                continue
            }
            val last = current.last()
            val gap = w.start - last.end
            val dur = w.end - segStart
            val sentenceEnd = last.text.endsWith('.') || last.text.endsWith('!') ||
                last.text.endsWith('?') || last.text.endsWith('؟')

            if (current.size >= 8 || gap > 0.4f || dur > 4.5f || sentenceEnd) {
                segments.add(Triple(segStart, last.end, current.toList()))
                current = mutableListOf()
                segStart = w.start
            }
            current.add(w)
        }
        if (current.isNotEmpty()) {
            segments.add(Triple(segStart, current.last().end, current))
        }

        val srt = StringBuilder()
        segments.forEachIndexed { idx, (start, end, segWords) ->
            srt.append(idx + 1).append('\n')
            srt.append(formatTimestamp(start)).append(" --> ").append(formatTimestamp(end)).append('\n')
            srt.append(wordsToString(segWords)).append("\n\n")
        }
        return srt.toString()
    }

    private fun formatTimestamp(seconds: Float): String {
        val totalMs = (seconds.coerceAtLeast(0f) * 1000f).toLong()
        val h = totalMs / 3_600_000
        val m = (totalMs % 3_600_000) / 60_000
        val s = (totalMs % 60_000) / 1000
        val ms = totalMs % 1000
        return "%02d:%02d:%02d,%03d".format(h, m, s, ms)
    }
}
