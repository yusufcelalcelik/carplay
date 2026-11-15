package com.andrerinas.openheadunit.utils

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LogHandoverTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(dir: File, name: String, text: String, modified: Long = 1000): File =
        File(dir, name).also { it.writeText(text); it.setLastModified(modified) }

    @Test fun `copies verifies and removes the internal copy`() {
        val internal = tmp.newFolder("internal"); val drive = tmp.newFolder("drive")
        file(internal, "fiorino_1.log", "hello\nworld\n")
        file(internal, "fiorino_2.log", "second\n")
        val progress = ArrayList<Pair<Int, Int>>()
        val out = LogHandover.run(internal, drive, emptySet(), { false }) { d, t -> progress.add(d to t) }
        assertFalse(out.aborted)
        assertEquals(2, out.copied)
        assertEquals("hello\nworld\n", File(drive, "fiorino_1.log").readText())
        assertEquals("second\n", File(drive, "fiorino_2.log").readText())
        assertFalse(File(internal, "fiorino_1.log").exists())
        assertFalse(File(internal, "fiorino_2.log").exists())
        assertEquals(listOf(1 to 2, 2 to 2), progress)
        assertTrue(drive.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun `the file still being written is left alone`() {
        val internal = tmp.newFolder("internal"); val drive = tmp.newFolder("drive")
        file(internal, "fiorino_1.log", "old")
        file(internal, "fiorino_2.log", "live")
        val out = LogHandover.run(internal, drive, setOf("fiorino_2.log"), { false })
        assertEquals(1, out.copied)
        assertTrue(File(internal, "fiorino_2.log").exists())
        assertFalse(File(drive, "fiorino_2.log").exists())
    }

    @Test fun `a larger copy already on the drive is kept and only the internal file goes`() {
        val internal = tmp.newFolder("internal"); val drive = tmp.newFolder("drive")
        file(internal, "fiorino_1.log", "abc")
        file(drive, "fiorino_1.log", "abcdefgh")
        val out = LogHandover.run(internal, drive, emptySet(), { false })
        assertEquals(0, out.copied)
        assertEquals(1, out.alreadyThere)
        assertEquals("abcdefgh", File(drive, "fiorino_1.log").readText())
        assertFalse(File(internal, "fiorino_1.log").exists())
    }

    @Test fun `a drive that vanishes mid copy keeps every internal file`() {
        val internal = tmp.newFolder("internal")
        val gone = File(tmp.root, "no-such-drive")
        file(internal, "fiorino_1.log", "one"); file(internal, "fiorino_2.log", "two")
        val out = LogHandover.run(internal, gone, emptySet(), { false })
        assertTrue(out.aborted)
        assertEquals(0, out.copied)
        assertEquals(2, out.remaining)
        assertTrue(File(internal, "fiorino_1.log").exists() && File(internal, "fiorino_2.log").exists())
    }

    @Test fun `cancelling stops before the next file and keeps it`() {
        val internal = tmp.newFolder("internal"); val drive = tmp.newFolder("drive")
        file(internal, "fiorino_1.log", "one", 1); file(internal, "fiorino_2.log", "two", 2)
        var calls = 0
        val out = LogHandover.run(internal, drive, emptySet(), { ++calls > 1 })
        assertTrue(out.aborted)
        assertTrue(File(internal, "fiorino_2.log").exists())
        assertTrue(drive.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun `nothing stored is a clean no-op`() {
        val internal = tmp.newFolder("internal"); val drive = tmp.newFolder("drive")
        val out = LogHandover.run(internal, drive, emptySet(), { false })
        assertFalse(out.aborted); assertEquals(0, out.copied)
    }

    @Test fun `a smaller leftover on the drive is replaced by the full file`() {
        val internal = tmp.newFolder("internal"); val drive = tmp.newFolder("drive")
        file(internal, "fiorino_1.log", "complete content")
        file(drive, "fiorino_1.log", "comp")
        LogHandover.run(internal, drive, emptySet(), { false })
        assertEquals("complete content", File(drive, "fiorino_1.log").readText())
    }
}
