package com.andrerinas.openheadunit.utils.ota

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class OtaLogicTest {
    @Test fun `names are sanitized and end in apk`() {
        assertEquals("a.apk", OtaLogic.sanitizeName("a.apk"))
        assertEquals("update.apk", OtaLogic.sanitizeName(null))
        assertEquals("update.apk", OtaLogic.sanitizeName("../.."))
        assertEquals("passwd.apk", OtaLogic.sanitizeName("../../etc/passwd"))
        assertEquals("my_app_1.apk", OtaLogic.sanitizeName("my app 1"))
        assertTrue(OtaLogic.sanitizeName("x".repeat(500)).length <= 68)
    }

    @Test fun `length checks`() {
        assertEquals(411, OtaLogic.checkLength(null)!!.code)
        assertEquals(400, OtaLogic.checkLength(0)!!.code)
        assertEquals(413, OtaLogic.checkLength(OtaLogic.MAX_BYTES + 1)!!.code)
        assertNull(OtaLogic.checkLength(OtaLogic.MAX_BYTES))
    }

    @Test fun `receive streams, hashes and stops at the length`() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val r = OtaLogic.receive(ByteArrayInputStream(data + byteArrayOf(9, 9)), out, data.size.toLong())
        assertEquals(data.size.toLong(), r.bytes)
        assertArrayEquals(data, out.toByteArray())
        assertEquals(MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, r.sha256)
    }

    @Test fun `short body and oversize are rejected`() {
        val e = assertThrows(OtaLogic.UploadException::class.java) {
            OtaLogic.receive(ByteArrayInputStream(ByteArray(10)), ByteArrayOutputStream(), 20)
        }
        assertEquals(400, e.code)
        val e2 = assertThrows(OtaLogic.UploadException::class.java) {
            OtaLogic.receive(ByteArrayInputStream(ByteArray(10)), ByteArrayOutputStream(), 10, maxBytes = 5)
        }
        assertEquals(413, e2.code)
    }

    @Test fun `signatures must match as sets and not be empty`() {
        val a = byteArrayOf(1, 2); val b = byteArrayOf(3)
        assertTrue(OtaLogic.signaturesMatch(listOf(a, b), listOf(b, a)))
        assertFalse(OtaLogic.signaturesMatch(listOf(a), listOf(b)))
        assertFalse(OtaLogic.signaturesMatch(listOf(a), listOf(a, b)))
        assertFalse(OtaLogic.signaturesMatch(emptyList(), emptyList()))
    }

    @Test fun `update message only when build changed`() {
        assertNull(OtaLogic.updateMessage(null, "142/x/1"))
        assertNull(OtaLogic.updateMessage("142/x/1", "142/x/1"))
        assertEquals("OTA: updated from 142/x/1 to 142/y/2", OtaLogic.updateMessage("142/x/1", "142/y/2"))
    }

    @Test fun `accessibility setting lookup handles short class names`() {
        val c = "com.p/com.p.ota.Svc"
        assertTrue(OtaLogic.serviceListed("a/b.C:$c", c))
        assertTrue(OtaLogic.serviceListed("com.p/.Svc", "com.p/com.p.Svc"))
        assertFalse(OtaLogic.serviceListed("", c))
        assertFalse(OtaLogic.serviceListed(null, c))
        assertFalse(OtaLogic.serviceListed("other/x.Y", c))
    }

    @Test fun `pending window expires after the timeout`() {
        var now = 1000L
        val w = OtaPendingWindow(180_000) { now }
        assertFalse(w.active)
        w.arm(); assertTrue(w.active)
        now += 179_000; assertTrue(w.active)
        now += 2_000; assertFalse(w.active)
        w.arm(); w.clear(); assertFalse(w.active)
    }

    @Test fun `matcher accepts installer buttons only`() {
        val p = "com.android.packageinstaller"
        assertTrue(InstallerButtonMatcher.matches(p, "com.android.packageinstaller:id/ok_button", "Install"))
        assertTrue(InstallerButtonMatcher.matches(p, null, "Yükle"))
        assertTrue(InstallerButtonMatcher.matches(p, null, "TAMAM"))
        assertTrue(InstallerButtonMatcher.matches(p, null, "Aç"))
        assertTrue(InstallerButtonMatcher.matches(p, "x:id/done_button", "Done"))
        assertFalse(InstallerButtonMatcher.matches(p, "x:id/cancel_button", "Cancel"))
        assertFalse(InstallerButtonMatcher.matches(p, "x:id/ok_button", "İptal"))
        assertFalse(InstallerButtonMatcher.matches(p, null, "Uninstall"))
        assertFalse(InstallerButtonMatcher.matches("com.evil.app", "x:id/ok_button", "Install"))
        assertFalse(InstallerButtonMatcher.matches(null, null, "Install"))
        assertFalse(InstallerButtonMatcher.matches(p, null, "Wi-Fi"))
    }
}
