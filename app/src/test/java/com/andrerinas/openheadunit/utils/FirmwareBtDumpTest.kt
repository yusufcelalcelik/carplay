package com.andrerinas.openheadunit.utils

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FirmwareBtDumpTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Sample<T : Number>(private val secret: String, @Suppress("unused") val items: List<T>) {
        @Suppress("unused") private fun hidden(x: Int): Map<String, T>? = null
        @Suppress("unused") protected fun guarded() {}
    }

    @Test fun `package filter matches any keyword case-insensitively`() {
        assertTrue(FirmwareBtDump.matchesPackage("android.microntek.mtcser"))
        assertTrue(FirmwareBtDump.matchesPackage("com.android.Bluetooth"))
        assertTrue(FirmwareBtDump.matchesPackage("com.hct.carkit"))
        assertTrue(FirmwareBtDump.matchesPackage("com.goc.service"))
        assertTrue(FirmwareBtDump.matchesPackage("com.vendor.SYNC"))
        assertFalse(FirmwareBtDump.matchesPackage("com.android.calculator2"))
        assertFalse(FirmwareBtDump.matchesPackage("com.example.maps"))
    }

    @Test fun `name token filters`() {
        assertTrue(FirmwareBtDump.nameContainsAny("libbluetooth_jni.so", FirmwareBtDump.LIB_DIR_TOKENS))
        assertTrue(FirmwareBtDump.nameContainsAny("GOC_tool", FirmwareBtDump.LIB_DIR_TOKENS))
        assertFalse(FirmwareBtDump.nameContainsAny("libc.so", FirmwareBtDump.LIB_DIR_TOKENS))
        assertTrue(FirmwareBtDump.nameContainsAny("bt_stack.conf", FirmwareBtDump.COPY_NAME_TOKENS))
        assertTrue(FirmwareBtDump.nameContainsAny("libmtcutils.so", FirmwareBtDump.COPY_NAME_TOKENS))
        // "bt" alone is for the listing; copies need "bt_".
        assertFalse(FirmwareBtDump.nameContainsAny("abtool", FirmwareBtDump.COPY_NAME_TOKENS))
    }

    @Test fun `dev filter keeps tty goc and bt nodes only`() {
        assertTrue(FirmwareBtDump.matchesDevName("ttyS1"))
        assertTrue(FirmwareBtDump.matchesDevName("goc0"))
        assertTrue(FirmwareBtDump.matchesDevName("btusb"))
        assertFalse(FirmwareBtDump.matchesDevName("null"))
        assertFalse(FirmwareBtDump.matchesDevName("mtd0"))
    }

    @Test fun `framework artifacts need the extension and a framework or services name`() {
        assertTrue(FirmwareBtDump.isFrameworkArtifact("framework.odex"))
        assertTrue(FirmwareBtDump.isFrameworkArtifact("services.vdex"))
        assertTrue(FirmwareBtDump.isFrameworkArtifact("boot-framework.oat"))
        assertTrue(FirmwareBtDump.isFrameworkArtifact("BOOT-FRAMEWORK.ART"))
        assertFalse(FirmwareBtDump.isFrameworkArtifact("boot.oat"))
        assertFalse(FirmwareBtDump.isFrameworkArtifact("framework.jar"))
        assertFalse(FirmwareBtDump.isFrameworkArtifact("telephony-common.odex"))
    }

    @Test fun `destination mirrors the absolute path`() {
        val root = tmp.newFolder("files")
        assertEquals(File(root, "system/framework/framework.jar"),
            FirmwareBtDump.mirrorDestination(root, "/system/framework/framework.jar"))
        assertEquals(File(root, "system/lib/libbt.so"), FirmwareBtDump.mirrorDestination(root, "//system/./lib//libbt.so"))
    }

    @Test fun `destination rejects traversal and non absolute paths`() {
        val root = tmp.newFolder("files")
        assertNull(FirmwareBtDump.mirrorDestination(root, "/system/../etc/passwd"))
        assertNull(FirmwareBtDump.mirrorDestination(root, "/.."))
        assertNull(FirmwareBtDump.mirrorDestination(root, "system/lib/x.so"))
        assertNull(FirmwareBtDump.mirrorDestination(root, ""))
        assertNull(FirmwareBtDump.mirrorDestination(root, "/"))
        assertNull(FirmwareBtDump.mirrorDestination(root, "/system/lib/x\u0000.so"))
        // A name that merely contains dots is fine.
        assertNotNull(FirmwareBtDump.mirrorDestination(root, "/system/lib/..hidden"))
        assertNotNull(FirmwareBtDump.mirrorDestination(root, "/system/lib/a..b.so"))
    }

    @Test fun `budget enforces the per-file and total caps`() {
        val b = FirmwareBtDump.SizeBudget(perFileCap = 100, totalCap = 250)
        assertNull(b.check(100))
        assertNotNull(b.check(101))
        assertNotNull(b.check(-1))
        b.commit(100); b.commit(100)
        assertEquals(200, b.used)
        assertNull(b.check(50))
        assertNotNull(b.check(51))
        b.commit(50)
        assertNotNull(b.check(1))
    }

    @Test fun `default budget uses the documented limits`() {
        val b = FirmwareBtDump.SizeBudget()
        assertEquals(60L * 1024 * 1024, b.perFileCap)
        assertEquals(250L * 1024 * 1024, b.totalCap)
        assertNull(b.check(60L * 1024 * 1024))
        assertNotNull(b.check(60L * 1024 * 1024 + 1))
    }

    @Test fun `class dump lists non-public members with generic signatures`() {
        val text = FirmwareBtDump.formatClassDump(Sample::class.java)
        assertTrue(text, text.contains("CLASS "))
        assertTrue(text, text.contains("Sample"))
        assertTrue(text, text.contains("CONSTRUCTORS (1)"))
        assertTrue(text, text.contains("private final java.lang.String"))
        assertTrue(text, text.contains("secret"))
        assertTrue(text, text.contains("private final java.util.Map<java.lang.String, T> ") && text.contains("hidden(int)"))
        assertTrue(text, text.contains("protected final void") && text.contains("guarded()"))
        assertTrue(text, text.contains("superclass: java.lang.Object"))
    }

    @Test fun `class dump of an interface reports its super interfaces`() {
        val text = FirmwareBtDump.formatClassDump(java.util.List::class.java)
        assertTrue(text, text.contains("interface"))
        assertTrue(text, text.contains("java.util.Collection<E>"))
        assertTrue(text, text.contains("METHODS ("))
    }

    @Test fun `class dump is stable across runs`() {
        assertEquals(FirmwareBtDump.formatClassDump(Sample::class.java), FirmwareBtDump.formatClassDump(Sample::class.java))
    }

    @Test fun `done marker text carries the version and parses back`() {
        val text = FirmwareBtDump.doneMarkerText(99L)
        assertEquals(FirmwareBtDump.FORMAT_VERSION, FirmwareBtDump.parseDoneVersion(text))
        assertNull(FirmwareBtDump.parseDoneVersion(""))
        assertNull(FirmwareBtDump.parseDoneVersion("done 1700000000000\n"))
        assertNull(FirmwareBtDump.parseDoneVersion("0\n"))
        assertEquals(7, FirmwareBtDump.parseDoneVersion(" 7 \ndone 1\n"))
    }

    @Test fun `copy verification needs the exact byte count`() {
        assertNull(FirmwareBtDump.verifyCopy(10, 10))
        assertNull(FirmwareBtDump.verifyCopy(0, 0))
        assertEquals("copied 0 of 4096 bytes", FirmwareBtDump.verifyCopy(4096, 0))
    }

    @Test fun `copyStream returns the bytes written and honours the cap`() {
        val dest = tmp.newFile("out.bin")
        val data = ByteArray(200_000) { it.toByte() }
        assertEquals(200_000L, FirmwareBtDump.copyStream(data.inputStream(), dest, 1_000_000L))
        assertEquals(200_000L, dest.length())
        assertThrows(java.io.IOException::class.java) {
            FirmwareBtDump.copyStream(data.inputStream(), dest, 1000L)
        }
        val empty = tmp.newFile("empty.bin")
        assertEquals(0L, FirmwareBtDump.copyStream(ByteArray(0).inputStream(), empty, 10L))
    }

    @Test fun `process filter matches the vendor tokens case-insensitively and skips empty command lines`() {
        assertTrue(FirmwareBtDump.matchesProcess("/system/bin/gocsdk"))
        assertTrue(FirmwareBtDump.matchesProcess("com.android.Bluetooth"))
        assertTrue(FirmwareBtDump.matchesProcess("android.microntek.mtcser"))
        assertTrue(FirmwareBtDump.matchesProcess("/system/bin/sdsdk --daemon"))
        assertFalse(FirmwareBtDump.matchesProcess("/system/bin/surfaceflinger"))
        assertFalse(FirmwareBtDump.matchesProcess(""))
        assertFalse(FirmwareBtDump.matchesProcess("   "))
    }

    @Test fun `socket probe addresses and lists`() {
        assertEquals(listOf("goc_spp", "goc_rfcom", "goc_serial", "bt_spp"), FirmwareBtDump.SOCKET_NAMES)
        assertEquals(listOf("RESERVED", "ABSTRACT", "FILESYSTEM"), FirmwareBtDump.SOCKET_NAMESPACES)
        assertEquals("/dev/socket/goc_spp", FirmwareBtDump.socketAddressName("FILESYSTEM", "goc_spp"))
        assertEquals("goc_spp", FirmwareBtDump.socketAddressName("RESERVED", "goc_spp"))
        assertEquals("bt_spp", FirmwareBtDump.socketAddressName("ABSTRACT", "bt_spp"))
    }

    @Test fun `ls line names`() {
        assertEquals("ttyS1", FirmwareBtDump.lsEntryName("crw-rw---- system   system    252,   1 2020-01-01 00:00 ttyS1"))
        assertEquals("goc_spp", FirmwareBtDump.lsEntryName("srw-rw---- bluetooth bluetooth          2020-01-01 00:00 goc_spp"))
        assertEquals("btnode", FirmwareBtDump.lsEntryName("lrwxrwxrwx root root 2020-01-01 00:00 btnode -> /dev/x"))
        assertNull(FirmwareBtDump.lsEntryName("total 12"))
        assertNull(FirmwareBtDump.lsEntryName(""))
    }
}
