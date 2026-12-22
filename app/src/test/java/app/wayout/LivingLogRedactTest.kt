// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.LivingLog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The export redactor is structural: a line is parsed as strict JSON,
 * redacted recursively and re-encoded, so every exported line is valid
 * JSON by construction and no secret shape survives. Raw text is
 * scrubbed delimiter-aware, including at the very end of the string.
 * Candidate names, SNI, fingerprint kind, country and timing are
 * evidence, not secrets, and must survive.
 *
 * Families: secret shapes (quoted, expanded and recursive
 * keys, identity and endpoint fields, basic auth, cookies,
 * proxy links keeping scheme only, addresses, UUIDs, PEM
 * and long base64, device maker and model) never survive,
 * including escaped quotes, nested escaped JSON and secrets
 * at the very end of the string. Evidence shapes (candidate
 * SNI, fingerprint, country, timing, clock times) do
 * survive. Export shape: unparseable and oversize lines
 * become markers, the strict JSON validator rejects torn
 * shapes, pseudonyms are salted HMAC, build lines cap
 * fields and bytes and rename reserved or duplicate keys,
 * rotation keeps the newest whole lines, and the export
 * budget counts header and marker. Chatter gate dedupes
 * and refills, and the priority queue evicts chatter for
 * incident lines.
 * evidence, not secrets, and must survive.
 */
class LivingLogRedactTest {

    private fun assertValidJson(text: String) {
        assertTrue("not strict JSON: $text", LivingLog.isValidJson(text))
    }

    private fun assertAbsent(text: String, vararg secrets: String) {
        for (secret in secrets) {
            assertFalse("leaked $secret in $text", text.contains(secret))
        }
    }

    @Test
    fun quotedSecretKeepsItsQuotesAndValidity() {
        val line = """{"cat":"APP","pass":"quick","msg":"ok"}"""
        val redacted = LivingLog.redact(line)
        assertEquals("""{"cat":"APP","pass":"[redacted]","msg":"ok"}""", redacted)
        assertValidJson(redacted)
    }

    @Test
    fun identityFieldsAndEndpointAreRedacted() {
        val line =
            """{"endpoint":"example.com:443","network":"wifi:HomeNet","host":"example.com"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "example.com", "HomeNet")
        assertTrue(redacted.contains(""""endpoint":"[redacted]""""))
        assertTrue(redacted.contains(""""network":"wifi:[redacted]""""))
        assertValidJson(redacted)
    }

    @Test
    fun expandedKeysAreRedactedRecursively() {
        val line = """{"passphrase":"p1secret","pwd":"p2secret","api_key":"k3secret",""" +
            """"key":"k4secret","cookie":"c5secret","session":"s6secret",""" +
            """"username":"u7secret","peer":"203.0.113.9:443","gateway":"gw8.example.com",""" +
            """"target":"t9.example.com","url":"https://u10.example.com/x",""" +
            """"link":"l11.example.com","ip":"198.51.100.9","ssidName":"HomeNet12",""" +
            """"nested":{"deep":[{"password":"p13secret","host":"h14.example.com"}]},""" +
            """"pbk":"pbk15secret","sid":"sid16secret","shortId":"sid17secret"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(
            redacted, "p1secret", "p2secret", "k3secret", "k4secret", "c5secret",
            "s6secret", "u7secret", "203.0.113.9", "gw8.example.com",
            "t9.example.com", "u10.example.com", "l11.example.com",
            "198.51.100.9", "HomeNet12", "p13secret", "h14.example.com",
            "pbk15secret", "sid16secret", "sid17secret",
        )
        assertValidJson(redacted)
    }

    @Test
    fun candidateSniFingerprintCountryTimingSurvive() {
        val line = """{"name":"Switzerland SS 09","sni":"chatgpt.com",""" +
            """"serverName":"grok.com","fingerprint":"chrome","fp":"firefox",""" +
            """"country":"CH","loc":"NL","carrier":"h3","entryRttMs":"123",""" +
            """"target":"4","peer":"pinned","peerDemoted":"false",""" +
            """"tokenCount":"7","ip":"203.x.x.x","t":"2026-12-17T15:46:36.123"}"""
        val redacted = LivingLog.redact(line)
        assertEquals(line, redacted)
        assertValidJson(redacted)
    }

    @Test
    fun escapedQuoteInsideIdentityValueDoesNotLeakTail() {
        val line = """{"host":"exa\"mple-secret.com","msg":"ok"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "mple-secret", "exa")
        assertValidJson(redacted)
        // The same shape in raw, unparsed text.
        val raw = LivingLog.redact("""dial failed "host":"exa\"mple-secret.com" retry""")
        assertAbsent(raw, "mple-secret")
    }

    @Test
    fun nestedEscapedJsonIsRedacted() {
        val line = """{"msg":"payload {\"password\":\"nested-secret\",\"sni\":\"chatgpt.com\"} end"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "nested-secret")
        assertTrue(redacted.contains("chatgpt.com"))
        assertValidJson(redacted)
        val whole = """{"config":"{\"trojan\":\"x\",\"auth\":\"whole-secret\"}"}"""
        val redactedWhole = LivingLog.redact(whole)
        assertAbsent(redactedWhole, "whole-secret")
        assertValidJson(redactedWhole)
    }

    @Test
    fun secretsAtEndOfStringAreCaught() {
        assertAbsent(LivingLog.redact("login failed password=hunter2secret"), "hunter2secret")
        assertAbsent(LivingLog.redact("login failed password hunter2secret"), "hunter2secret")
        assertAbsent(LivingLog.redact("auth Bearer abc123secret"), "abc123secret")
        assertAbsent(LivingLog.redact("token: toksecret99"), "toksecret99")
        assertAbsent(LivingLog.redact("dial host: secret-host.example.com"), "secret-host")
        assertAbsent(LivingLog.redact("dial host secret-host.example.com"), "secret-host")
        assertAbsent(LivingLog.redact("secret is shhsecret"), "shhsecret")
        val line = """{"msg":"failed password=hunter2secret"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "hunter2secret")
        assertValidJson(redacted)
    }

    @Test
    fun basicAuthAndCookieAreRedacted() {
        val basic = LivingLog.redact("Authorization: Basic dXNlcjpwYXNz1234")
        assertAbsent(basic, "dXNlcjpwYXNz1234")
        val standalone = LivingLog.redact("sent Basic dXNlcjpwYXNz1234 upstream")
        assertAbsent(standalone, "dXNlcjpwYXNz1234")
        val cookie = LivingLog.redact("Cookie: session=cookiesecret; theme=darksecret")
        assertAbsent(cookie, "cookiesecret", "darksecret")
        // Prose is not a credential.
        assertEquals("basic auth failed", LivingLog.redact("basic auth failed"))
        assertEquals("bearer token expired", LivingLog.redact("bearer token expired"))
    }

    @Test
    fun proxyLinksKeepSchemeOnly() {
        val links = listOf(
            "trojan://trojansecret@trojan.example.com:443#Name" to "trojansecret",
            "hysteria2://hysecret@hy.example.com:443?insecure=1" to "hysecret",
            "ss://c3NzZWNyZXQ@ss.example.com:8388#Name" to "c3NzZWNyZXQ",
            "vless://123e4567-e89b-12d3-a456-426614174000@vless.example.com:443" +
                "?security=reality&pbk=pbksecretvalue&sid=sidsecret#Name" to "pbksecretvalue",
            "vmess://eyJ2IjoiMiIsInBzIjoiIn0tdm1lc3NzZWNyZXQ=" to "eyJ2IjoiMiIsInBzIjoiIn0tdm1lc3NzZWNyZXQ=",
            "https://sub.example.com/subscription/subsecret-token?x=1" to "subsecret-token",
        )
        for ((link, secret) in links) {
            val redacted = LivingLog.redact("candidate $link ready")
            assertAbsent(redacted, secret, "example.com")
            assertTrue(redacted.contains("://[redacted]"))
        }
        val line = """{"msg":"vless://uuid@vless.example.com:443?pbk=pbksecretvalue&sid=sidsecret"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "pbksecretvalue", "sidsecret", "vless.example.com")
        assertValidJson(redacted)
    }

    @Test
    fun peerDestinationSsidFreeText() {
        assertAbsent(LivingLog.redact("peer 203.0.113.7:443 greeted"), "203.0.113.7")
        assertAbsent(LivingLog.redact("peer=gw.example.com greeted"), "gw.example.com")
        assertAbsent(LivingLog.redact("--peer 203.0.113.7 scan"), "203.0.113.7")
        assertAbsent(
            LivingLog.redact("destination secret.example.com:443 refused"),
            "secret.example.com",
        )
        assertAbsent(LivingLog.redact("gateway: gw.example.com down"), "gw.example.com")
        val ssid = LivingLog.redact("connected ssid: My Home Net, channel 6")
        assertAbsent(ssid, "My Home Net")
        assertTrue(ssid.contains("channel 6"))
        assertAbsent(LivingLog.redact("ssid My Home Net"), "My Home Net")
        // Engine enums and prose survive.
        assertEquals(
            "subscription: https://[redacted]",
            LivingLog.redact("subscription: https://sub.example.com/sub/abcsecret"),
        )
        assertAbsent(LivingLog.redact("gateway [2001:db8::5]:443 down"), "2001:db8")
        assertEquals("peer pinned lead", LivingLog.redact("peer pinned lead"))
        assertEquals("gateway moved since greeting", LivingLog.redact("gateway moved since greeting"))
    }

    @Test
    fun addressesUuidAndDestinationsAreRedacted() {
        val line =
            """{"msg":"dial tcp:203.0.113.7:443 from 198.51.100.2 id 123e4567-e89b-12d3-a456-426614174000"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "203.0.113.7", "198.51.100.2", "123e4567")
        assertTrue(redacted.contains("tcp:[destination]"))
        assertTrue(redacted.contains("[uuid]"))
        assertValidJson(redacted)
    }

    @Test
    fun ipv6ZoneAndNoDashUuid() {
        val redacted = LivingLog.redact(
            "via fe80::1%wlan0 and [2001:db8::1]:443 id 123e4567e89b12d3a456426614174000",
        )
        assertAbsent(redacted, "fe80", "wlan0", "2001:db8", "123e4567e89b")
        val line = """{"msg":"peer fe80::abcd%25eth0 down"}"""
        val redactedLine = LivingLog.redact(line)
        assertAbsent(redactedLine, "fe80", "eth0")
        assertValidJson(redactedLine)
    }

    @Test
    fun bareDashlessUuidAndSchemeLessHostPortAreRedacted() {
        // The whole scrubbed string is the credential: no marker
        // punctuation for the fast path to notice.
        val bare = "123e4567e89b12d3a456426614174000"
        assertEquals("[uuid]", LivingLog.redact(bare))
        // The real road: a private subscription names the config
        // with its own dashless UUID, kept as candidate name.
        val line = "{\"name\":\"$bare\",\"country\":\"CH\"}"
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, bare)
        assertTrue(redacted.contains("\"name\":\"[uuid]\""))
        assertTrue(redacted.contains("\"country\":\"CH\""))
        assertValidJson(redacted)
        // Scheme-less destination in free text goes; a file:line
        // stack frame and a clock time survive.
        val free = LivingLog.redact(
            "dial node.example.net:8443/path failed at Engine.kt:6834 23:46",
        )
        assertAbsent(free, "node.example.net")
        assertTrue(free.contains("[destination]"))
        assertTrue(free.contains("Engine.kt:6834"))
        assertTrue(free.contains("23:46"))
    }

    @Test
    fun pemAndLongBase64AreRedacted() {
        val pem = "key -----BEGIN PRIVATE KEY-----\n" +
            "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCsecretpemmaterial\n" +
            "-----END PRIVATE KEY----- done"
        assertAbsent(LivingLog.redact(pem), "secretpemmaterial", "BEGIN PRIVATE")
        val unterminated = "-----BEGIN PRIVATE KEY----- secretpemmaterial"
        assertAbsent(LivingLog.redact(unterminated), "secretpemmaterial")
        val blob = "token " + "aB3dEf6hIjKlMnOpQrStUvWxYz0123456789abcdEF" + " end"
        assertAbsent(LivingLog.redact(blob), "aB3dEf6hIjKlMnOpQrStUvWxYz0123456789abcdEF")
    }

    @Test
    fun jwtMacPathAndBareDestinationAreRedacted() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0." +
            "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
        assertAbsent(LivingLog.redact("auth $jwt done"), "eyJhbGci", "SflKxw")
        assertAbsent(
            LivingLog.redact("bssid aa-bb-cc-dd-ee-ff seen"),
            "aa-bb-cc",
        )
        assertAbsent(
            LivingLog.redact("wrote /storage/emulated/0/DCIM/secret.jpg ok"),
            "DCIM", "secret.jpg",
        )
        assertAbsent(
            LivingLog.redact("lookup node.example.net failed"),
            "node.example.net",
        )
        assertAbsent(
            LivingLog.redact("dial gw.example.org now"),
            "gw.example.org",
        )
        val fields = LivingLog.redact(
            "{\"imei\":\"353095051716654\",\"bssid\":\"aa:bb:cc:dd:ee:ff\"," +
                "\"country\":\"CH\"}",
        )
        assertAbsent(fields, "353095051716654", "aa:bb")
        assertTrue(fields.contains("\"country\":\"CH\""))
        assertValidJson(fields)
    }

    @Test
    fun manufacturerBrandModelAreRedacted() {
        val line = """{"manufacturer":"Xiaomi","brand":"Xiaomi","model":"2506BPN68G"}"""
        val redacted = LivingLog.redact(line)
        assertAbsent(redacted, "Xiaomi", "2506BPN68G")
        assertValidJson(redacted)
    }

    @Test
    fun unparseableAndOversizeExportLinesBecomeMarkers() {
        val torn = """{"cat":"CHAIN","host":"secret.example.com","error":"Read timed out""""
        val marker = LivingLog.redactExportLine(torn, 41)
        assertAbsent(marker, "secret.example.com")
        assertTrue(marker.contains("unparseable"))
        assertTrue(marker.contains(""""exportSeq":"41""""))
        assertTrue(marker.contains(""""boot":""""))
        assertValidJson(marker)

        val oversize = """{"msg":"""" + "x".repeat(9_000) + """","password":"bigsecret"}"""
        val oversizeMarker = LivingLog.redactExportLine(oversize, 42)
        assertAbsent(oversizeMarker, "bigsecret")
        assertTrue(oversizeMarker.contains("oversize"))
        assertValidJson(oversizeMarker)
    }

    @Test
    fun strictJsonValidatorRejectsTornShapes() {
        assertFalse(LivingLog.isValidJson("""{"a":1,}"""))
        assertFalse(LivingLog.isValidJson("""{'a':1}"""))
        assertFalse(LivingLog.isValidJson("""{"a":01}"""))
        assertFalse(LivingLog.isValidJson("""{"a":"x"} trailing"""))
        assertFalse(LivingLog.isValidJson("{\"a\":\"x\ny\"}"))
        assertTrue(LivingLog.isValidJson("""{"a":[1,-2.5e3,true,null,"x"]}"""))
    }

    @Test
    fun pseudonymIsSaltedHmacSixteenHex() {
        val saltA = ByteArray(32) { it.toByte() }
        val saltB = ByteArray(32) { (it + 1).toByte() }
        val a = LivingLog.pseudonymWithSalt(saltA, "wifi:HomeNet", "network")
        assertEquals(16, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(a, LivingLog.pseudonymWithSalt(saltA, "wifi:HomeNet", "network"))
        assertFalse(a == LivingLog.pseudonymWithSalt(saltB, "wifi:HomeNet", "network"))
        assertFalse(a == LivingLog.pseudonymWithSalt(saltA, "wifi:HomeNet", "combo"))
        assertFalse(a.contains("HomeNet"))
        assertEquals(16, LivingLog.hash8("gateway-a").length)
        assertEquals(LivingLog.hash8("gateway-a"), LivingLog.hash8("gateway-a"))
        assertFalse(LivingLog.hash8("gateway-a") == LivingLog.hash8("gateway-b"))
        assertEquals("none", LivingLog.hash8(null))
        assertEquals("none", LivingLog.pseudonym(""))
    }

    @Test
    fun buildLineCapsFieldsAndTotalBytes() {
        val fields = (1..80).associate { "field$it" to "value$it " + "ی".repeat(200) }
        val line = LivingLog.buildLine("APP", "m".repeat(3_000), fields, 7, "bootid1234567890")
        assertTrue(LivingLog.utf8Bytes(line) + 1 <= 4_096)
        assertValidJson(line)
        assertTrue(line.contains(""""fieldsDropped":"32""""))
        assertTrue(line.contains(""""boot":"bootid1234567890""""))
        assertTrue(line.contains(""""seq":"7""""))
    }

    @Test
    fun buildLineRenamesReservedAndDuplicateKeys() {
        val line = LivingLog.buildLine(
            "APP", "ok",
            mapOf("seq" to "spoof", "boot" to "spoof", "name" to "Candidate"),
            9, "bootid1234567890",
        )
        assertValidJson(line)
        assertTrue(line.contains(""""seq":"9""""))
        assertTrue(line.contains(""""seq_2":"spoof""""))
        assertTrue(line.contains(""""name":"Candidate""""))
    }

    @Test
    fun buildLineRedactsIdentityButKeepsEvidence() {
        val line = LivingLog.buildLine(
            "ENTRY", "aether: gateway 203.0.113.7 greeted",
            mapOf(
                "name" to "Switzerland SS 09",
                "sni" to "chatgpt.com",
                "fingerprint" to "chrome",
                "country" to "CH",
                "peer" to "pinned",
                "endpoint" to "secret.example.com:443",
                "password" to "hunter2secret",
            ),
            3, "bootid1234567890",
        )
        assertAbsent(line, "203.0.113.7", "secret.example.com", "hunter2secret")
        assertTrue(line.contains("Switzerland SS 09"))
        assertTrue(line.contains("chatgpt.com"))
        assertTrue(line.contains("chrome"))
        assertValidJson(line)
    }

    @Test
    fun rotateKeepsNewestWholeLines() {
        val dir = java.nio.file.Files.createTempDirectory("livinglog-rotate").toFile()
        try {
            val file = File(dir, "log.jsonl")
            val lines = (1..100).map { """{"seq":"$it","msg":"line-$it"}""" }
            file.writeText(lines.joinToString("\n") + "\n")
            val kept = LivingLog.rotateTail(file, 400)
            assertTrue(kept <= 400)
            assertEquals(kept, file.length())
            val text = file.readText()
            assertTrue(text.contains(""""seq":"100""""))
            assertFalse(text.contains(""""seq":"1""""))
            // First kept line is whole, never a torn tail.
            assertTrue(text.startsWith("{"))
            text.trim().lines().forEach { assertValidJson(it) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exportBudgetCountsHeaderAndMarker() {
        val budget = LivingLog.ExportBudget(capBytes = 1_000, reservedMarkerBytes = 100)
        budget.addHeader(200)
        assertTrue(budget.tryAdd(700))
        assertFalse(budget.tryAdd(1))
        budget.addMarker(100)
        assertEquals(1_000, budget.usedBytes)
    }

    @Test
    fun chatterGateDedupesAndRefills() {
        val gate = LivingLog.ChatterGate(burst = 2, refillPerSecond = 1.0, dedupeWindowMs = 1_000)
        assertTrue(gate.admit("a", 0))
        assertFalse(gate.admit("a", 100))
        assertTrue(gate.admit("b", 100))
        assertFalse(gate.admit("c", 100))
        // One second later the bucket has refilled and the window passed.
        assertTrue(gate.admit("a", 1_100))
    }

    @Test
    fun priorityQueueEvictsChatterForIncident() {
        val queue = LivingLog.LogQueue(capacity = 3)
        fun line(seq: Long, priority: Int) = LivingLog.QueuedLine("line$seq", seq, priority)
        assertEquals(LivingLog.OfferResult.ACCEPTED, queue.offerLine(line(1, 0)))
        assertEquals(LivingLog.OfferResult.ACCEPTED, queue.offerLine(line(2, 1)))
        assertEquals(LivingLog.OfferResult.ACCEPTED, queue.offerLine(line(3, 2)))
        // Full: an INCIDENT evicts the oldest chatter, ENTRY evicts normal.
        assertEquals(LivingLog.OfferResult.ACCEPTED_EVICTED, queue.offerLine(line(4, 3)))
        assertEquals(LivingLog.OfferResult.ACCEPTED_EVICTED, queue.offerLine(line(5, 2)))
        // Full of ENTRY and INCIDENT: chatter is refused.
        assertEquals(LivingLog.OfferResult.DROPPED, queue.offerLine(line(6, 0)))
        val seqs = ArrayList<Long>()
        while (true) {
            val item = queue.poll() ?: break
            if (item is LivingLog.LineItem) seqs.add(item.line.seq)
        }
        assertEquals(listOf(3L, 4L, 5L), seqs)
    }

    @Test
    fun exportHeaderNamesBootAndState() {
        val header = LivingLog.exportHeaderLine("header-only", "export-unavailable", -1, -1, -1, -1)
        assertValidJson(header)
        assertTrue(header.contains(""""exportState":"header-only""""))
        assertTrue(header.contains(""""boot":"${LivingLog.bootId}""""))
    }

    @Test
    fun clockTimesSurvive() {
        val line = """{"t":"2026-12-17T15:46:36.123","msg":"plain"}"""
        assertEquals(line, LivingLog.redact(line))
    }
}
