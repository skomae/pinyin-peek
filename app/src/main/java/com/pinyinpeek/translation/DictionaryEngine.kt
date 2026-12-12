package com.pinyinpeek.translation

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Bundled CC-CEDICT dictionary (125K entries, ~8 MB raw text in assets).
 * Fully offline — no network, no Google Play Services needed.
 * Longest-match segmentation over dictionary entries.
 */
class DictionaryEngine(context: Context) {


    data class Entry(val chinese: String, val pinyin: String, val english: String)

    /**
     * All readings of each headword, in file order. The asset file is not
     * sorted, so lookups go through a hash map rather than a binary search.
     */
    private val entries: Map<String, List<Entry>> by lazy { load(context) }

    /** Looks up a word; returns null if not in the dictionary. */
    fun lookup(chinese: String): Entry? = entries[chinese]?.firstOrNull()

    /** All dictionary readings of [chinese] (polyphones have several). */
    fun lookupAll(chinese: String): List<Entry> = entries[chinese].orEmpty()

    /** Splits [text] into words by greedy longest dictionary match. */
    fun segment(text: String): List<String> {
        val words = mutableListOf<String>()
        var pos = 0
        while (pos < text.length) {
            var len = minOf(8, text.length - pos)
            while (len > 1 && entries[text.substring(pos, pos + len)] == null) len--
            words.add(text.substring(pos, pos + len))
            pos += len
        }
        return words
    }

    private fun load(context: Context): Map<String, List<Entry>> {
        Log.d("PinyinPeek", "dictionary: loading CC-CEDICT...")
        val start = System.currentTimeMillis()
        val result = HashMap<String, MutableList<Entry>>(160_000)
        context.assets.open("pinyin_peek_dict.txt").use { fis ->
            BufferedReader(InputStreamReader(fis, Charsets.UTF_8)).use { reader ->
                reader.forEachLine { line ->
                    val s1 = line.indexOf('\t'); if (s1 < 0) return@forEachLine
                    val s2 = line.indexOf('\t', s1 + 1); if (s2 < 0) return@forEachLine
                    val e = Entry(line.substring(0, s1), line.substring(s1 + 1, s2), line.substring(s2 + 1))
                    result.getOrPut(e.chinese) { mutableListOf() }.add(e)
                }
            }
        }
        Log.d("PinyinPeek", "dictionary: loaded " + result.size + " headwords in " + (System.currentTimeMillis() - start) + "ms")
        return result
    }
}
