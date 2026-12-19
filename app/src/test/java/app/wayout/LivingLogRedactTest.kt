package app.wayout

import app.wayout.engine.LivingLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The export redactor must keep every line valid JSON: quoting
 * around a redacted value is preserved, never dropped. Exact
 * output is asserted, so a shape that breaks quoting fails here
 * instead of in a shared log.
 */
class LivingLogRedactTest {
    @Test
    fun quotedSecretKeepsItsQuotes() {
        val line = """{"cat":"APP","pass":"quick","msg":"ok"}"""
        assertEquals(
            """{"cat":"APP","pass":"[redacted]","msg":"ok"}""",
            LivingLog.redact(line),
        )
    }

    @Test
    fun identityFieldsAndEndpointAreRedacted() {
        val line =
            """{"endpoint":"example.com:443","network":"wifi:HomeNet","host":"example.com"}"""
        val redacted = LivingLog.redact(line)
        assertFalse(redacted.contains("example.com"))
        assertFalse(redacted.contains("HomeNet"))
        assertTrue(redacted.contains(""""endpoint":"[redacted]""""))
    }

    @Test
    fun addressesUuidAndDestinationsAreRedacted() {
        val line =
            """{"msg":"dial tcp:203.0.113.7:443 from 198.51.100.2 id 123e4567-e89b-12d3-a456-426614174000"}"""
        val redacted = LivingLog.redact(line)
        assertFalse(redacted.contains("203.0.113.7"))
        assertFalse(redacted.contains("198.51.100.2"))
        assertFalse(redacted.contains("123e4567"))
        assertTrue(redacted.contains("tcp:[destination]"))
        assertTrue(redacted.contains("[uuid]"))
    }

    @Test
    fun bearerAndUrlUserinfoAreRedacted() {
        val line =
            """{"msg":"Bearer abc123 via https://user:secretpass@example.com/x"}"""
        val redacted = LivingLog.redact(line)
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("secretpass"))
        assertTrue(redacted.contains("Bearer [redacted]"))
    }

    @Test
    fun extraQuoteAfterRedactedIsRepaired() {
        val line =
            """{"cat":"CHAIN","msg":"trace proof failed","host":"[redacted]"","error":"Read timed out"}"""
        assertEquals(
            """{"cat":"CHAIN","msg":"trace proof failed","host":"[redacted]","error":"Read timed out"}""",
            LivingLog.redact(line),
        )
    }

    @Test
    fun tornClosingBraceIsRepaired() {
        val line =
            """{"cat":"CHAIN","name":"Switzerland SS 09","endpoint":"example.com:443""""
        val redacted = LivingLog.redact(line)
        assertTrue(redacted.endsWith("}"))
        assertFalse(redacted.contains("example.com"))
    }

    @Test
    fun manufacturerBrandModelAreRedacted() {
        val line =
            """{"manufacturer":"Xiaomi","brand":"Xiaomi","model":"2506BPN68G"}"""
        val redacted = LivingLog.redact(line)
        assertFalse(redacted.contains("Xiaomi"))
        assertFalse(redacted.contains("2506BPN68G"))
    }

    @Test
    fun hash8IsStableAndHidesValue() {
        assertEquals(LivingLog.hash8("gateway-a"), LivingLog.hash8("gateway-a"))
        assertFalse(LivingLog.hash8("gateway-a") == LivingLog.hash8("gateway-b"))
        assertEquals(8, LivingLog.hash8("gateway-a").length)
        assertEquals("none", LivingLog.hash8(null))
    }

    @Test
    fun clockTimesSurvive() {
        val line = """{"t":"2026-12-17T15:46:36.123","msg":"plain"}"""
        assertEquals(line, LivingLog.redact(line))
    }
}
