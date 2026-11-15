package com.andrerinas.openheadunit.utils

import com.andrerinas.openheadunit.utils.AutoDiagnosticsPolicy.LogAction
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoDiagnosticsPolicyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun dump(
        drive: Boolean = true, done: Boolean = false, attempted: Boolean = false,
        running: Boolean = false, forced: Boolean = false
    ) = AutoDiagnosticsPolicy.shouldDump(drive, done, attempted, running, forced) // done = a CURRENT marker

    @Test fun `dumps once when a drive is present without a done marker`() {
        assertTrue(dump())
    }

    @Test fun `never without a drive, even when forced`() {
        assertFalse(dump(drive = false))
        assertFalse(dump(drive = false, forced = true))
    }

    @Test fun `never while one is running, even when forced`() {
        assertFalse(dump(running = true))
        assertFalse(dump(running = true, forced = true))
    }

    @Test fun `a done marker stops the automatic dump but not a forced one`() {
        assertFalse(dump(done = true))
        assertTrue(dump(done = true, forced = true))
    }

    @Test fun `one automatic attempt per process, a forced one still runs`() {
        assertFalse(dump(attempted = true))
        assertTrue(dump(attempted = true, forced = true))
        assertTrue(dump(done = true, attempted = true, forced = true))
    }

    @Test fun `automatic dump needs the diagnostic setting, a forced one does not`() {
        assertFalse(AutoDiagnosticsPolicy.shouldDump(true, false, false, false, false, automaticEnabled = false))
        assertTrue(AutoDiagnosticsPolicy.shouldDump(true, false, false, false, true, automaticEnabled = false))
        assertTrue(AutoDiagnosticsPolicy.shouldDump(true, false, false, false, false, automaticEnabled = true))
    }

    @Test fun `log starts whenever enabled and not running, drive or not`() {
        assertEquals(LogAction.START, AutoDiagnosticsPolicy.logAction(true, false, false, false))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(true, true, true, false))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(true, true, false, true))
    }

    @Test fun `log never starts automatically when diagnostic logging is off`() {
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, false, false, false))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, false, true, false))
    }

    @Test fun `log stops when turned off only if started automatically and not manual`() {
        assertEquals(LogAction.STOP, AutoDiagnosticsPolicy.logAction(false, true, true, false))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, true, true, true))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, true, false, false))
    }

    @Test fun `latest done dump ignores unfinished and unrelated folders`() {
        val logs = tmp.newFolder("FiorinoLogs")
        assertNull(AutoDiagnosticsPolicy.latestDoneDump(File(logs, "missing")))
        assertNull(AutoDiagnosticsPolicy.latestDoneDump(logs))
        File(logs, "btdump_20260101_000000").mkdirs() // no DONE: interrupted
        File(logs, "other_20260101_000000").also { it.mkdirs(); File(it, "DONE").createNewFile() }
        assertNull(AutoDiagnosticsPolicy.latestDoneDump(logs))
        File(logs, "btdump_20260102_000000").also { it.mkdirs(); File(it, "DONE").createNewFile() }
        File(logs, "btdump_20260103_000000").also { it.mkdirs(); File(it, "DONE").createNewFile() }
        File(logs, "btdump_20260104_000000").mkdirs() // newer but unfinished
        assertEquals("btdump_20260103_000000", AutoDiagnosticsPolicy.latestDoneDump(logs)?.name)
    }

    private fun marker(logs: File, name: String, text: String?) {
        File(logs, name).also { it.mkdirs() }
        if (text != null) File(File(logs, name), "DONE").writeText(text)
    }

    @Test fun `a marker is current only at this format version or newer`() {
        val v = FirmwareBtDump.FORMAT_VERSION
        assertEquals(2, v)
        assertFalse(AutoDiagnosticsPolicy.isCurrent(null))
        assertFalse(AutoDiagnosticsPolicy.isCurrent(0))
        assertFalse(AutoDiagnosticsPolicy.isCurrent(v - 1))
        assertTrue(AutoDiagnosticsPolicy.isCurrent(v))
        assertTrue(AutoDiagnosticsPolicy.isCurrent(v + 1))
    }

    @Test fun `an empty or legacy done marker reads as version 0`() {
        val logs = tmp.newFolder("FiorinoLogs")
        marker(logs, "btdump_a", "")
        marker(logs, "btdump_b", "done 1700000000000\n")
        assertEquals(0, AutoDiagnosticsPolicy.doneVersion(File(logs, "btdump_a")))
        assertEquals(0, AutoDiagnosticsPolicy.doneVersion(File(logs, "btdump_b")))
        assertEquals(0, AutoDiagnosticsPolicy.doneVersion(File(logs, "missing")))
    }

    @Test fun `a written marker reads back its version`() {
        val logs = tmp.newFolder("FiorinoLogs")
        marker(logs, "btdump_a", FirmwareBtDump.doneMarkerText(123L))
        assertEquals(FirmwareBtDump.FORMAT_VERSION, AutoDiagnosticsPolicy.doneVersion(File(logs, "btdump_a")))
    }

    @Test fun `unversioned newest marker makes the automatic dump run again, a current one does not`() {
        val logs = tmp.newFolder("FiorinoLogs")
        marker(logs, "btdump_20260101_000000", "")
        fun current() = AutoDiagnosticsPolicy.isCurrent(
            AutoDiagnosticsPolicy.latestDoneDump(logs)?.let { AutoDiagnosticsPolicy.doneVersion(it) })
        assertFalse(current())
        assertTrue(dump(done = current()))
        marker(logs, "btdump_20260102_000000", FirmwareBtDump.doneMarkerText(1L))
        assertTrue(current())
        assertFalse(dump(done = current()))
        // The newest marker decides: an older current one does not cover a newer unversioned one.
        marker(logs, "btdump_20260103_000000", "")
        assertFalse(current())
    }
}
