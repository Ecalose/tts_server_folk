package com.github.jing332.common.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptDataDirTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writeTextCreatesParentDirectories() {
        val root = tmp.newFolder("base")
        val target = File(root, "xiaoshuo/某书/第1章.json")
        ScriptDataDir.writeText(target, "{}", Charsets.UTF_8)
        assertTrue(target.exists())
        assertEquals("{}", target.readText())
    }
}
