// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Compiled copy of brain-constants.json, which is the single source for
/// both repos (plan section 4). CI must fail if these drift from the JSON.
/// Values carried verbatim from WayOut Android v0.9.18-beta.
/// </summary>
public static class BrainConstants
{
    // Entry spawn identity. SNI always explicit, never auto;
    // www.cloudflare.com is blocked as MASQUE SNI and never appears.
    public const string EntryBind = "127.0.0.1:10819";
    public const string EntryProtocol = "masque";
    public const string EntryScan = "balanced";
    public const string EntryIp = "both";
    public const bool SniExplicit = true;
    public const string BlockedSni = "www.cloudflare.com";
    public const string H2Flag = "--h2";
    public const string H3Opener = "stun";
    public const bool QuickReconnect = true;
    public const string LogLevel = "info";
    public const bool NeverFragmentOnIrMci = true;

    /// <summary>Non-MCI SNI rotation order. Must not be re-sorted by taste.</summary>
    public static IReadOnlyList<string> SniOrder { get; } = Array.AsReadOnly(new[]
    {
        "chatgpt.com",
        "grok.com",
        "www.chess.com",
        "www.chatgpt.com",
        "chat.openai.com",
        "ws.chatgpt.com",
        "android.chat.openai.com",
        "chess.com",
    });

    // Known MCI leads, learned second. Guidance is per firewall base
    // (MCI or Irancell), not per provider name.
    public const string KnownMciH2LeadSni = "grok.com";
    public const string KnownMciH3LeadSni = "www.chess.com";
    public const bool LearnedSecondOnKnownMci = true;

    /// <summary>Patt's five fingerprints, rotation order, chrome last.</summary>
    public static IReadOnlyList<string> Fingerprints { get; } = Array.AsReadOnly(new[]
    {
        "firefox",
        "chrome-120",
        "go",
        "semi-python",
        "chrome",
    });

    /// <summary>IR-MCI never chrome: that hello's data plane is dropped there.</summary>
    public const string IrMciNeverFingerprint = "chrome";

    // Budgets, seconds, from device logs.
    public const int ProvenPeerPerCarrierSeconds = 20;
    public const int SilentScanCutSeconds = 12;
    public const int NoEvidenceSeconds = 45;
    public const int PositiveEvidenceLeadCapSeconds = 60;
    public const int DeepPassSeconds = 120;
    public const int WholeStartCeilingSeconds = 600;

    // Checked-first selection.
    public const int BatchWidth = 15;
    public const int Spares = 4;
    public const int CountryMinConfigs = 10;
    public const bool SelectedCountryBelowMinStaysVisible = true;

    // Learned memory. A winner commits only past this many received bytes.
    public const long RxProofBytes = 4096;
    public const int MaxRememberedNetworks = 32;
    public const int MaxProvenPeers = 4;

    public const int ClusterGuardMinDistinct = 5;

    // Ghost escape. Outside witness is sequential, stop at first success.
    public const int GhostMinZeroProved = 5;
    public static IReadOnlyList<string> OutsideWitnessHosts { get; } =
        Array.AsReadOnly(new[] { "1.1.1.1", "8.8.8.8", "9.9.9.9" });
    public const int GhostSelectionMaxRounds = 6;
    public const int GhostSelectionBudgetSeconds = 240;
    public const int GhostHandoverMaxRounds = 3;
    public const int GhostDemoteAfterIncidents = 2;

    // List. Cache-first; seed never overwrites a fresher cache and is
    // never written to the cache file.
    public const int ListCacheFreshHours = 12;
    public const int ListUsableFloor = 1000;
    public const long ListSizeCapBytes = 16777216;

    public const double HeartbeatSeconds = 2.6;

    public const int SpeedTestLightDownMiB = 12;
    public const int SpeedTestLightUpMiB = 6;

    public const int LogCapKb = 512;
}
