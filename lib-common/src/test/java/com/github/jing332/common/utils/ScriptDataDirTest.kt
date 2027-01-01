package com.github.jing332.common.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun resolveMatchesOldGetFileSemantics() {
        val base = tmp.newFolder("mingwuyan")
        assertEquals(File(base, "data.json"), ScriptDataDir.resolve(base, "data.json"))
        assertEquals(File(base.absolutePath + "/data.json"), ScriptDataDir.resolve(base, "/data.json"))
        assertEquals(
            File(base, "../xiaoshuo/a.json").canonicalFile,
            ScriptDataDir.resolve(base, "../xiaoshuo/a.json").canonicalFile
        )
    }

    @Test
    fun legacyEngineDirJoinsEngineId() {
        assertEquals(File("/x/y/mingwuyan"), ScriptDataDir.legacyEngineDir("mingwuyan", "/x/y"))
        assertEquals(File("/x/y"), ScriptDataDir.legacyEngineDir("", "/x/y"))
    }

    @Test
    fun resolveReadPrefersNewDir() {
        val newBase = tmp.newFolder("new")
        val legacyBase = tmp.newFolder("legacy")
        File(newBase, "data.json").writeText("new")
        File(legacyBase, "data.json").writeText("old")
        assertEquals(
            File(newBase, "data.json"),
            ScriptDataDir.resolveRead(newBase, legacyBase, "data.json")
        )
    }

    @Test
    fun resolveReadFallsBackToLegacyDir() {
        val newBase = tmp.newFolder("new")
        val legacyBase = tmp.newFolder("legacy")
        File(legacyBase, "data.json").writeText("old")
        assertEquals(
            File(legacyBase, "data.json"),
            ScriptDataDir.resolveRead(newBase, legacyBase, "data.json")
        )
    }

    @Test
    fun resolveReadFallsBackToLegacyParentDirForXiaoshuo() {
        val newEngineDir = tmp.newFolder("new", "mingwuyan")
        val legacyEngineDir = tmp.newFolder("legacy", "mingwuyan")
        val legacyXiaoshuo = tmp.newFolder("legacy", "xiaoshuo")
        File(legacyXiaoshuo, "p.json").writeText("{}")
        val f = ScriptDataDir.resolveRead(newEngineDir, legacyEngineDir, "../xiaoshuo/p.json")
        assertEquals(File(legacyXiaoshuo, "p.json").canonicalFile, f.canonicalFile)
    }

    @Test
    fun resolveReadReturnsPrimaryWhenNothingExists() {
        val newBase = tmp.newFolder("new")
        val legacyBase = tmp.newFolder("legacy")
        val f = ScriptDataDir.resolveRead(newBase, legacyBase, "missing.json")
        assertEquals(File(newBase, "missing.json"), f)
        assertFalse(f.exists())
    }

    @Test
    fun resolveReadIgnoresNonDirectoryLegacyBase() {
        val newBase = tmp.newFolder("new")
        val legacyFile = tmp.newFile("legacyfile")
        val f = ScriptDataDir.resolveRead(newBase, legacyFile, "data.json")
        assertTrue(f.path.startsWith(newBase.absolutePath))
    }
}
