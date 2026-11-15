package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.utils.LogFilePolicy.Entry
import org.junit.Assert.*
import org.junit.Test

class LogFilePolicyTest {
    private fun e(name: String, size: Long, modified: Long) = Entry(name, size, modified)
    private val mb = 1024L * 1024

    @Test fun `nothing is deleted while both bounds hold`() {
        val files = (1..5).map { e("fiorino_$it.log", mb, it.toLong()) }
        assertTrue(LogFilePolicy.selectDeletions(files, 20, 40 * mb).isEmpty())
    }

    @Test fun `oldest files go first when there are too many`() {
        val files = (1..6).map { e("fiorino_$it.log", 1, it.toLong()) }.shuffled()
        val gone = LogFilePolicy.selectDeletions(files, 4, 40 * mb).map { it.name }
        assertEquals(listOf("fiorino_1.log", "fiorino_2.log"), gone)
    }

    @Test fun `oldest files go first when the total is too large`() {
        val files = listOf(e("a", 10 * mb, 1), e("b", 10 * mb, 2), e("c", 10 * mb, 3), e("d", 10 * mb, 4))
        val gone = LogFilePolicy.selectDeletions(files, 20, 25 * mb).map { it.name }
        assertEquals(listOf("a", "b"), gone)
    }

    @Test fun `equal times fall back to the name which carries the timestamp`() {
        val files = listOf(e("fiorino_20260102_000000.log", 1, 5), e("fiorino_20260101_000000.log", 1, 5))
        assertEquals("fiorino_20260101_000000.log", LogFilePolicy.selectDeletions(files, 1, mb).single().name)
    }

    @Test fun `a zero budget deletes everything and never loops`() {
        val files = listOf(e("a", 5, 1), e("b", 5, 2))
        assertEquals(2, LogFilePolicy.selectDeletions(files, 0, 0).size)
        assertEquals(2, LogFilePolicy.selectDeletions(files, -3, -9).size)
    }

    @Test fun `the writer's budget reserves the growth of the file being written`() {
        // 5 older files of 8 MB: with limits 40 MB / 20 files less the active file's share, one goes.
        val files = (1..5).map { e("f$it", 8 * mb, it.toLong()) }
        val gone = LogFilePolicy.selectDeletions(files, LogFilePolicy.MAX_FILES - 1,
            LogFilePolicy.MAX_TOTAL_BYTES - LogFilePolicy.MAX_FILE_BYTES)
        assertEquals(listOf("f1"), gone.map { it.name })
    }

    @Test fun `files missing from the drive are copied, oldest first`() {
        val internal = listOf(e("b.log", 10, 2), e("a.log", 10, 1))
        val plan = LogFilePolicy.planHandover(internal, emptyMap())
        assertEquals(listOf("a.log", "b.log"), plan.toCopy.map { it.name })
        assertTrue(plan.alreadyOnDrive.isEmpty())
    }

    @Test fun `a file already on the drive in full is not copied again`() {
        val plan = LogFilePolicy.planHandover(listOf(e("a.log", 10, 1)), mapOf("a.log" to 10L))
        assertTrue(plan.toCopy.isEmpty())
        assertEquals(listOf("a.log"), plan.alreadyOnDrive.map { it.name })
    }

    @Test fun `a larger drive file is never replaced by the shorter internal one`() {
        val plan = LogFilePolicy.planHandover(listOf(e("a.log", 10, 1)), mapOf("a.log" to 50L))
        assertTrue(plan.toCopy.isEmpty())
        assertEquals(1, plan.alreadyOnDrive.size)
    }

    @Test fun `a smaller drive file is replaced`() {
        val plan = LogFilePolicy.planHandover(listOf(e("a.log", 10, 1)), mapOf("a.log" to 4L))
        assertEquals(listOf("a.log"), plan.toCopy.map { it.name })
    }

    @Test fun `names carry the start time and never collide`() {
        val a = LogFilePolicy.fileName(1_700_000_000_000L, emptySet())
        assertTrue(a, Regex("fiorino_\\d{8}_\\d{6}\\.log").matches(a))
        val b = LogFilePolicy.fileName(1_700_000_000_000L, setOf(a))
        assertTrue(b, Regex("fiorino_\\d{8}_\\d{6}_2\\.log").matches(b))
        val c = LogFilePolicy.fileName(1_700_000_000_000L, setOf(a, b))
        assertTrue(c.endsWith("_3.log"))
        assertTrue(LogFilePolicy.isLogName(a) && LogFilePolicy.isLogName(b))
        assertFalse(LogFilePolicy.isLogName("$a.part"))
    }

    @Test fun `rotation and fsync thresholds`() {
        assertFalse(LogFilePolicy.shouldRotate(LogFilePolicy.MAX_FILE_BYTES - 1))
        assertTrue(LogFilePolicy.shouldRotate(LogFilePolicy.MAX_FILE_BYTES))
        assertEquals(8L * 1024 * 1024, LogFilePolicy.MAX_FILE_BYTES)
        assertEquals(40L * 1024 * 1024, LogFilePolicy.MAX_TOTAL_BYTES)
        assertEquals(20, LogFilePolicy.MAX_FILES)
        assertFalse(LogFilePolicy.fsyncDue(9_999, 0))
        assertTrue(LogFilePolicy.fsyncDue(10_000, 0))
        assertTrue(LogFilePolicy.FLUSH_INTERVAL_MS <= 2_000L)
    }
}
