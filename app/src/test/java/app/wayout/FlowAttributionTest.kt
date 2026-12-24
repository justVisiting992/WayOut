// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.FlowAttribution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowAttributionTest {
    @Test
    fun flowFirstThenClaimAttributesFifo() {
        val c = FlowAttribution.Correlator()
        assertNull(
            c.offerFlow(
                FlowAttribution.FlowEvent("tcp", "1.2.3.4", 443, 101, 1_000),
                1_000,
            ),
        )
        assertNull(
            c.offerFlow(
                FlowAttribution.FlowEvent("tcp", "1.2.3.4", 443, 102, 1_100),
                1_100,
            ),
        )
        assertEquals(
            101,
            c.offerClaim(
                FlowAttribution.TapClaim("a", "tcp", "1.2.3.4", 443, 1_200),
                1_200,
            ),
        )
        assertEquals(
            102,
            c.offerClaim(
                FlowAttribution.TapClaim("b", "tcp", "1.2.3.4", 443, 1_300),
                1_300,
            ),
        )
    }

    @Test
    fun claimFirstThenFlowAttributes() {
        val c = FlowAttribution.Correlator()
        assertNull(
            c.offerClaim(
                FlowAttribution.TapClaim("a", "udp", "8.8.8.8", 53, 1_000),
                1_000,
            ),
        )
        assertEquals(
            "a",
            c.offerFlow(
                FlowAttribution.FlowEvent("udp", "8.8.8.8", 53, 103, 1_500),
                1_500,
            ),
        )
    }

    @Test
    fun windowExpiryAndProtocolMismatchStayUnknown() {
        val c = FlowAttribution.Correlator(windowMs = 5_000)
        c.offerFlow(
            FlowAttribution.FlowEvent("tcp", "1.2.3.4", 443, 101, 0),
            0,
        )
        assertNull(
            c.offerClaim(
                FlowAttribution.TapClaim("a", "udp", "1.2.3.4", 443, 100),
                100,
            ),
        )
        assertNull(
            c.offerClaim(
                FlowAttribution.TapClaim("b", "tcp", "1.2.3.4", 443, 6_000),
                6_000,
            ),
        )
    }

    @Test
    fun totalsSurviveHistoryEvictionAndUnknownSeparate() {
        val totals = FlowAttribution.Totals()
        totals.foldClosed(101, 1_000, 2_000)
        totals.foldClosed(101, 500, 500)
        totals.foldClosed(FlowAttribution.UNKNOWN_UID, 10, 20)
        val snapshot = totals.snapshot(
            listOf(Triple(101, 100L, 200L), Triple(102, 7L, 8L)),
        ).associateBy { it.uid }
        assertEquals(1_600L, snapshot[101]?.sentBytes)
        assertEquals(2_700L, snapshot[101]?.receivedBytes)
        assertEquals(10L, snapshot[FlowAttribution.UNKNOWN_UID]?.sentBytes)
        assertEquals(7L, snapshot[102]?.sentBytes)
        totals.clear()
        assertTrue(totals.snapshot(emptyList()).isEmpty())
    }

    @Test
    fun lanFilterClassifiesOnlyLanLiterals() {
        assertTrue(FlowAttribution.isLanDestination("255.255.255.255"))
        assertTrue(FlowAttribution.isLanDestination("192.168.1.7"))
        assertTrue(FlowAttribution.isLanDestination("10.0.0.5"))
        assertTrue(FlowAttribution.isLanDestination("224.0.0.251"))
        assertTrue(FlowAttribution.isLanDestination("fe80::1"))
        assertFalse(FlowAttribution.isLanDestination("8.8.8.8"))
        assertFalse(FlowAttribution.isLanDestination("198.18.172.232"))
        assertFalse(FlowAttribution.isLanDestination("example.com"))
        assertFalse(FlowAttribution.isLanDestination(""))
    }

    private fun dnsResponse(name: String, address: ByteArray, ttl: Int): ByteArray {
        val labels = name.split('.')
        val question = ArrayList<Byte>()
        for (label in labels) {
            question.add(label.length.toByte())
            label.forEach { question.add(it.code.toByte()) }
        }
        question.add(0)
        val qtype = if (address.size == 4) 1 else 28
        question.add((qtype shr 8).toByte()); question.add(qtype.toByte())
        question.add(0); question.add(1)
        val header = byteArrayOf(
            0, 1, -127, -128, 0, 1, 0, 1, 0, 0, 0, 0,
        )
        val answer = ArrayList<Byte>()
        answer.add(0xc0.toByte()); answer.add(12)
        answer.add((qtype shr 8).toByte()); answer.add(qtype.toByte())
        answer.add(0); answer.add(1)
        answer.add((ttl shr 24).toByte()); answer.add((ttl shr 16).toByte())
        answer.add((ttl shr 8).toByte()); answer.add(ttl.toByte())
        answer.add((address.size shr 8).toByte()); answer.add(address.size.toByte())
        address.forEach { answer.add(it) }
        return header + question.toByteArray() + answer.toByteArray()
    }

    @Test
    fun dnsAnswerMapsFakePoolAddressToNameWithTtl() {
        val map = FlowAttribution.DnsNameMap()
        val message = dnsResponse(
            "example.com",
            byteArrayOf(198.toByte(), 18, 1, 2),
            ttl = 60,
        )
        map.observe(message, message.size, nowMs = 1_000)
        assertEquals("example.com", map.lookup("198.18.1.2", 2_000))
        assertNull(map.lookup("198.18.1.2", 62_000))
    }

    @Test
    fun dnsParserFailsClosedOnGarbage() {
        val map = FlowAttribution.DnsNameMap()
        map.observe(byteArrayOf(1, 2, 3), 3, 0)
        map.observe(ByteArray(64) { 0xff.toByte() }, 64, 0)
        val query = dnsResponse("a.b", byteArrayOf(1, 2, 3, 4), 60)
        query[2] = 0 // clear response bit: a query, not an answer
        map.observe(query, query.size, 0)
        assertNull(map.lookup("1.2.3.4", 0))
        // Compression loop must not hang or map.
        val loop = dnsResponse("a.b", byteArrayOf(1, 2, 3, 4), 60)
        val answerStart = loop.size - 16
        loop[answerStart] = 0xc0.toByte()
        loop[answerStart + 1] = answerStart.toByte()
        map.observe(loop, loop.size, 0)
        assertNull(map.lookup("1.2.3.4", 0))
    }
}
