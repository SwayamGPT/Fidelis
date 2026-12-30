package com.fidelis.acquisition

/**
 * Search text rules shared by both apps. Soulseek matches whole words, and Chinese, Japanese and Korean text has
 * no spaces between words, so a single character can already be a whole word or title (for example 愛 or 花).
 */
object SearchText {
    private val CJK = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]")
    fun hasCjk(s: String) = CJK.containsMatchIn(s)
    /** The shortest search worth sending: one character in CJK scripts, two otherwise. */
    fun searchable(query: String): Boolean = query.trim().let { it.length >= (if (hasCjk(it)) 1 else 2) }
    /** Shown when a CJK search finds little: what Soulseek's whole-word matching means for such names. */
    const val CJK_HINT = "Soulseek matches whole words in file and folder names. Japanese, Chinese and Korean names usually have no spaces, " +
        "so type the whole title or the artist's name exactly as it is written (try both scripts, e.g. 米津玄師 and Kenshi Yonezu)."
}
