package com.github.jing332.common.utils

import java.io.File

/**
 * 脚本 readTxtFile 的进程内文本缓存（LRU）。
 *
 * 朗读规则每次 handleText 都会 readTxtFile("data.json")（整本书，几 MB）；
 * 旧实现每次要两次全量读盘（charsetDetect 读一遍 + readBytes 再读一遍）再解码。
 * 命中条件：同绝对路径 且 (lastModified, length) 都没变，否则视为失效重读。
 * 纯逻辑、线程安全（@Synchronized），便于单测。
 */
class TextFileCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    /** 单条最大字符数，超过不缓存（避免把超大书文本常驻内存）。 */
    private val maxCharsPerEntry: Int = DEFAULT_MAX_CHARS_PER_ENTRY,
    /** 全部条目字符数总预算，超了淘汰最久未用。 */
    private val maxTotalChars: Int = DEFAULT_MAX_TOTAL_CHARS,
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 16
        const val DEFAULT_MAX_CHARS_PER_ENTRY = 4_000_000
        const val DEFAULT_MAX_TOTAL_CHARS = 8_000_000
    }

    private data class Entry(val lastModified: Long, val length: Long, val text: String)

    private val map = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries || totalChars() > maxTotalChars

        fun totalChars(): Long = values.sumOf { it.text.length.toLong() }
    }

    @Synchronized
    fun get(file: File): String? {
        val key = file.absolutePath
        val entry = map[key] ?: return null
        if (entry.lastModified != file.lastModified() || entry.length != file.length()) {
            map.remove(key)
            return null
        }
        return entry.text
    }

    @Synchronized
    fun put(file: File, text: String) {
        val key = file.absolutePath
        if (text.length > maxCharsPerEntry) {
            map.remove(key)
            return
        }
        map[key] = Entry(file.lastModified(), file.length(), text)
    }

    @Synchronized
    fun invalidate(file: File) {
        map.remove(file.absolutePath)
    }

    @Synchronized
    fun clear() = map.clear()
}
