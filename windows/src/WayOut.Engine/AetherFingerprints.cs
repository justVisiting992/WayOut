// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Copied from patterniha/PattN, branch my-releases,
// v2rayN/ServiceLib/Aether/AetherOptions.cs (AetherFingerprint, read
// 2026-12-20), GPL-3.0, for WayOut (AGPL-3.0 whole, see plan section 2).
// Adaptations, named: namespace WayOut.Engine; All order follows
// brain-constants.json (firefox, chrome-120, go, semi-python, chrome)
// instead of PattN order; FromString defaulting to Chrome replaced by
// TryFromString returning null. The five fingerprint tables and the
// Arguments construction are copied verbatim, with one later Patt
// change folded in: PattN P51 (2026-12-23) disables extension
// permutation on the Chrome shapes too, because the firewall before
// Cloudflare's gateways passes a handshake only when its first packet
// shows an allowed server name, and Chrome's two-packet ClientHello
// put the name in the second packet in about half of shuffled orders.

namespace WayOut.Engine;

public sealed record AetherFingerprint
{
    /// <summary>Chrome's eight signature algorithms, which Chrome 120 sends alone and Chrome of today after ML-DSA.</summary>
    private const string ChromeEightSigalgs = "ecdsa_secp256r1_sha256:rsa_pss_rsae_sha256:rsa_pkcs1_sha256:"
        + "ecdsa_secp384r1_sha384:rsa_pss_rsae_sha384:rsa_pkcs1_sha384:rsa_pss_rsae_sha512:rsa_pkcs1_sha512";

    /// <summary>
    /// The trust anchors Chrome's ClientHello of October 2026 asks for, the 28 IDs of its trust_anchors (0xca34) in dotted
    /// decimal, in its order.
    /// </summary>
    private const string ChromeTrustAnchors = "44947.2.1:44947.2.6:44947.2.13:44947.2.14:44947.2.15:44947.2.18:44947.2.19:"
        + "44947.2.20:52580.200109.1.7:52580.200109.1.8:52580.200109.1.9:52580.200109.1.10:52580.200109.1.11:"
        + "52580.200109.1.12:52580.200109.1.13:52580.200109.1.18:52580.200109.1.19:11129.9.1:11129.9.4:11129.9.5:"
        + "11129.9.6:11129.9.7:11129.9.8:11129.9.10:11129.9.11:11129.9.12:11129.9.13:11129.9.15";

    /// <summary>
    /// <para>
    /// Chrome's own rule rather than a list, which BoringSSL orders as it does for Chrome, by the machine's AES
    /// instructions as the TLS 1.3 suites: c02b c02f c02c c030 cca9 cca8 c013 c014 009c 009d 002f 0035 with them,
    /// ChaCha20 first without. A fixed list would keep AES-GCM first there while the TLS 1.3 suites go ChaCha20 first, a
    /// ClientHello no Chrome sends. Chrome's BoringSSL of October 2026 still orders both lists so. After a GREASE value.
    /// </para>
    /// <para>
    /// Chrome's groups, as its ClientHello of October 2026 lists them after a GREASE value: X25519MLKEM768, X25519,
    /// P-256, P-384. BoringSSL gives the first a key share, and X25519, the first that is not post-quantum, another, as
    /// Chrome does.
    /// </para>
    /// <para>
    /// Its signature algorithms after a GREASE value, which BoringSSL sends only when told to: ML-DSA-44, -65 and -87,
    /// then its eight. Its extensions, all of which BoringSSL sends as Chrome does, Chrome's BoringSSL being the same:
    /// brotli certificate compression; ALPS for HTTP/2 under the new codepoint; a GREASE ECH, where its capture went with
    /// Cloudflare's ECH key; its 28 trust anchors; no server padding (December 2026 Chrome asks for none, PattN dropped
    /// the 6000 of the October capture on 2026-12-20); OCSP, signed certificate
    /// timestamps and a session ticket; and, since PattN P51, one fixed extension order with the server name first, not Chrome's shuffle since version 110, because the firewall before Cloudflare's gateways reads only the first packet.
    /// </para>
    /// </summary>
    public static readonly AetherFingerprint Chrome = new(
        "chrome",
        "ALL:!aPSK:!ECDSA+SHA1:!3DES",
        true,
        "X25519MLKEM768:X25519:P-256:P-384",
        sigalgs: "mldsa44:mldsa65:mldsa87:" + ChromeEightSigalgs,
        greaseSigalgs: true,
        certCompression: "brotli",
        alps: "new",
        trustAnchors: ChromeTrustAnchors,
        echGrease: true,
        permuteExtensions: false);

    /// <summary>
    /// Chrome 120's, as its ClientHello was captured: Chrome's own rule, which gives the TLS 1.2 suites of Chrome's of
    /// today in the same order, after a GREASE value and BoringSSL's TLS 1.3 order. Its groups, after a GREASE value,
    /// are X25519, P-256 and P-384, none of them post-quantum, with a key share for X25519, which BoringSSL sends of
    /// itself. GREASE as Chrome's, but none among its signature algorithms, which are Chrome's eight without ML-DSA.
    /// Brotli certificate compression, ALPS for HTTP/2 under the old codepoint, a GREASE ECH, OCSP, signed certificate
    /// timestamps, a session ticket and one fixed extension order with the server name first (PattN P51); neither trust anchors nor server padding.
    /// </summary>
    public static readonly AetherFingerprint Chrome120 = new(
        "chrome-120",
        "ALL:!aPSK:!ECDSA+SHA1:!3DES",
        true,
        "X25519:P-256:P-384",
        sigalgs: ChromeEightSigalgs,
        certCompression: "brotli",
        alps: "old",
        echGrease: true,
        permuteExtensions: false);

    /// <summary>
    /// <para>
    /// c02b c02f cca9 cca8 c02c c030 c013 c014 009c 009d 002f 0035, without GREASE, after Firefox's TLS 1.3 suites in its
    /// own order: 1301 1303 1302.
    /// </para>
    /// <para>
    /// Firefox's groups, as its ClientHello of October 2026 lists them: X25519MLKEM768, X25519, P-256, P-384, P-521, with
    /// key shares for the first three, where BoringSSL would send two.
    /// </para>
    /// <para>
    /// Its signature algorithms; zlib, brotli and zstd certificate compression; a GREASE ECH, where its capture went with
    /// Cloudflare's ECH key, as Firefox sends one otherwise; OCSP and signed certificate timestamps; no session ticket;
    /// and one order of the extensions, BoringSSL's, as Firefox keeps one of its own. Its delegated_credentials and
    /// record_size_limit BoringSSL cannot send.
    /// </para>
    /// </summary>
    public static readonly AetherFingerprint Firefox = new(
        "firefox",
        "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:"
        + "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-RSA-AES128-SHA:ECDHE-RSA-AES256-SHA:"
        + "AES128-GCM-SHA256:AES256-GCM-SHA384:AES128-SHA:AES256-SHA",
        false,
        "X25519MLKEM768:X25519:P-256:P-384:P-521",
        sigalgs: "ecdsa_secp256r1_sha256:ecdsa_secp384r1_sha384:ecdsa_secp521r1_sha512:rsa_pss_rsae_sha256:"
        + "rsa_pss_rsae_sha384:rsa_pss_rsae_sha512:rsa_pkcs1_sha256:rsa_pkcs1_sha384:rsa_pkcs1_sha512:ecdsa_sha1:"
        + "rsa_pkcs1_sha1",
        tls13Ciphers: "TLS_AES_128_GCM_SHA256:TLS_CHACHA20_POLY1305_SHA256:TLS_AES_256_GCM_SHA384",
        keyShares: "X25519MLKEM768:X25519:P-256",
        certCompression: "zlib:brotli:zstd",
        echGrease: true,
        sessionTicket: false,
        permuteExtensions: false);

    /// <summary>
    /// <para>
    /// c02c c030 c02b c02f cca9 cca8 c00a c014 c023 c027: Python's first ten TLS 1.2 suites, with c00a and c014
    /// (AES-256-CBC with SHA-1) in place of c024 and c028 (with SHA-384), the nearest ones BoringSSL has; Python's four
    /// DHE suites after them are left out, as BoringSSL has none. Hence semi-python: not Python's list as it is, but
    /// every suite of it a core on boring 5.2 or newer takes; an older one refuses c023. Without GREASE, after Python's TLS
    /// 1.3 suites in its own order: 1302 1303 1301.
    /// </para>
    /// <para>
    /// Python's groups, as its ClientHello of October 2026 lists them, without X448, ffdhe2048 and ffdhe3072, which
    /// BoringSSL does not have: X25519MLKEM768, X25519, P-256, P-384, P-521. Key shares for the first two, as Python
    /// sends them.
    /// </para>
    /// <para>
    /// Its signature algorithms that BoringSSL has, in its order: Ed448, the brainpool curves, RSA-PSS with PSS keys,
    /// SHA-224 and DSA left out. Neither OCSP nor signed certificate timestamps; a session ticket; one order of the
    /// extensions. Its encrypt_then_mac and its three point formats BoringSSL cannot send.
    /// </para>
    /// </summary>
    public static readonly AetherFingerprint SemiPython = new(
        "semi-python",
        "ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:"
        + "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES256-SHA:ECDHE-RSA-AES256-SHA:"
        + "ECDHE-ECDSA-AES128-SHA256:ECDHE-RSA-AES128-SHA256",
        false,
        "X25519MLKEM768:X25519:P-256:P-384:P-521",
        sigalgs: "mldsa65:mldsa87:mldsa44:ecdsa_secp256r1_sha256:ecdsa_secp384r1_sha384:ecdsa_secp521r1_sha512:"
        + "ed25519:rsa_pss_rsae_sha256:rsa_pss_rsae_sha384:rsa_pss_rsae_sha512:rsa_pkcs1_sha256:rsa_pkcs1_sha384:"
        + "rsa_pkcs1_sha512",
        tls13Ciphers: "TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256:TLS_AES_128_GCM_SHA256",
        ocspStapling: false,
        sct: false,
        permuteExtensions: false);

    /// <summary>
    /// <para>
    /// c02b c02f c02c c030 cca9 cca8 c009 c013 c00a c014; Go lists its TLS 1.3 suites after them, which BoringSSL cannot
    /// do, in BoringSSL's order among themselves. Without GREASE.
    /// </para>
    /// <para>
    /// Go's groups, as its ClientHello of October 2026 lists them, without SecP256r1MLKEM768 and SecP384r1MLKEM1024,
    /// which BoringSSL does not have: X25519MLKEM768, X25519, P-256, P-384, P-521. Key shares for the first two, as Go
    /// sends them.
    /// </para>
    /// <para>
    /// Its signature algorithms; OCSP and signed certificate timestamps; no session ticket; one order of the extensions.
    /// Its signature_algorithms_cert BoringSSL cannot send.
    /// </para>
    /// </summary>
    public static readonly AetherFingerprint Go = new(
        "go",
        "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:ECDHE-RSA-AES256-GCM-SHA384:"
        + "ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305:ECDHE-ECDSA-AES128-SHA:ECDHE-RSA-AES128-SHA:"
        + "ECDHE-ECDSA-AES256-SHA:ECDHE-RSA-AES256-SHA",
        false,
        "X25519MLKEM768:X25519:P-256:P-384:P-521",
        sigalgs: "mldsa44:mldsa65:mldsa87:rsa_pss_rsae_sha256:ecdsa_secp256r1_sha256:ed25519:rsa_pss_rsae_sha384:"
        + "rsa_pss_rsae_sha512:rsa_pkcs1_sha256:rsa_pkcs1_sha384:rsa_pkcs1_sha512:ecdsa_secp384r1_sha384:"
        + "ecdsa_secp521r1_sha512",
        sessionTicket: false,
        permuteExtensions: false);

    public static IReadOnlyList<AetherFingerprint> All { get; } =
        Array.AsReadOnly(new[] { Firefox, Chrome120, Go, SemiPython, Chrome });

    private AetherFingerprint(
        string type,
        string ciphers,
        bool grease,
        string groups,
        string sigalgs,
        string? tls13Ciphers = null,
        string? keyShares = null,
        bool greaseSigalgs = false,
        string? certCompression = null,
        string? alps = null,
        string? trustAnchors = null,
        int? serverPadding = null,
        bool echGrease = false,
        bool ocspStapling = true,
        bool sct = true,
        bool sessionTicket = true,
        bool permuteExtensions = true)
    {
        Type = type;
        Ciphers = ciphers;
        Grease = grease;
        Groups = groups;
        Sigalgs = sigalgs;
        Tls13Ciphers = tls13Ciphers;
        KeyShares = keyShares;
        GreaseSigalgs = greaseSigalgs;
        CertCompression = certCompression;
        Alps = alps;
        TrustAnchors = trustAnchors;
        ServerPadding = serverPadding;
        EchGrease = echGrease;
        OcspStapling = ocspStapling;
        Sct = sct;
        SessionTicket = sessionTicket;
        PermuteExtensions = permuteExtensions;
    }

    public string Type { get; }
    public string Ciphers { get; }
    public bool Grease { get; }

    /// <summary>The groups, in order, for --tls-groups.</summary>
    public string Groups { get; }

    /// <summary>The signature algorithms, in order, by the names BoringSSL gives them, for --tls-sigalgs.</summary>
    public string Sigalgs { get; }

    /// <summary>The TLS 1.3 suites, in order, for --tls13-ciphers; null leaves BoringSSL's order.</summary>
    public string? Tls13Ciphers { get; }

    /// <summary>The groups that get a key share, in order, for --tls-key-shares; null leaves BoringSSL's choice.</summary>
    public string? KeyShares { get; }

    /// <summary>Whether a GREASE value leads the signature algorithms, for --enable-grease-sigalgs.</summary>
    public bool GreaseSigalgs { get; }

    /// <summary>The certificate compression offered, of zlib, brotli and zstd, in order, for --tls-cert-compression.</summary>
    public string? CertCompression { get; }

    /// <summary>The ALPS codepoint, new (0x44cd) or old (0x4469), for --tls-alps; ALPS goes for HTTP/2 and HTTP/3.</summary>
    public string? Alps { get; }

    /// <summary>The trust anchor IDs asked for, in dotted decimal, for --tls-trust-anchors.</summary>
    public string? TrustAnchors { get; }

    /// <summary>The bytes of padding asked of the server, for --tls-server-padding.</summary>
    public int? ServerPadding { get; }

    /// <summary>A GREASE ECH when no ECH key is offered, --enable-ech-grease.</summary>
    public bool EchGrease { get; }

    /// <summary>OCSP asked for; without it, --disable-ocsp-stapling.</summary>
    public bool OcspStapling { get; }

    /// <summary>Signed certificate timestamps asked for; without them, --disable-sct.</summary>
    public bool Sct { get; }

    /// <summary>A session_ticket extension; without it, --disable-session-ticket.</summary>
    public bool SessionTicket { get; }

    /// <summary>The extensions in a new order on each handshake; without it, --disable-extension-permutation.</summary>
    public bool PermuteExtensions { get; }

    /// <summary>
    /// The core's options for this fingerprint: its TLS 1.2 suites, its TLS 1.3 order where it has one, its groups, its
    /// key shares where it names them, its signature algorithms, the certificate compression, ALPS, trust anchors and
    /// server padding it has, and a flag for each of the rest that is not the core's own: GREASE left out, GREASE among
    /// the signature algorithms, GREASE ECH, and OCSP, signed certificate timestamps, the session ticket and the new
    /// order on each handshake left out.
    /// </summary>
    public IReadOnlyList<string> Arguments
    {
        get
        {
            List<string> arguments = ["--tls-ciphers", Ciphers];
            if (Tls13Ciphers is not null)
            {
                arguments.AddRange(["--tls13-ciphers", Tls13Ciphers]);
            }
            arguments.AddRange(["--tls-groups", Groups]);
            if (KeyShares is not null)
            {
                arguments.AddRange(["--tls-key-shares", KeyShares]);
            }
            arguments.AddRange(["--tls-sigalgs", Sigalgs]);
            if (CertCompression is not null)
            {
                arguments.AddRange(["--tls-cert-compression", CertCompression]);
            }
            if (Alps is not null)
            {
                arguments.AddRange(["--tls-alps", Alps]);
            }
            if (TrustAnchors is not null)
            {
                arguments.AddRange(["--tls-trust-anchors", TrustAnchors]);
            }
            if (ServerPadding is int padding)
            {
                arguments.AddRange(["--tls-server-padding", padding.ToString(System.Globalization.CultureInfo.InvariantCulture)]);
            }
            if (!Grease)
            {
                arguments.Add("--disable-grease");
            }
            if (GreaseSigalgs)
            {
                arguments.Add("--enable-grease-sigalgs");
            }
            if (EchGrease)
            {
                arguments.Add("--enable-ech-grease");
            }
            if (!OcspStapling)
            {
                arguments.Add("--disable-ocsp-stapling");
            }
            if (!Sct)
            {
                arguments.Add("--disable-sct");
            }
            if (!SessionTicket)
            {
                arguments.Add("--disable-session-ticket");
            }
            if (!PermuteExtensions)
            {
                arguments.Add("--disable-extension-permutation");
            }
            return arguments;
        }
    }

    /// <summary>
    /// WayOut adaptation: PattN FromString defaults to Chrome. WayOut never defaults a fingerprint:
    /// the brain names one of Patt's five, learned first, and IR-MCI never gets chrome, so an unknown
    /// name is null and the caller refuses rather than silently running chrome.
    /// </summary>
    public static AetherFingerprint? TryFromString(string? type)
    {
        return All.FirstOrDefault(it => it.Type == type);
    }

    public override string ToString()
    {
        return Type;
    }
}
