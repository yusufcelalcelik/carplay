package com.andrerinas.openheadunit.connection.bluetooth.usbdongle.hot

import com.andrerinas.openheadunit.btstack.BtStackApi
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BtStackPolicyTest {
    private val p = "com.andrerinas.openheadunit.btstack."
    private val good = "api=${BtStackApi.VERSION}\nbuild=abc123-20260101\n"

    @Test fun apiClassesAndTheirNestedClassesAreShared() {
        assertTrue(BtStackPolicy.isShared(p + "BtStack"))
        assertTrue(BtStackPolicy.isShared(p + "HciTransport\$Listener"))
        assertTrue(BtStackPolicy.isShared(p + "LinkKeyStore\$DefaultImpls"))
        assertTrue(BtStackPolicy.isShared(p + "DebugConsoleSession\$Companion"))
    }

    @Test fun implementationClassesAreNotShared() {
        assertFalse(BtStackPolicy.isShared(p + "BtDongleStack"))
        assertFalse(BtStackPolicy.isShared(p + "BtDongleStack\$Acl"))
        assertFalse(BtStackPolicy.isShared(p + "RfcommChannel"))
        assertFalse(BtStackPolicy.isShared(p + "impl.DefaultBtStackFactory"))
        // A name that merely starts like an API class is not one.
        assertFalse(BtStackPolicy.isShared(p + "BtStackExtras"))
    }

    @Test fun everythingOutsideBtstackIsShared() {
        assertTrue(BtStackPolicy.isShared("java.util.ArrayList"))
        assertTrue(BtStackPolicy.isShared("kotlin.jvm.internal.Intrinsics"))
        assertTrue(BtStackPolicy.isShared("com.andrerinas.openheadunit.btstackish.X"))
    }

    @Test fun sharedListNamesRealClasses() {
        for (n in BtStackPolicy.SHARED) Class.forName(n) // a rename must update the list
    }

    @Test fun apiClassesNeverReferenceImplementationClasses() {
        for (n in BtStackPolicy.SHARED) {
            val c = Class.forName(n)
            val types = ArrayList<Class<*>>()
            c.superclass?.let { types += it }
            types += c.interfaces
            c.declaredFields.forEach { types += it.type }
            c.declaredMethods.forEach { types += it.returnType; types += it.parameterTypes }
            c.declaredConstructors.forEach { types += it.parameterTypes }
            for (t in types) {
                var e: Class<*> = t
                while (e.isArray) e = e.componentType
                assertTrue("${c.name} references implementation class ${e.name}", BtStackPolicy.isShared(e.name))
            }
        }
    }

    @Test fun manifestParsing() {
        val m = BtStackPolicy.parseManifest(good)!!
        assertEquals(BtStackApi.VERSION, m.api); assertEquals("abc123-20260101", m.build)
        assertNull(BtStackPolicy.parseManifest(null))
        assertNull(BtStackPolicy.parseManifest("api=x\nbuild=b"))
        assertNull(BtStackPolicy.parseManifest("api=1\nbuild= "))
        assertNull(BtStackPolicy.parseManifest("build=b"))
    }

    @Test fun rejectChecksDexManifestAndApiVersion() {
        assertNull(BtStackPolicy.reject(good, true))
        assertNotNull(BtStackPolicy.reject(good, false))
        assertNotNull(BtStackPolicy.reject(null, true))
        assertTrue(BtStackPolicy.reject("api=${BtStackApi.VERSION + 1}\nbuild=x", true)!!.contains("API"))
        assertNull(BtStackPolicy.reject("api=7\nbuild=x", true, appApi = 7))
    }

    @Test fun selectionFollowsPresenceAndValidity() {
        assertTrue(BtStackPolicy.select(false, good, true) is BtStackSelection.BuiltIn)
        assertTrue(BtStackPolicy.select(true, "api=99\nbuild=x", true) is BtStackSelection.BuiltIn)
        assertTrue(BtStackPolicy.select(true, good, false) is BtStackSelection.BuiltIn)
        val hot = BtStackPolicy.select(true, good, true) as BtStackSelection.Hot
        assertEquals("abc123-20260101", hot.manifest.build)
    }

    private fun zip(vararg entries: Pair<String, String>): File {
        val f = File.createTempFile("hot", ".jar").apply { deleteOnExit() }
        ZipOutputStream(f.outputStream()).use { z -> for ((n, c) in entries) { z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return f
    }

    @Test fun archiveCheckReadsTheZip() {
        assertNull(BtStackLoader.check(zip("classes.dex" to "dex", BtStackPolicy.MANIFEST_ENTRY to good)))
        assertNotNull(BtStackLoader.check(zip(BtStackPolicy.MANIFEST_ENTRY to good)))
        assertNotNull(BtStackLoader.check(zip("classes.dex" to "dex")))
        assertNotNull(BtStackLoader.check(File.createTempFile("junk", ".jar").apply { writeText("not a zip"); deleteOnExit() }))
    }
}
