// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original. Every value here is copied from brain-constants.json
// (WayOut Android v0.9.18-beta) or scripts/pins.env, never invented in
// this file. CI diffs the constants file against Android; this mirror is
// checked by reading until the shared test suite runs on Windows.

namespace WayOut.Engine;

public static class EngineConstants
{
    // Chain shape, plan section 3, copied from PattN AetherPorts:
    // Aether listens on 10819, Xray secondary mixed inbound three above.
    public const string Loopback = "127.0.0.1";
    public const int AetherListenPort = 10819;
    public const int SecondaryOffset = 3;
    public const int SecondaryPort = AetherListenPort + SecondaryOffset; // 10822

    // Tags copied from PattN Global.cs.
    public const string SecondarySocksTag = "secondary-socks";
    public const string ExitNodeTag = "exit-node";

    // WayOut tags for the serving side of the chain.
    public const string AetherEntryTag = "aether-entry";
    public const string ExitOutTag = "exit-out";
    public const string LocalInboundTag = "socks-in";

    // brain-constants.json: entry.
    public const string BlockedSni = "www.cloudflare.com";

    // brain-constants.json: selection.
    public const int BatchWidth = 15;
    public const int Spares = 4;

    // brain-constants.json: list.
    public const int CacheFreshHours = 12;
    public const int UsableListFloor = 1000;
    public const int ListSizeCapBytes = 16777216;

    // brain-constants.json: logCapKb. Plan section 10 rotating cap.
    public const int LogCapBytes = 512 * 1024;

    // Plan section 3, PattN AetherCoreLoad.UpstreamWait: Xray first,
    // wait for the secondary inbound up to 5 seconds, then Aether.
    public static readonly TimeSpan SecondaryListenWait = TimeSpan.FromSeconds(5);

    // scripts/pins.env, named in the log header so a shared log says
    // exactly which cores produced it. Bump only with pins.env.
    public const string AetherVersion = "v2.5.4";
    public const string XrayVersion = "v26.12.20";
}
