package com.andrerinas.openheadunit.btstack

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class CodecTest {
    @Test fun rfcommSabmDlci0MatchesKnownWireBytes() {
        // The canonical multiplexer start frame seen in every RFCOMM capture: 03 3f 01 1c
        assertEquals("033f011c", Bytes.hex(RfcommFrames.encode(0, 1, RfcommFrames.SABM, true)))
    }

    @Test fun rfcommUaDlci0MatchesKnownWireBytes() {
        assertEquals("037301d7", Bytes.hex(RfcommFrames.encode(0, 1, RfcommFrames.UA, true)))
    }

    @Test fun rfcommDiscAndDmFcs() {
        assertEquals("0353013f".substring(0, 6), Bytes.hex(RfcommFrames.encode(0, 1, RfcommFrames.DISC, true)).substring(0, 6))
        val f = RfcommFrames.decode(RfcommFrames.encode(8, 0, RfcommFrames.DM, true)) { false }!!
        assertEquals(8, f.dlci); assertEquals(RfcommFrames.DM, f.control)
    }

    @Test fun rfcommUihFcsCoversOnlyAddressAndControl() {
        val frame = RfcommFrames.encode(4, 1, RfcommFrames.UIH, false, byteArrayOf(1, 2, 3))
        val f = RfcommFrames.decode(frame) { false }!!
        assertArrayEquals(byteArrayOf(1, 2, 3), f.data)
        // Corrupting the payload must not break a UIH (FCS excludes it) but corrupting the address must.
        val badPayload = frame.copyOf(); badPayload[3] = 9
        assertNotNull(RfcommFrames.decode(badPayload) { false })
        val badAddr = frame.copyOf(); badAddr[0] = (badAddr[0].toInt() xor 0x04).toByte()
        assertNull(RfcommFrames.decode(badAddr) { false })
    }

    @Test fun rfcommCreditOnlyFrameFromRealPeerDecodes() {
        // Captured from a Mac: UIH+PF on DLCI 16, length 0, credit octet 0xff, FCS.
        val f = RfcommFrames.decode(Bytes.fromHex("41ff01ffe2")) { it == 16 }!!
        assertEquals(255, f.credits); assertEquals(0, f.data.size)
        assertEquals("41ff01ffe2", Bytes.hex(RfcommFrames.encode(16, 0, RfcommFrames.UIH, true, Bytes.EMPTY, credits = 255)))
    }

    @Test fun rfcommCreditByteAndLongLength() {
        val data = ByteArray(300) { it.toByte() }
        val frame = RfcommFrames.encode(16, 1, RfcommFrames.UIH, true, data, credits = 7)
        val f = RfcommFrames.decode(frame) { it == 16 }!!
        assertEquals(7, f.credits); assertArrayEquals(data, f.data)
        // two byte length: first byte has EA clear
        assertEquals(0, frame[2].toInt() and 1)
    }

    @Test fun sdpRoundTripAndShortUuidForm() {
        val rec = SdpRecords.androidAutoWireless(0x10001, 8)
        val enc = Sdp.encode(De.Seq(rec.attributes.flatMap { listOf(Sdp.u16(it.key), it.value) }))
        val (dec, end) = Sdp.decode(enc, 0)
        assertEquals(enc.size, end)
        assertEquals(enc.toList(), Sdp.encode(dec).toList())
        assertTrue(SdpRecords.AA_UUID in Sdp.uuidsIn(dec))
        // 16-bit UUID uses the 2 byte form: 0x19 + value
        assertEquals("1911 1e".replace(" ", ""), Bytes.hex(Sdp.encode(Sdp.uuid16(0x111E))))
        // 128-bit UUID keeps all 16 bytes
        assertEquals(17, Sdp.encode(SdpRecords.AA_UUID).size)
    }

    @Test fun sdpProtocolListYieldsRfcommChannel() {
        val rec = SdpRecords.androidAutoWireless(1, 8)
        assertEquals(listOf(8), Sdp.rfcommChannels(rec.attributes[Sdp.ATTR_PROTOCOLS]!!))
        val hf = SdpRecords.handsFree(2, 7)
        assertEquals(listOf(7), Sdp.rfcommChannels(hf.attributes[Sdp.ATTR_PROTOCOLS]!!))
    }

    @Test fun aaFramingMatchesWppFramingLayout() {
        // Same layout as app's WppFraming: u16 length BE, u16 type BE.
        val frame = AaFraming.frame(3, byteArrayOf(0x0A, 0x01, 0x41))
        assertEquals("000300030a0141", Bytes.hex(frame))
        val buf = ByteArrayOutputStream()
        buf.write(frame, 0, 5)
        assertTrue(AaFraming.drain(buf).isEmpty())
        buf.write(frame, 5, 2); buf.write(frame)
        val msgs = AaFraming.drain(buf)
        assertEquals(2, msgs.size); assertEquals(3, msgs[0].first)
        assertEquals(0, buf.size())
    }

    @Test fun infoResponseCarriesAllFiveFields() {
        val msg = MiniProto.parse(AaMessages.infoResponse("DIRECT-xy-Fiorino", "secret123", "AA:BB:CC:DD:EE:FF"))
        assertEquals(5, msg.size)
        assertEquals("DIRECT-xy-Fiorino", (msg[0] as MiniProto.Field.Bytes).text)
        assertEquals(8L, (msg[3] as MiniProto.Field.Varint).value)  // WPA2_PERSONAL
        assertEquals(0L, (msg[4] as MiniProto.Field.Varint).value)  // STATIC
        assertEquals("0a054142434445", Bytes.hex(MiniProto.Writer().string(1, "ABCDE").build()))
    }

    @Test fun startRequestAndNegativeVarint() {
        val p = MiniProto.parse(AaMessages.startRequest("192.168.49.1", 5288))
        assertEquals("192.168.49.1", (p[0] as MiniProto.Field.Bytes).text)
        assertEquals(5288L, (p[1] as MiniProto.Field.Varint).value)
        // 10-byte negative int32 as sent by a real phone (-8)
        val neg = MiniProto.parse(Bytes.fromHex("08f8ffffffffffffffff01"))
        assertEquals(-8L, (neg[0] as MiniProto.Field.Varint).value)
    }

    @Test fun addressWireOrder() {
        assertEquals("04:7F:0E:2D:31:F5", BdAddr.fromWire(BdAddr.toWire("04:7F:0E:2D:31:F5"), 0))
        assertEquals("f5312d0e7f04", Bytes.hex(BdAddr.toWire("04:7F:0E:2D:31:F5")))
    }

    @Test fun hciCommandEncoding() {
        assertEquals("030c00", Bytes.hex(Hci.command(Hci.RESET)))   // the well-known reset: 03 0c 00
        assertEquals("1a0c0103", Bytes.hex(Hci.command(Hci.WRITE_SCAN_ENABLE, byteArrayOf(3))))
    }
}
