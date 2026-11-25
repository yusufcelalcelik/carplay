package com.andrerinas.openheadunit.utils.debug

import org.junit.Assert.*
import org.junit.Test

class DebugHttpTest {
    private fun parse(vararg lines: String) = DebugHttp.parse(lines.toList())

    @Test fun `parses method path query and headers`() {
        val r = parse("get /logs/tail?n=50&pin=1234 HTTP/1.1", "Host: x", "X-Pin: 9999", "")!!
        assertEquals("GET", r.method); assertEquals("/logs/tail", r.path)
        assertEquals("50", r.query["n"]); assertEquals("1234", r.query["pin"])
        assertEquals("9999", r.headers["x-pin"])
    }

    @Test fun `bad request lines are rejected`() {
        assertNull(parse(""))
        assertNull(parse("GET"))
        assertNull(parse("GET nopath HTTP/1.1"))
        assertNull(parse("GET / FTP/1.0"))
    }

    @Test fun `url decoding handles percent plus and broken escapes`() {
        assertEquals("a b", DebugHttp.urlDecode("a+b"))
        assertEquals("a b/ç", DebugHttp.urlDecode("a%20b%2F%C3%A7"))
        assertEquals("100%", DebugHttp.urlDecode("100%"))
        assertEquals("%zz", DebugHttp.urlDecode("%zz"))
        assertEquals(mapOf("a" to "1"), DebugHttp.parseQuery("a=1&a=2"))
        assertEquals(mapOf("flag" to ""), DebugHttp.parseQuery("flag"))
    }

    @Test fun `int parameter is clamped and defaulted`() {
        val r = parse("GET /x?n=999999&m=abc HTTP/1.1")!!
        assertEquals(5000, r.int("n", 10, 1..5000))
        assertEquals(10, r.int("m", 10, 1..5000))
        assertEquals(7, r.int("missing", 7, 1..5000))
    }

    @Test fun `pin header wins over query and both are optional`() {
        assertEquals("1111", DebugHttp.pinAttempt(parse("GET /a?pin=2222 HTTP/1.1", "X-Pin: 1111")!!))
        assertEquals("2222", DebugHttp.pinAttempt(parse("GET /a?pin=2222 HTTP/1.1")!!))
        assertNull(DebugHttp.pinAttempt(parse("GET /a HTTP/1.1")!!))
    }

    @Test fun `pins are four digits with leading zeros`() {
        assertEquals("0007", DebugHttp.newPin(object : java.util.Random() { override fun nextInt(bound: Int) = 7 }))
        repeat(200) { assertTrue(DebugHttp.isValidPin(DebugHttp.newPin())) }
        assertFalse(DebugHttp.isValidPin("123")); assertFalse(DebugHttp.isValidPin("12a4")); assertFalse(DebugHttp.isValidPin(null))
    }

    @Test fun `sse event frames each line with data and ends with a blank line`() {
        assertEquals("data: hello\n\n", DebugHttp.Sse.event("hello"))
        assertEquals("id: 5\ndata: a\ndata: b\ndata: \n\n", DebugHttp.Sse.event("a\r\nb\n", 5))
        assertEquals(": hb\n\n", DebugHttp.Sse.comment("hb"))
        assertEquals(": a b\n\n", DebugHttp.Sse.comment("a\nb"))
    }

    @Test fun `response head has status reason length and close`() {
        val h = DebugHttp.head(403, "text/plain", 3)
        assertTrue(h.startsWith("HTTP/1.1 403 Forbidden\r\n")); assertTrue(h.contains("Content-Length: 3\r\n")); assertTrue(h.endsWith("\r\n\r\n"))
        assertFalse(DebugHttp.head(200, "text/event-stream", null).contains("Content-Length"))
    }

    @Test fun `json escapes and renders nested values`() {
        assertEquals("a\\\"b\\\\c\\n\\u0001", DebugHttp.Json.escape("a\"b\\c\n\u0001"))
        val s = DebugHttp.Json.render(mapOf("a" to 1, "b" to listOf(true, null, "x\"y"), "c" to mapOf("d" to 1.5f), "n" to Float.NaN))
        assertEquals("{\"a\":1,\"b\":[true,null,\"x\\\"y\"],\"c\":{\"d\":1.5},\"n\":null}", s)
    }
}
