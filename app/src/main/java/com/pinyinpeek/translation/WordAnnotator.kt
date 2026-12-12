package com.pinyinpeek.translation

import android.graphics.RectF
import com.hankcs.hanlp.HanLP
import com.pinyinpeek.ocr.OcrLine
import com.pinyinpeek.pinyin.PinyinConverter

/** One character of an annotated word, with its box in full-image pixels. */
data class AnnotatedChar(val char: Char, val pinyin: String, val box: RectF)

/** A segmented word: its characters (each with pinyin) and an English gloss. */
data class AnnotatedWord(
    val text: String,
    val chars: List<AnnotatedChar>,
    /** Short gloss drawn under the word, e.g. "to learn". */
    val gloss: String,
    /** Every dictionary reading, best match first, shown when the word is tapped. */
    val readings: List<DictionaryEngine.Entry>,
    /** True when the line runs top to bottom. */
    val vertical: Boolean = false,
) {
    val pinyin: String get() = chars.map { it.pinyin }.filter { it.isNotEmpty() }.joinToString(" ")

    /** Union of the character boxes. */
    val box: RectF get() = RectF(chars.first().box).also { r -> chars.forEach { r.union(it.box) } }
}

/**
 * Turns OCR lines into words with per-character pinyin and a per-word gloss,
 * so both can be drawn directly over the source characters.
 */
class WordAnnotator(private val dictionary: DictionaryEngine) {

    /** The share of [text] that falls in dictionary words of two or more characters. */
    fun wordShare(text: String): Float {
        if (text.isEmpty()) return 0f
        return segment(toSimplified(text)).filter { it.length > 1 && dictionary.lookup(it) != null }.sumOf { it.length } / text.length.toFloat()
    }

    /**
     * Annotates every line. [dx]/[dy] shift OCR boxes (relative to a cropped
     * bitmap) back into full-image coordinates. Words never span lines.
     *
     * [vertical] is the direction pinned for the whole selection. When given it wins
     * for every line, so a reading that lands mostly digits cannot turn a column of
     * text into rows halfway through a selection.
     */
    fun annotate(
        lines: List<OcrLine>, dx: Float = 0f, dy: Float = 0f, vertical: Boolean? = null,
    ): List<AnnotatedWord> =
        lines.flatMap { line ->
            // Without a pin, a one-character line follows the rest of the selection.
            val runsDown = vertical
                ?: line.vertical
                ?: (lines.count { it.vertical == true } > lines.count { it.vertical == false })
            annotateLine(line, dx, dy, runsDown)
        }

    private fun annotateLine(line: OcrLine, dx: Float, dy: Float, vertical: Boolean): List<AnnotatedWord> {
        val text = toSimplified(line.text)
        val words = segment(text)
        val out = mutableListOf<AnnotatedWord>()
        var pos = 0
        for (word in words) {
            val ocrChars = line.chars.subList(pos, pos + word.length)
            pos += word.length
            val entry = pickEntry(word)
            val pinyins = pinyinFor(word, entry)
            val chars = ocrChars.mapIndexed { i, oc ->
                AnnotatedChar(oc.char, pinyins[i], RectF(oc.box).apply { offset(dx, dy) })
            }
            out += AnnotatedWord(
                text = ocrChars.joinToString("") { it.char.toString() },
                chars = chars,
                gloss = entry?.let { shortGloss(it.english) }.orEmpty(),
                readings = listOfNotNull(entry) + dictionary.lookupAll(word).filter { it !== entry },
                vertical = vertical,
            )
        }
        return out
    }

    /** The dictionary only has simplified headwords. Keeps one char per char, so boxes still align. */
    private fun toSimplified(text: String): String = text.map { c ->
        HanLP.convertToSimplifiedChinese(c.toString()).singleOrNull() ?: c
    }.joinToString("")

    private fun segment(text: String): List<String> {
        // HanLP judges word boundaries in context, better than longest match.
        val words = try {
            HanLP.segment(text).map { it.word }.filter { it.isNotEmpty() }
        } catch (e: Exception) { emptyList() }
        // Only trust it when the words cover the line exactly; it can normalise
        // or drop characters, which would break box alignment.
        if (words.joinToString("") == text) {
            // Names and compounds the dictionary lacks are split into words it has.
            return words.flatMap { if (dictionary.lookup(it) != null) listOf(it) else dictionary.segment(it) }
        }
        return dictionary.segment(text)
    }

    /**
     * Chooses the dictionary reading for [word]. Polyphonic single characters
     * (行, 了…) prefer the reading ICU gives, which is the most common one,
     * and skip surname / variant-only senses where possible.
     */
    private fun pickEntry(word: String): DictionaryEngine.Entry? {
        val all = dictionary.lookupAll(word)
        if (all.isEmpty()) return null
        val candidates = if (word.length == 1) {
            val icu = PinyinConverter.toPinyinChars(word).first().pinyin.lowercase()
            all.filter { it.pinyin.lowercase() == icu }.ifEmpty { all }
        } else all
        return candidates.firstOrNull { e -> SKIP_PREFIXES.none { e.english.startsWith(it) } } ?: candidates.first()
    }

    /** One pinyin syllable per character of [word] (empty for non-Chinese). */
    private fun pinyinFor(word: String, entry: DictionaryEngine.Entry?): List<String> {
        val icu = PinyinConverter.toPinyinChars(word).map { it.pinyin }
        if (entry == null) return icu
        val syllables = entry.pinyin.split(' ').filter { it.isNotBlank() }
        if (syllables.size != word.length) return icu
        // Dictionary pinyin also has entries for punctuation (","); keep ICU's
        // empty string for non-Chinese characters so nothing is drawn there.
        return syllables.mapIndexed { i, s -> if (icu[i].isEmpty()) "" else s.lowercase() }
    }

    companion object {
        private val SKIP_PREFIXES = listOf("surname ", "variant of", "old variant", "used in ", "Japanese variant", "abbr. for")

        /**
         * First sense of a CC-CEDICT definition, e.g.
         * "(bound form) to walk; to go, …" → "to walk".
         */
        fun shortGloss(english: String): String {
            val senses = mutableListOf<String>()
            val sb = StringBuilder(); var depth = 0
            for (c in english) {
                when (c) {
                    '(', '[' -> depth++
                    ')', ']' -> depth = (depth - 1).coerceAtLeast(0)
                }
                if (depth == 0 && (c == ';' || c == ',')) { senses += sb.toString(); sb.clear() } else sb.append(c)
            }
            senses += sb.toString()
            for (raw in senses) {
                var s = raw.trim()
                // Drop leading qualifiers like "(bound form)" or "(literary)".
                while (s.startsWith("(")) {
                    val close = s.indexOf(')')
                    if (close < 0 || close == s.length - 1) break
                    s = s.substring(close + 1).trim()
                }
                s = s.replace(Regex("\\S+\\[[^\\]]*\\]"), "").replace(Regex(" +"), " ").trim()
                // A sense that is only a remark says little; prefer a later one.
                if (s.isNotEmpty() && !s.startsWith("(") && SKIP_PREFIXES.none { s.startsWith(it) }) return s
            }
            return senses.first().trim()
        }
    }
}
