// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * Aether's ClientHello fingerprints, transcribed from PattNG's
 * AetherFingerprint (its enums/AetherOption.kt), which pins each
 * browser's hello down to the exact TLS options the core takes from
 * Aether 2.3.10 on: the TLS 1.2 suites, the TLS 1.3 order where the
 * browser has one of its own, the groups, the key shares, the
 * signature algorithms, the certificate compression, ALPS, trust
 * anchors and server padding, and a flag for each behaviour that is
 * not the core's own (GREASE, GREASE among the signature algorithms,
 * GREASE ECH, OCSP stapling, signed certificate timestamps, the
 * session ticket, a new extension order on each handshake).
 *
 * PattNG lets the user pick one per profile, chrome by default, and
 * passes its arguments on every MASQUE session. WayOut passed none,
 * so the core's own chrome-shaped hello went out on every network,
 * and on IR-MCI that hello's data plane is dropped (the 2026-12-10
 * 01:36 log: gateways answer, connect-ip returns 200, then the
 * data-plane validation times out again and again). WayOut therefore
 * rotates through all five and learns per network which one passes;
 * the rotation order below puts chrome last, as the known failure on
 * at least one major network and the shape every other tool already
 * sends by default.
 *
 * Contract: this table is data, not policy. It does not choose,
 * learn, or retry; the supervisor owns rotation, per-network
 * memory, and the verdict that a shape carried data. A handshake
 * or greeting under one fingerprint proves nothing on an Iranian
 * road where the data plane can be dropped after connect-ip
 * answers, so no entry here may be read as known-good. [type] is
 * the stable persisted name, [arguments] is the exact core flag
 * list for the entry, and a null optional field means the flag is
 * omitted, never sent empty. Adding or reordering an entry is a
 * network-behavior change, not a comment cleanup: the five shapes
 * and their order are PattNG's table as transcribed. Sections:
 * the five entries, [arguments] flag building, [ROTATION] and
 * [fromString] lookup, then the shared Chrome constants.
 */
enum class AetherFingerprint(
    val type: String,
    private val ciphers: String,
    private val grease: Boolean,
    private val groups: String,
    private val sigalgs: String,
    private val tls13Ciphers: String? = null,
    private val keyShares: String? = null,
    private val greaseSigalgs: Boolean = false,
    private val certCompression: String? = null,
    private val alps: String? = null,
    private val trustAnchors: String? = null,
    private val serverPadding: Int? = null,
    private val echGrease: Boolean = false,
    private val ocspStapling: Boolean = true,
    private val sct: Boolean = true,
    private val sessionTicket: Boolean = true,
    private val permuteExtensions: Boolean = true,
) {
    // No serverPadding: December 2026 Chrome asks for none;
    // PattNG dropped the October capture 6000 on 2026-12-20.
    // No extension permutation on either Chrome shape, PattNG
    // P85 2026-12-23: the firewall before Cloudflare's gateways
    // passes a handshake only when its first packet shows an
    // allowed server name, and Chrome's two-packet ClientHello
    // put the name in the second packet in about half of
    // shuffled orders, so the handshake went unanswered for
    // 30 seconds and looked like a dead gateway. BoringSSL's
    // fixed order puts the server name first.
    CHROME(
        "chrome",
        "ALL:!aPSK:!ECDSA+SHA1:!3DES",
        true,
        "X25519MLKEM768:X25519:P-256:P-384",
        sigalgs = "mldsa44:mldsa65:mldsa87:$CHROME_EIGHT_SIGALGS",
        greaseSigalgs = true,
        certCompression = "brotli",
        alps = "new",
        trustAnchors = CHROME_TRUST_ANCHORS,
        echGrease = true,
        permuteExtensions = false,
    ),
    CHROME_120(
        "chrome-120",
        "ALL:!aPSK:!ECDSA+SHA1:!3DES",
        true,
        "X25519:P-256:P-384",
        sigalgs = CHROME_EIGHT_SIGALGS,
        certCompression = "brotli",
        alps = "old",
        echGrease = true,
        permuteExtensions = false,
    ),
    FIREFOX(
        "firefox",
        "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:" +
            "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-RSA-AES128-SHA:ECDHE-RSA-AES256-SHA:" +
            "AES128-GCM-SHA256:AES256-GCM-SHA384:AES128-SHA:AES256-SHA",
        false,
        "X25519MLKEM768:X25519:P-256:P-384:P-521",
        sigalgs = "ecdsa_secp256r1_sha256:ecdsa_secp384r1_sha384:ecdsa_secp521r1_sha512:rsa_pss_rsae_sha256:" +
            "rsa_pss_rsae_sha384:rsa_pss_rsae_sha512:rsa_pkcs1_sha256:rsa_pkcs1_sha384:rsa_pkcs1_sha512:ecdsa_sha1:" +
            "rsa_pkcs1_sha1",
        tls13Ciphers = "TLS_AES_128_GCM_SHA256:TLS_CHACHA20_POLY1305_SHA256:TLS_AES_256_GCM_SHA384",
        keyShares = "X25519MLKEM768:X25519:P-256",
        certCompression = "zlib:brotli:zstd",
        echGrease = true,
        sessionTicket = false,
        permuteExtensions = false,
    ),
    SEMI_PYTHON(
        "semi-python",
        "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:" +
            "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES256-SHA:ECDHE-RSA-AES256-SHA:" +
            "ECDHE-ECDSA-AES128-SHA256:ECDHE-RSA-AES128-SHA256",
        false,
        "X25519MLKEM768:X25519:P-256:P-384:P-521",
        sigalgs = "mldsa65:mldsa87:mldsa44:ecdsa_secp256r1_sha256:ecdsa_secp384r1_sha384:ecdsa_secp521r1_sha512:" +
            "ed25519:rsa_pss_rsae_sha256:rsa_pss_rsae_sha384:rsa_pss_rsae_sha512:rsa_pkcs1_sha256:rsa_pkcs1_sha384:" +
            "rsa_pkcs1_sha512",
        tls13Ciphers = "TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256:TLS_AES_128_GCM_SHA256",
        ocspStapling = false,
        sct = false,
        permuteExtensions = false,
    ),
    GO(
        "go",
        "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:" +
            "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES128-SHA:ECDHE-RSA-AES128-SHA:" +
            "ECDHE-ECDSA-AES256-SHA:ECDHE-RSA-AES256-SHA",
        false,
        "X25519MLKEM768:X25519:P-256:P-384:P-521",
        sigalgs = "mldsa44:mldsa65:mldsa87:rsa_pss_rsae_sha256:ecdsa_secp256r1_sha256:ed25519:rsa_pss_rsae_sha384:" +
            "rsa_pss_rsae_sha512:rsa_pkcs1_sha256:rsa_pkcs1_sha384:rsa_pkcs1_sha512:ecdsa_secp384r1_sha384:" +
            "ecdsa_secp521r1_sha512",
        sessionTicket = false,
        permuteExtensions = false,
    );

    /** The core's options for this fingerprint, built exactly as PattNG builds them. */
    val arguments: List<String>
        get() = buildList {
            addAll(listOf("--tls-ciphers", ciphers))
            tls13Ciphers?.let { addAll(listOf("--tls13-ciphers", it)) }
            addAll(listOf("--tls-groups", groups))
            keyShares?.let { addAll(listOf("--tls-key-shares", it)) }
            addAll(listOf("--tls-sigalgs", sigalgs))
            certCompression?.let { addAll(listOf("--tls-cert-compression", it)) }
            alps?.let { addAll(listOf("--tls-alps", it)) }
            trustAnchors?.let { addAll(listOf("--tls-trust-anchors", it)) }
            serverPadding?.let { addAll(listOf("--tls-server-padding", it.toString())) }
            if (!grease) add("--disable-grease")
            if (greaseSigalgs) add("--enable-grease-sigalgs")
            if (echGrease) add("--enable-ech-grease")
            if (!ocspStapling) add("--disable-ocsp-stapling")
            if (!sct) add("--disable-sct")
            if (!sessionTicket) add("--disable-session-ticket")
            if (!permuteExtensions) add("--disable-extension-permutation")
        }

    companion object {
        /**
         * The order attempts try fingerprints in when a network has no
         * learned winner yet: the non-chrome shapes first, chrome last.
         * A network's learned winner is moved to the front by the
         * supervisor, so a known network starts from what passes there.
         */
        val ROTATION = listOf(FIREFOX, CHROME_120, GO, SEMI_PYTHON, CHROME)

        /** Exact [type] lookup for persisted memory; unknown or null
         *  is null, never a default shape. */
        fun fromString(type: String?) = entries.find { it.type == type }
    }
}

/** Chrome's eight signature algorithms, as PattNG's table names them. */
private const val CHROME_EIGHT_SIGALGS =
    "ecdsa_secp256r1_sha256:rsa_pss_rsae_sha256:rsa_pkcs1_sha256:" +
        "ecdsa_secp384r1_sha384:rsa_pss_rsae_sha384:rsa_pkcs1_sha384:rsa_pss_rsae_sha512:rsa_pkcs1_sha512"

/** Chrome's 28 trust anchors, as PattNG's table names them. */
private const val CHROME_TRUST_ANCHORS =
    "44947.2.1:44947.2.6:44947.2.13:44947.2.14:44947.2.15:44947.2.18:44947.2.19:" +
        "44947.2.20:52580.200109.1.7:52580.200109.1.8:52580.200109.1.9:52580.200109.1.10:52580.200109.1.11:" +
        "52580.200109.1.12:52580.200109.1.13:52580.200109.1.18:52580.200109.1.19:11129.9.1:11129.9.4:11129.9.5:" +
        "11129.9.6:11129.9.7:11129.9.8:11129.9.10:11129.9.11:11129.9.12:11129.9.13:11129.9.15"
