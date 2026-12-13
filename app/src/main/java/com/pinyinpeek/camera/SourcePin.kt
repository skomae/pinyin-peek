package com.pinyinpeek.camera

/** What the pinned reading is made of. */
enum class SourceScript { HAN, OTHER }

/**
 * The two decisions a selection gets exactly once: what the text is made of, and
 * which way it runs.
 *
 * Both are read from the first reading of a selection and then held for as long as
 * that selection stands. They have to be: a later pass that reads mostly digits, or
 * that loses the columns of a vertical page, would otherwise conclude "this is Latin
 * now" or "this is horizontal now" and switch engines mid-selection — pinyin
 * disappearing, glosses jumping from beside a column to under a word, the whole
 * overlay re-laying out between two looks at the same page. The user's next
 * selection is the only thing that recomputes them.
 *
 * No Android types, so the pinning rules can be asserted on a JVM.
 */
class SourcePin {

    var script: SourceScript = SourceScript.HAN
        private set

    /** Whether the text runs down the page rather than across it. */
    var vertical: Boolean = false
        private set

    var isPinned: Boolean = false
        private set

    /** Whether the pinned text is worth handing to the Chinese→English engine. */
    val translates: Boolean get() = script == SourceScript.HAN

    /**
     * Takes the first reading of a selection. Returns true if this call pinned it;
     * every later call for the same selection does nothing.
     *
     * [lineDirections] is one entry per recognised line: true for top to bottom,
     * false for across, null for a line too short to have a direction.
     */
    fun pin(text: String, lineDirections: List<Boolean?>): Boolean {
        if (isPinned) return false
        script = if (hanShare(text) >= HAN_FLOOR) SourceScript.HAN else SourceScript.OTHER
        vertical = lineDirections.count { it == true } > lineDirections.count { it == false }
        isPinned = true
        return true
    }

    fun clear() {
        script = SourceScript.HAN
        vertical = false
        isPinned = false
    }

    companion object {
        /**
         * A fifteenth of the characters being Han is enough. A reading of Chinese
         * picks up digits, punctuation and the odd Latin letter, and a page of
         * English picked up from the edge of a Chinese sign shouldn't qualify.
         */
        const val HAN_FLOOR = 0.15f

        /** The share of [text]'s visible characters that are Han ideographs. */
        fun hanShare(text: String): Float {
            var visible = 0
            var han = 0
            for (c in text) {
                if (c.isWhitespace()) continue
                visible++
                if (isHan(c)) han++
            }
            if (visible == 0) return 0f
            return han.toFloat() / visible
        }

        fun isHan(c: Char): Boolean =
            c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF' || c in '\uF900'..'\uFAFF'
    }
}
