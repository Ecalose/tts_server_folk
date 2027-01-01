package com.github.jing332.common.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextFileCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun missThenHit() {
        val f = tmp.newFile("a.txt").apply { writeText("hello") }
        val cache = TextFileCache(maxEntries = 4, maxCharsPerEntry = 100, maxTotalChars = 1000)
        assertNull(cache.get(f))
        cache.put(f, f.readText())
        assertEquals("hello", cache.get(f))
    }

    @Test
    fun invalidatesWhenLengthChanges() {
        val f = tmp.newFile("b.txt").apply { writeText("hello") }
        val cache = TextFileCache(4, 100, 1000)
        cache.put(f, f.readText())
        f.writeText("hello world")
        assertNull(cache.get(f))
    }

    @Test
    fun invalidatesWhenMtimeChangesWithSameLength() {
        val f = tmp.newFile("c.txt").apply { writeText("abc") }
        val cache = TextFileCache(4, 100, 1000)
        cache.put(f, f.readText())
        f.writeText("xyz")
        f.setLastModified(f.lastModified() - 5000)
        assertNull(cache.get(f))
    }

    @Test
    fun oversizedEntryIsNotCached() {
        val f = tmp.newFile("d.txt").apply { writeText("abcd") }
        val cache = TextFileCache(4, maxCharsPerEntry = 3, maxTotalChars = 1000)
        cache.put(f, "abcd")
        assertNull(cache.get(f))
    }

    @Test
    fun lruDropsOldestEntry() {
        val a = tmp.newFile("e1.txt").apply { writeText("a") }
        val b = tmp.newFile("e2.txt").apply { writeText("b") }
        val cache = TextFileCache(maxEntries = 1, maxCharsPerEntry = 100, maxTotalChars = 1000)
        cache.put(a, "a")
        cache.put(b, "b")
        assertNull(cache.get(a))
        assertEquals("b", cache.get(b))
    }

    @Test
    fun totalCharsBudgetEvictsOldest() {
        val a = tmp.newFile("f1.txt").apply { writeText("aaaa") }
        val b = tmp.newFile("f2.txt").apply { writeText("bbbb") }
        val cache = TextFileCache(maxEntries = 10, maxCharsPerEntry = 100, maxTotalChars = 6)
        cache.put(a, "aaaa")
        cache.put(b, "bbbb")
        assertNull(cache.get(a))
        assertEquals("bbbb", cache.get(b))
    }

    @Test
    fun invalidateAndClear() {
        val f = tmp.newFile("g.txt").apply { writeText("x") }
        val cache = TextFileCache(4, 100, 1000)
        cache.put(f, "x")
        cache.invalidate(f)
        assertNull(cache.get(f))
        cache.put(f, "x")
        cache.clear()
        assertNull(cache.get(f))
    }
}
