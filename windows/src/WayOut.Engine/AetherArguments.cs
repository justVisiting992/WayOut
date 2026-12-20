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
    bool KnownIrMci = false);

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
            "--scan", "balanced",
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
        arguments.Add("--quick-reconnect");
        arguments.AddRange(["--log-level", "info"]);
        return arguments;
    }

    /// <summary>
    /// Copied from PattN AetherCore.Through: appends
    /// --upstream socks5://127.0.0.1:10822 so what the core sends leaves
    /// through Xray's secondary inbound. A command that already names an
    /// upstream keeps it; WayOut's own Build never names one, so the
    /// append always happens on the serving road.
    /// </summary>
    public static IReadOnlyList<string> ThroughSecondary(IReadOnlyList<string> arguments)
    {
        if (arguments.Contains(Upstream))
        {
            return arguments;
        }
        var upstream = string.Create(CultureInfo.InvariantCulture,
            $"socks5://{EngineConstants.Loopback}:{EngineConstants.SecondaryPort}");
        return [.. arguments, Upstream, upstream];
    }
}
