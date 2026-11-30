package com.voxlocal.android.util

object PersianTypography {
    private const val ZWNJ = '\u200C'

    fun normalize(raw: String): String {
        if (raw.isBlank()) return raw
        var text = raw
            .replace('\u064A', '\u06CC') // Arabic Yeh -> Persian Yeh
            .replace('\u0643', '\u06A9') // Arabic Kaf -> Persian Kaf
            .replace('\u0629', '\u0647') // Teh Marbuta -> Heh
            .replace(Regex("[ \\t]+"), " ")

        // Insert half-space (ZWNJ) for common Persian prefixes
        text = text.replace(Regex("""(^|\s)(می|نمی)\s+(?=[آابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی])""")) {
            "${it.groupValues[1]}${it.groupValues[2]}$ZWNJ"
        }

        // Insert half-space for plural & verb suffixes
        text = text.replace(Regex("""([آابپتثجچحخدذرزژسشصضطظعغفقکگلمنوهی])\s+(ها|های|هایم|هایشان|تر|ترین)\b""")) {
            "${it.groupValues[1]}$ZWNJ${it.groupValues[2]}"
        }

        // Clean spaces before punctuation
        text = text.replace(Regex("""\s+([،؛؟.!:,])"""), "$1")
        return text.trim()
    }
}
