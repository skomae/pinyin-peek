
package com.pinyinpeek.translation

import android.graphics.RectF

data class AnnotatedChar(val char: Char, val pinyin: String, val box: RectF)

data class AnnotatedWord(
    val text: String,
    val chars: List<AnnotatedChar>,
    val gloss: String = "",
    val readings: List<Any> = emptyList(),
    val vertical: Boolean = false,
) {
    val pinyin: String get() = chars.map { it.pinyin }.filter { it.isNotEmpty() }.joinToString(" ")
    val box: RectF get() = RectF(chars.first().box).also { r -> chars.forEach { r.union(it.box) } }
}
