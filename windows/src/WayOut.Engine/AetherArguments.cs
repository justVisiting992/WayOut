// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Argument names and order copied from patterniha/PattN,
// branch my-releases, v2rayN/ServiceLib/Aether/AetherArguments.cs Build
// and AetherCore.cs Through, read 2026-12-20, GPL-3.0. Values are
// WayOut's spawn contract from brain-constants.json and plan section 4,
// not PattN defaults: MASQUE, balanced, --ip both, explicit SNI, h2 adds
// --h2, h3 drops it and adds --opener stun after the fingerprint,
// --quick-reconnect, --log-level info, never --fragment. PattN options
// WayOut rejects (WireGuard, Tor, Psiphon, ECH, handshake-via, noize)
// are not built here at all.

using System.Globalization;

namespace WayOut.Engine;

public enum AetherCarrier
{
    H2,
    H3,
}

/// <summary>One entry attempt as the brain orders it. The brain owns rotation; the engine only refuses contract breaks.</summary>
public sealed record EntryAttempt(
    AetherCarrier Carrier,
    string Sni,
    string Fingerprint,
    string? Peer = null,
    bool KnownIrMci = false,
    // Ghost recovery scan road (2026-12-24 audit), Android
    // EntrySpawnPolicy parity. PattNG copy: session spawns
    // keep --quick-reconnect, manual scan spawns send
    // --no-quick-reconnect. Adaptation named: WayOut has
    // no manual scan; ghost-escape and selection rescan
    // spawns are its scan road. VerifiedScan is escape
    // lead pass only; the caller clears it on deep pass.
    // A pinned peer skips ring and scan in the core, so
    // Build keeps the session shape for it either way.
    bool ScanRoad = false,
    bool VerifiedScan = false);

public static class AetherArguments
{
    public const string Upstream = "--upstream";

    /// <summary>
    /// The WayOut command line for one entry attempt, in PattN Build
    /// order: bind, protocol, scan, ip, masque-sni, h2 flag, fingerprint
    /// arguments, h3 opener, peer, quick-reconnect, log level. Refuses
    /// the blocked SNI, an unknown fingerprint, and chrome on known
    /// IR-MCI, rather than spawning a road the brain never ordered.
    /// </summary>
    public static IReadOnlyList<string> Build(EntryAttempt attempt)
    {
        if (string.IsNullOrWhiteSpace(attempt.Sni)
            || string.Equals(attempt.Sni, EngineConstants.BlockedSni, StringComparison.OrdinalIgnoreCase))
        {
            throw new ArgumentException(
                $"MASQUE SNI must be explicit and never {EngineConstants.BlockedSni}", nameof(attempt));
        }
        var fingerprint = AetherFingerprint.TryFromString(attempt.Fingerprint)
            ?? throw new ArgumentException(
                $"unknown fingerprint {attempt.Fingerprint}, only Patt's five run", nameof(attempt));
        if (attempt.KnownIrMci && fingerprint.Type == "chrome")
        {
            throw new ArgumentException("IR-MCI never runs the chrome fingerprint", nameof(attempt));
        }

        var arguments = new List<string>
        {
            "--bind", $"{EngineConstants.Loopback}:{EngineConstants.AetherListenPort}",
            "--protocol", "masque",
            "--scan", attempt.ScanRoad && attempt.VerifiedScan
                && string.IsNullOrWhiteSpace(attempt.Peer)
                ? "verified" : "balanced",
            "--ip", "both",
            "--masque-sni", attempt.Sni,
        };
        if (attempt.Carrier == AetherCarrier.H2)
        {
            arguments.Add("--h2");
        }
        arguments.AddRange(fingerprint.Arguments);
        if (attempt.Carrier == AetherCarrier.H3)
        {
            arguments.AddRange(["--opener", "stun"]);
        }
        if (!string.IsNullOrWhiteSpace(attempt.Peer))
        {
            arguments.AddRange(["--peer", attempt.Peer]);
        }
        arguments.Add(attempt.ScanRoad
            && string.IsNullOrWhiteSpace(attempt.Peer)
            ? "--no-quick-reconnect" : "--quick-reconnect");
        arguments.AddRange(["--log-level", "info"]);
        return Array.AsReadOnly(arguments.ToArray());
    }

    /// <summary>
    /// The supervisor spawn contract for Aether arguments (M6): only
    /// the exact built shape may run. Build is the only road in; this
    /// re-derives the shape from the attempt and compares, so a
    /// caller-supplied list carrying its own upstream, bind,
    /// fragment, gool or any other flag is refused, never repaired.
    /// </summary>
    public static void RequireBuiltShape(
        IReadOnlyList<string> arguments, EntryAttempt attempt)
    {
        var built = Build(attempt);
        if (!arguments.SequenceEqual(built, StringComparer.Ordinal))
        {
            throw new ArgumentException(
                "Aether arguments are not the built WayOut shape; refusing to spawn",
                nameof(arguments));
        }
    }

    /// <summary>
    /// Reverse of Build for callers holding a built list: the list
    /// is accepted only if it equals Build(attempt) for exactly the
    /// attempt recovered from it, fingerprint included. Anything
    /// else, a caller upstream above all, parses to nothing.
    /// </summary>
    public static bool TryParseBuiltShape(
        IReadOnlyList<string> arguments, out EntryAttempt attempt)
    {
        attempt = null!;
        string? ValueAfter(string flag)
        {
            for (var i = 0; i + 1 < arguments.Count; i++)
            {
                if (arguments[i] == flag)
                {
                    return arguments[i + 1];
                }
            }
            return null;
        }
        var sni = ValueAfter("--masque-sni");
        if (sni == null)
        {
            return false;
        }
        var carrier = arguments.Contains("--h2") ? AetherCarrier.H2 : AetherCarrier.H3;
        var peer = ValueAfter("--peer");
        foreach (var fingerprint in AetherFingerprint.All)
        {
            foreach (var knownMci in new[] { false, true })
            foreach (var scanRoad in new[] { false, true })
            foreach (var verifiedScan in new[] { false, true })
            {
                var candidate = new EntryAttempt(
                    carrier, sni, fingerprint.Type, peer, knownMci,
                    scanRoad, verifiedScan);
                try
                {
                    if (arguments.SequenceEqual(Build(candidate), StringComparer.Ordinal))
                    {
                        attempt = candidate;
                        return true;
                    }
                }
                catch (ArgumentException)
                {
                    // Chrome on known MCI and the blocked SNI build nothing.
                }
            }
        }
        return false;
    }

    /// <summary>
    /// Copied from PattN AetherCore.Through in shape, stricter in
    /// contract (M6): appends the upstream through Xray's secondary
    /// inbound, proving the per-start secondary credentials in the
    /// URL userinfo. A caller-named upstream is stripped and replaced,
    /// never kept: keeping it let a caller send Aether egress direct
    /// or through a stranger, around the chain. The bind in the built
    /// shape is loopback only; Aether itself has no SOCKS auth, so
    /// the entry stays loopback-bound and the authenticated
    /// secondary is what protects the direct freedom road.
    /// </summary>
    public static IReadOnlyList<string> ThroughSecondary(
        IReadOnlyList<string> arguments, SecondaryCredentials credentials)
    {
        credentials.RequireUsable();
        var stripped = new List<string>();
        for (var i = 0; i < arguments.Count; i++)
        {
            if (arguments[i] == Upstream)
            {
                i++; // Skip its value too; the supervisor names the only upstream.
                continue;
            }
            if (arguments[i].StartsWith(Upstream + "=", StringComparison.Ordinal))
            {
                continue;
            }
            stripped.Add(arguments[i]);
        }
        var upstream = string.Create(CultureInfo.InvariantCulture,
            $"socks5://{Uri.EscapeDataString(credentials.User)}:" +
            $"{Uri.EscapeDataString(credentials.Password)}@" +
            $"{EngineConstants.Loopback}:{EngineConstants.SecondaryPort}");
        stripped.Add(Upstream);
        stripped.Add(upstream);
        return Array.AsReadOnly(stripped.ToArray());
    }
}
