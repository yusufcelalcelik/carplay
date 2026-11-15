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
    ) = AutoDiagnosticsPolicy.shouldDump(drive, done, attempted, running, forced)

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

    @Test fun `log starts when a drive appears and not on every check`() {
        assertEquals(LogAction.START, AutoDiagnosticsPolicy.logAction(true, false, false, false, false))
        // Drive stays in and the user switched the writer off: no restart.
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(true, true, false, true, false))
        // Already running (manual switch): no second start.
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(true, false, true, false, true))
    }

    @Test fun `log stops with the drive only when started automatically and not manual`() {
        assertEquals(LogAction.STOP, AutoDiagnosticsPolicy.logAction(false, true, true, true, false))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, true, true, true, true))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, true, true, false, false))
        assertEquals(LogAction.NONE, AutoDiagnosticsPolicy.logAction(false, false, false, true, false))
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
}
