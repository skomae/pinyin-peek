package com.pinyinpeek.translation

/**
 * Translations already made, keyed on the exact source string.
 *
 * Reading an area again usually reads most of the same lines, so without this the
 * same sentence goes to the engine over and over — and while it does, the footer is
 * blank or half-filled for that long. A hit is free and lands in the same frame,
 * which is also why A → B → A comes back instantly instead of only when the text
 * hasn't changed since the last pass.
 *
 * Access-ordered, so the least recently used line is the one that goes.
 */
class TranslationMemory(private val capacity: Int = 64) {

    private val entries = LinkedHashMap<String, String>(capacity, 0.75f, true)

    @Synchronized
    fun get(source: String): String? = entries[source]

    @Synchronized
    fun put(source: String, translation: String) {
        if (source.isBlank() || translation.isBlank()) return
        entries[source] = translation
        while (entries.size > capacity) {
            val eldest = entries.entries.iterator()
            if (!eldest.hasNext()) return
            eldest.next()
            eldest.remove()
        }
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size
}
