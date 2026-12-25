// SPDX-License-Identifier: AGPL-3.0-only
// The app head wired to the engine. Before M6 nothing subscribed
// to the intents: Connect, Next exit, mode, country and LAN were
// surfaces over a state object nobody drove. This controller is
// the one place that drives ChainSupervisor, CheckedFirstSelection,
// ListBootstrap, SystemProxySession and the elevated helper TUN,
// and writes AppState steps, log, status and traffic from what
// actually happened.
//
// Missing Engine/Windows surface, named plainly (those projects
// are out of the M6 edit scope, so this uses what exists):
// 1. No config link parser existed; ConfigLinkParser in this
//    project fills it.
// 2. ChainConfig has no LAN bind/auth or stats surface;
//    InboundConfig post-processes the Engine JSON and the serving
//    config is swapped in after selection. Serving and ServingTun
//    take the selection credentials (SelectionResult.Credentials):
//    the secondary inbound is password authenticated and only
//    Aether, proving those credentials to the supervisor config,
//    may reach the freedom exit-node. The supervisor serving and
//    test configs bind that exit-node to the physical uplink
//    (default-route interface, never xray_tun) before TUN rises,
//    because Aether egress rides the supervisor secondary; the
//    helper TUN config bind alone was an unused road and egress
//    looped into xray_tun.
// 3. ChainSupervisor cannot stop Xray alone, so TUN runs a second
//    Xray under the helper (tun-in plus its own loopback inbound
//    on free ports) while the supervisor Xray keeps serving the
//    local SOCKS and the Aether secondary. Aether egress still
//    rides the supervisor secondary rule 0 to exit-node, and both
//    exits chain through Aether, never direct. Exit switch
//    restarts the helper TUN core under the kill-switch blocking
//    hold; that brief TUN gap fails closed, never open. The TUN
//    config file carries the secondary credentials, so it is
//    deleted on TUN stop, on every TUN failure road, and at
//    launch if a crash left it behind. Its secondary inbound
//    moves off the fixed port; Aether upstream stays on the
//    supervisor secondary and is never repointed at the TUN one.
// 4. DecisiveLog has no line event, so core output lands in the
//    log file only; the window log shows controller steps and
//    incidents. No traffic stats API exists either, so counters
//    come from the core's own xray api statsquery road.
// 5. SingleInstance forwards no payload, so a second launch with
//    the connect argument leaves a request file the first
//    instance reads on focus (App.xaml.cs).
//
// Nothing here is device-proven yet. Compile plus reading is not
// proof; the M6 gate is a real Windows machine on a real road.
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json;
using WayOut.Core;
using WayOut.Engine;
using WayOut.Windows;

namespace WayOut.App;

// Registry of in-flight gated operations (connect, next exit,
// reselect, mode change, LAN apply). Purpose: Disconnect must be
// able to cancel the operation holding or waiting for the gate,
// not only a connect; on a fragile Iran road a mode change can
// sit in a UAC prompt or a reselection can probe for a minute,
// and the user's Disconnect tap must win at once. Each operation
// registers its own source before waiting for the gate, passes
// the token through every await it owns, and unregisters in its
// finally, which disposes the source on every road including
// success. Teardown itself never registers: it runs on
// CancellationToken.None roads, so cancelling operations can
// never cancel the cleanup that follows them.
public sealed class OperationGate
{
    private readonly object _lock = new();
    private readonly HashSet<CancellationTokenSource> _live = new();

    public CancellationTokenSource Register()
    {
        var cts = new CancellationTokenSource();
        lock (_lock) _live.Add(cts);
        return cts;
    }

    // Unregister and dispose. Safe to call once per Register;
    // a second call finds nothing and does nothing.
    public void Unregister(CancellationTokenSource cts)
    {
        bool removed;
        lock (_lock) removed = _live.Remove(cts);
        if (removed) cts.Dispose();
    }

    // Cancel every registered operation. Sources an operation
    // is concurrently unregistering may already be disposed;
    // that race is expected and swallowed per source.
    public void CancelAll()
    {
        CancellationTokenSource[] snapshot;
        lock (_lock) snapshot = _live.ToArray();
        foreach (var cts in snapshot)
        {
            try { cts.Cancel(); }
            catch (ObjectDisposedException) { /* already done */ }
        }
    }

    public int LiveCount
    {
        get { lock (_lock) return _live.Count; }
    }
}

public sealed partial class AppController : IDisposable
{
    private const string ListUrl =
        "https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt";
    // Shared selection budget, Android act shape: at most 48
    // distinct tested, or 36 seconds with zero proved.
    private const int SelectionTestedBudget = 48;
    private static readonly TimeSpan SelectionZeroBudget =
        TimeSpan.FromSeconds(36);
    // Entry and systemic chain failures in a row: this many is a
    // dead core or a busy road, not a refused name, and selection
    // stops instead of burning the plan. Poison candidates are
    // isolated inside selection and never count here.
    private const int MaxConsecutiveChainFailures = 4;
    // One probe round, the EntryRotation quick budget's round.
    private static readonly TimeSpan ProbeTimeout =
        TimeSpan.FromSeconds(EntryRotation.ProbeRoundSeconds);
    private static readonly TimeSpan WholeStartCeiling =
        TimeSpan.FromSeconds(BrainConstants.WholeStartCeilingSeconds);
    // Spare verification lifetime, Android SPARE_REPROBE_MS
    // copied exactly (Engine.kt): a spare verified longer ago
    // than this is never swapped in unproven, because exits on
    // this road move and die inside minutes. Expired spares
    // drop at take time and the switch reselects fresh instead;
    // no re-probing beside live serving, the Android rule.
    public const long SpareReprobeMs = 300_000;
    // Post-connect fan-out spacing: one background road at a
    // time, this far apart, behind received-traffic proof, so
    // prove, refresh, announcements, geo and subscriptions do
    // not pile onto a just-proven fragile entry at once.
    public const int FanOutStepDelaySeconds = 5;

    public static bool SpareVerificationExpired(
        long verifiedAtMs, long nowMs) =>
        verifiedAtMs <= 0 || nowMs - verifiedAtMs > SpareReprobeMs;

    // A queued core death is fatal only if the session is still
    // connected and the supervisor is actually dead when the
    // operation that masked the event has ended. A supervisor
    // back to Running means the operation recovered the chain;
    // Starting or Stopping is a transition another road owns.
    public static bool CoreDeathStillFatal(
        bool connected, ChainState supervisorState) =>
        connected && supervisorState is ChainState.Stopped
            or ChainState.Failed;

    // A mid-session core death (crash, OOM, antivirus) earns
    // entry recovery like Android, bounded: two recoveries
    // without received traffic between them, then the honest
    // teardown. Received traffic resets the count in the
    // watcher, so a death months later recovers again.
    public static bool CoreDeathRecoveryAllowed(
        int recoveriesWithoutTraffic) =>
        recoveriesWithoutTraffic < 2;

    // ARM64 TUN is native: pins.env carries the founded
    // patterniha Xray windows-arm64 asset whose zip holds the
    // arm64 wintun.dll, and verify-exe.py refuses a package
    // whose Xray or wintun machine type mismatches its arch.
    // Only Aether runs x64 emulated there. No arch gate here;
    // a wrong-arch driver is a packaging failure, caught
    // before shipping, not a runtime refusal.


    private readonly Settings _settings;
    private readonly AppState _state;
    private readonly string _stateDir;
    private readonly string _exeDir;
    private readonly EngineFolders _folders;
    private readonly DecisiveLog _log;
    private readonly ChainSupervisor _supervisor;
    private readonly CheckedFirstSelection _selection;
    private readonly SystemProxySession _systemProxy;
    private readonly SavedExitsStore _saved;
    private readonly SubscriptionsStore _subscriptions;
    private readonly SubscriptionFetcher _subscriptionFetcher;
    private readonly AnnouncementStore _announcements;
    private readonly LearnedMemoryStore _learnedStore;
    private readonly SemaphoreSlim _gate = new(1, 1);

    private HelperClient? _helper;
    private bool _tunUp;
    // Egress bind: _egressInterface is the physical uplink the
    // supervisor exit-node must bind to before TUN rises;
    // _boundInterface is what the running supervisor config
    // actually carries. They differ only until the bind swap.
    private string? _egressInterface;
    private string? _boundInterface;
    // Guest bind snapshot discipline: _appliedGuestBind is what
    // the running Xray actually bound, promoted only on a
    // successful swap, selection serve or pair restart, never
    // in the config builder (it runs for candidates that may
    // be poisoned). _pendingGuestBind is the snapshot the last
    // built serving config carries. A probe-failed bind is
    // suppressed by address:port key until the snapshot moves,
    // so selection retries never re-probe and never poison
    // candidates for a guest socket failure.
    private TunVerificationRunner.LanShareAddress? _appliedGuestBind;
    private TunVerificationRunner.LanShareAddress? _pendingGuestBind;
    private string? _guestProbeFailedKey;
    private bool _guestFailureNarrated;
    // Firewall verdict missing or blocked and no ensure has
    // fixed it: the guest stays down rather than raising into
    // the Windows prompt, whose cancel leaves block rules
    // that beat any later allow. The saved sharing choice
    // stands; a toggle or a standing-helper ensure clears it.
    private bool _lanFirewallBlocked;
    private bool _strandedKillSwitch;
    private bool _pendingListRefresh;
    // List recovery latch and evidence, one incident per connect:
    // the source that served, whether recovery already ran, and
    // whether a real selection round tested and proved zero.
    private ListSource _listSource = ListSource.None;
    private bool _listRecovered;
    private int _selectionTested;
    private int _selectionProved;
    // Poison candidates isolated this connect, removed from every
    // later batch; good candidates stay reusable across attempts.
    private readonly HashSet<string> _poisonIds = new(StringComparer.Ordinal);
    // Entry identity for this connect: hashed network key, known
    // MCI verdict, learned record, and the attempt now running.
    private string _networkKey = "other";
    private bool _knownMci;
    private LearnedNetwork? _learned;
    private EntryAttempt? _entryAttempt;
    private int _consecutiveChainFailures;
    private int _tunLocalPort;
    private int _apiPort;
    private int _tunApiPort;
    // Persistent stats connections, one per api port, recreated
    // when the port changes: no xray api process per tick.
    private XrayStatsClient? _statsClient;
    private XrayStatsClient? _tunStatsClient;
    private ParsedCandidate? _serving;
    // Next-exit policy memory: last served exits, deprioritized
    // on a next press only. Star, pin and exact picks and the
    // watcher road never read it.
    private readonly NextExitPolicy.RecentExits _recentExits =
        new();
    private SecondaryCredentials? _credentials;
    private readonly Queue<ParsedCandidate> _spares = new();
    // Verification stamp per spare candidate id, the take-time
    // expiry evidence. The queue shape stays for the watcher
    // partial; stamps restamp on every refill and on the
    // previous-serving enqueue, and expired spares are pruned
    // before any take road in this file and on the session tick
    // before the watcher can switch.
    private readonly Dictionary<string, long> _spareVerifiedAtMs =
        new(StringComparer.Ordinal);
    // Country a spare actually proved in selection, by candidate
    // id. Remark country is a claim; a spare proven in Automatic
    // must not serve a country pool on its remark alone.
    private readonly Dictionary<string, string> _spareProvenCountry =
        new(StringComparer.Ordinal);
    private IReadOnlyList<string> _poolLines = Array.Empty<string>();
    // Parsed pools, keyed by PoolContentKey over the pool
    // identity and its exact lines: any content move, at any
    // count, re-parses; identical content never does. Four
    // entries bound memory (Automatic plus the countries a
    // user actually alternates), oldest evicted; a single
    // entry re-parsed fourteen thousand lines on every
    // country switch back. The last lines reference plus
    // pool is the fast path: the standing list object is
    // the same object between builds, so its content key
    // is not re-hashed over every line each time.
    private readonly Dictionary<string, List<ParsedCandidate>>
        _poolCache = new(StringComparer.Ordinal);
    private readonly Queue<string> _poolCacheOrder = new();
    private IReadOnlyList<string>? _poolCacheLines;
    private string _poolCachePool = "";
    private string _poolCacheKey = "";
    // One list bootstrap for the app lifetime, each road passing
    // its own download, so its parsed-list cache spans startup
    // counts, connect, refresh and recovery instead of each road
    // re-parsing the whole list on a fresh instance.
    private ListBootstrap? _listBootstrap;
    private string _countryCountsKey = "";
    private IReadOnlyList<string>? _countryCountsLines;
    // Standing TUN shape from the last successful TUN core start,
    // the exit-switch light road's evidence (TunSwitchCost).
    // Read only by a switch restart while _tunUp stands; a fresh
    // TUN rise overwrites it on success.
    private TunSwitchShape? _tunStanding;
    private long _sessionGeneration;
    // Tuple signature, compared by value: Notify rides the 1s
    // session tick, so the unchanged road must allocate nothing.
    // The store versions cover every saved and subscription
    // field SyncPoolState reads (entries, pin, exact pick,
    // names, counts) exactly, where the old joined signature
    // read only counts and raw lengths. Null forces one resync.
    private (string Pool, string Country, bool KillSwitch,
        bool Routing, bool Split, string ServingId,
        long SavedVersion, long SubscriptionsVersion,
        int SubscriptionRowsVersion)?
        _poolStateSignature;
    // Subscriptions fetching right now, manual or auto: the row
    // refresh button disables under its id, and the store guard
    // beneath refuses a second fetch of the same subscription
    // whatever road asks. Every change bumps the rows version
    // in state so the sheet rerenders the busy road at once.
    private readonly HashSet<string> _refreshingSubscriptions =
        new(StringComparer.Ordinal);
    private readonly object _refreshingGate = new();
    // Half-hourly auto-update sweep while the tunnel stands,
    // Android cadence: a 12 hour crossing inside a long session
    // updates without waiting for a reconnect. The post-connect
    // fan-out is the first sweep; the session loop fires the
    // rest, one sweep at a time, through the serving SOCKS.
    internal const int SubscriptionSweepMinutes = 30;
    private DateTimeOffset _nextSubscriptionSweepUtc =
        DateTimeOffset.MaxValue;
    private int _subscriptionSweepRunning;
    // Routing-off narration once per session: RoutingOptionsLocked
    // runs at every serving build, and repeating the step at each
    // switch buries the session steps. Geo downloads in the
    // post-connect fan-out, never blocking serving or TUN, and
    // routing joins at the next serving rebuild once it lands.
    private long _geoRoutingOffNarratedGeneration = -1;

    internal static bool SubscriptionSweepDue(
        DateTimeOffset now, DateTimeOffset nextSweepUtc,
        bool connected, bool sweepRunning) =>
        connected && !sweepRunning && now >= nextSweepUtc;
    private IReadOnlyList<string> _aetherArguments = Array.Empty<string>();
    private CancellationTokenSource? _connectCts;
    private int _connectIntent;
    private CancellationTokenSource? _sessionCts;
    private volatile bool _queuedTeardownPending;
    private bool _operating;
    private DateTimeOffset? _connectCeiling;
    private readonly OperationGate _operations = new();
    // Core death that arrived while an operation held the gate:
    // queued, never dropped, rechecked when the operation ends.
    private readonly object _coreDeathLock = new();
    private int _coreDeathRecoveries;
    private volatile bool _networkAddressChanged;
    // Guest twin of the flag above, consumed only by a guest
    // poll that actually resolves the snapshot: a network
    // change pending or an operation standing suppresses that
    // poll, and the address event must not be lost with it.
    private volatile bool _guestBindCheckPending;
    private (string Layer, int ExitCode)? _pendingCoreDeath;
    private bool _disposed;
    private long _lastDownTotal;
    private long _lastUpTotal;
    private DateTime _lastSampleAt = DateTime.UtcNow;
    // One sampler at a time: the session loop, an operation
    // and the outside-dead wait can all reach the counters in
    // the same second, and two samples composing deltas over
    // the same totals manufacture or lose bytes.
    private int _sampling;
    private int _probeFailures;

    /// <summary>Every state write, with whether the user caused it.
    /// The tray balloon and the window render both hang off this.</summary>
    public event Action<bool>? StateChanged;
    public event Action<Announcement>? AnnouncementAvailable;

    public AppController(Settings settings, AppState state, AppIntents intents)
    {
        _settings = settings;
        _state = state;
        _stateDir = Settings.StateDir();
        _exeDir = AppContext.BaseDirectory;
        Directory.CreateDirectory(_stateDir);
        _folders = new EngineFolders(_stateDir, Path.Combine(_exeDir, "bin"));
        _log = new DecisiveLog(_folders.LogFile);
        _supervisor = new ChainSupervisor(_folders, _log);
        _selection = new CheckedFirstSelection(_supervisor, _log);
        _systemProxy = new SystemProxySession(_stateDir, _log);
        _saved = new SavedExitsStore(
            Path.Combine(_stateDir, "saved-exits.json"));
        _subscriptions = new SubscriptionsStore(
            Path.Combine(_stateDir, "subscriptions.json"));
        _subscriptionFetcher = new SubscriptionFetcher(this);
        _announcements = new AnnouncementStore(
            Path.Combine(_stateDir, "announcements.json"));
        _learnedStore = new LearnedMemoryStore(
            Path.Combine(_stateDir, "aether-networks.json"), _log);
        if (_announcements.WelcomeSeen)
            _settings.FirstRunNoticeShown = true;
        _supervisor.CoreDied += OnCoreDied;
        System.Net.NetworkInformation.NetworkChange
            .NetworkAddressChanged += OnNetworkAddressChanged;

        intents.ConnectRequested += () => Fire(ConnectAsync(causedByUser: true));
        intents.DisconnectRequested += () => Fire(DisconnectAsync(causedByUser: true));
        intents.NextExitRequested += () => Fire(NextExitAsync());
        intents.ModeRequested += mode => Fire(SetModeAsync(mode));
        intents.CountryRequested += code => Fire(SetCountryAsync(code));
        intents.PoolRequested += pool => Fire(SetPoolAsync(pool));
        intents.StarRequested += () => Fire(ToggleStarAsync());
        intents.PinRequested += () => Fire(TogglePinAsync());
        intents.SavedExactRequested += raw => Fire(PickSavedExactAsync(raw));
        intents.RemoveSavedRequested += raw => Fire(RemoveSavedAsync(raw));
        intents.RestoreSavedRequested += entry => Fire(RestoreSavedAsync(entry));
        intents.SubscriptionRequested += id =>
            Fire(SelectSubscriptionAsync(id));
        intents.SingleConfigRequested += id =>
            Fire(PickSingleConfigAsync(id));
        intents.SubscriptionConfigRequested += (id, raw) =>
            Fire(PickSubscriptionConfigAsync(id, raw));
        intents.AddSubscriptionRequested += input =>
            Fire(AddSubscriptionInputAsync(input));
        intents.RemoveSubscriptionRequested += id =>
            Fire(RemoveSubscriptionAsync(id));
        intents.RefreshSubscriptionRequested += id =>
            Fire(RefreshSubscriptionAsync(id,
                _sessionCts?.Token ?? CancellationToken.None));
        intents.SubscriptionAutoUpdateRequested +=
            SetSubscriptionAutoUpdate;
    }

    private void OnNetworkAddressChanged(
        object? sender, EventArgs e)
    {
        _networkAddressChanged = true;
        // Sharing off, no guest road stands to move: the event
        // arms no guest check, so the watcher spends no poll
        // on a bind nobody serves. Turning sharing on resolves
        // a fresh snapshot on the toggle road.
        if (_settings.LanOn) _guestBindCheckPending = true;
    }

    private void Fire(Task task) =>
        task.ContinueWith(t =>
        {
            var ex = t.Exception?.GetBaseException();
            if (ex is not null)
                _log.Incident("fire",
                    ("error", ex.GetType().Name),
                    ("detail", ex.Message));
        }, TaskContinuationOptions.OnlyOnFaulted);

    // Cancel a source another road may be disposing at the same
    // moment (teardown disposes the session source under the
    // gate while Disconnect cancels it before the gate).
    private static void SafeCancel(CancellationTokenSource? cts)
    {
        try { cts?.Cancel(); }
        catch (ObjectDisposedException) { /* already torn down */ }
    }

    // ---- startup -------------------------------------------------

    public void Initialize()
    {
        _state.Mode = _settings.ConnectionMode;
        _state.SelectedCountryCode = _settings.ExitCountryCode;
        _state.PoolSelection = _settings.PoolSelection;
        _state.KillSwitchEnabled = _settings.KillSwitch;
        _state.RoutingEnabled = _settings.RoutingEnabled;
        _state.SplitEnabled = _settings.SplitEnabled;
        _state.FirstRunNoticeShown = _settings.FirstRunNoticeShown;
        SyncPoolState();
        _state.SocksPort = _settings.SocksPort;
        RestoreLanToState();
        EnsureLanCredentials();
        _log.Header(UpdateCheck.CurrentVersion(),
            File.Exists(SeedFile) ? "seed-present" : "seed-missing",
            File.Exists(CacheFile)
                ? $"{(DateTime.UtcNow - File.GetLastWriteTimeUtc(CacheFile)).TotalHours:0.0}h"
                : "no-cache");
        // A credential-bearing TUN config a crash left
        // behind is deleted at launch, never reused.
        DeleteTunConfigFile();
        // Credential-bearing supervisor chain config a crash
        // left behind dies at launch too, same road as TUN.
        try
        {
            var staleChain = Path.Combine(_stateDir, "chain.json");
            if (File.Exists(staleChain)) File.Delete(staleChain);
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            _log.Incident("chain", ("leg", "stale-config-delete"),
                ("error", ex.GetType().Name));
        }
        DetectStrandedKillSwitch();
        // Bundled geo seed at launch: a fresh
        // install routes from the trimmed seed at once instead
        // of waiting serially on a geo download, and a corrupt
        // or missing standing file heals before first connect.
        ExtractGeoSeed();
        // Crash recovery before anything else touches the proxy.
        try
        {
            var (verdict, restored) = _systemProxy.RecoverOnLaunch();
            if (verdict == RecoveryDecision.Verdict.StaleOursRestore)
                AddStep(restored?.Ok == true
                    ? "Previous system proxy restored"
                    : "Previous system proxy could not be restored");
            else if (verdict is RecoveryDecision.Verdict.UserChangedSince
                     or RecoveryDecision.Verdict.Corrupt)
            {
                _state.ProxyRecoveryPending = true;
                AddStep("A previous system proxy needs your ruling in Settings");
            }
        }
        catch (Exception ex)
        {
            _log.Incident("system-proxy", ("leg", "launch-recovery"),
                ("error", ex.GetType().Name));
        }
        // Country counts parse the whole list; that never
        // blocks first window paint. Counts land when ready,
        // connect parses through the same shared cache.
        Fire(Task.Run(() =>
        {
            LoadCountryCountsFromDisk();
            Notify(causedByUser: false);
        }));
        Notify(causedByUser: true);
    }

    private string CacheFile => Path.Combine(_stateDir, "list-cache.txt");
    private string SeedFile => Path.Combine(_exeDir, "mixed_seed.txt");
    private string HelperExe => Path.Combine(_exeDir, "WayOut.Helper.exe");
    private string TunConfigFile => Path.Combine(_stateDir, "chain-tun.json");

    // The TUN config carries the secondary credentials in plain
    // text for the helper core. It lives only while that core
    // runs: deleted on stop, on failure, and at launch.
    private void DeleteTunConfigFile()
    {
        try
        {
            if (File.Exists(TunConfigFile)) File.Delete(TunConfigFile);
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            _log.Incident("tun", ("leg", "config-delete"),
                ("error", ex.GetType().Name));
            AddLog($"TUN config delete failed: {ex.Message}");
        }
    }


    // ---- stranded kill switch ------------------------------------
    // Filters are persistent WFP objects: a crash strands them and
    // they keep blocking everything except the cores. Detection at
    // launch needs no elevation (read-only enumeration where
    // Windows allows it, else the marker), so launch never prompts
    // UAC just to look. The marker is written before install is
    // requested and cleared only after removal plus sweep are
    // confirmed, so a crash at any point after intent is detected.

    private string KillSwitchMarkerFile =>
        Path.Combine(_stateDir, KillSwitchMarker.FileName);

    private bool WriteKillSwitchMarker()
    {
        try
        {
            Directory.CreateDirectory(_stateDir);
            using var stream = new FileStream(KillSwitchMarkerFile,
                FileMode.Create, FileAccess.Write, FileShare.None);
            var bytes = System.Text.Encoding.UTF8.GetBytes(
                $"kill switch install requested {DateTimeOffset.UtcNow:O}\n");
            stream.Write(bytes, 0, bytes.Length);
            stream.Flush(flushToDisk: true);
            return true;
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            _log.Incident("kill-switch", ("leg", "marker-write"),
                ("error", ex.GetType().Name));
            AddLog($"kill switch marker write failed: {ex.Message}");
            return false;
        }
    }

    private void ClearKillSwitchMarker()
    {
        try
        {
            if (File.Exists(KillSwitchMarkerFile))
                File.Delete(KillSwitchMarkerFile);
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            _log.Incident("kill-switch", ("leg", "marker-clear"),
                ("error", ex.GetType().Name));
        }
    }

    private void DetectStrandedKillSwitch()
    {
        var markerPresent = File.Exists(KillSwitchMarkerFile);
        ProviderFilterState? enumerated = null;
        try
        {
            enumerated = WfpKillSwitch.TryCountProviderFilterStates();
        }
        catch (Exception ex) when (ex is DllNotFoundException
            or EntryPointNotFoundException)
        {
            enumerated = null;
        }
        if (KillSwitchMarker.MarkerIsStale(markerPresent,
                enumerated?.Enabled, enumerated?.Disabled))
            ClearKillSwitchMarker();
        var verdict = KillSwitchMarker.Decide(markerPresent,
            enumerated?.Enabled, enumerated?.Disabled);
        if (verdict == StrandedKillSwitch.None)
            return;
        _strandedKillSwitch = true;
        // Disabled-only filters block nothing: the sweep still
        // owes, but KillSwitchUp must not claim a holding block.
        _state.KillSwitchUp = verdict == StrandedKillSwitch.Stranded;
        if (!markerPresent) WriteKillSwitchMarker();
        AddStep("Kill switch");
        AddLog(KillSwitchMarker.Narration(verdict) +
               $" (marker={markerPresent} " +
               $"enabled={enumerated?.Enabled.ToString() ?? "unavailable"} " +
               $"disabled={enumerated?.Disabled.ToString() ?? "unavailable"})");
        _log.Incident("kill-switch", ("problem", "stranded"),
            ("marker", markerPresent.ToString()),
            ("verdict", verdict.ToString()),
            ("enabled", enumerated?.Enabled.ToString() ?? "unavailable"),
            ("disabled", enumerated?.Disabled.ToString() ?? "unavailable"));
    }

    // Elevated sweep road for stranded filters. Called on connect
    // (non-TUN modes; a TUN install cleans stale filters inside
    // its own helper session) and on disconnect/teardown. Only
    // ever runs when detection found something, so a clean launch
    // and a clean connect never prompt.
    private async Task<bool> SweepStrandedLockedAsync(CancellationToken ct)
    {
        if (!_strandedKillSwitch) return true;
        if (_helper is not null)
        {
            // A live helper session owns its filters; sweep is a
            // recovery road the helper refuses mid-session, and
            // StopHelperLockedAsync remove plus sweep is the road
            // that clears them there.
            return false;
        }
        if (!File.Exists(HelperExe))
        {
            AddLog($"stranded kill switch sweep refused: helper missing at {HelperExe}");
            return false;
        }
        if (!await LaunchHelperLockedAsync(ct).ConfigureAwait(false))
        {
            AddLog("stranded kill switch filters remain: elevation " +
                   "was declined or the helper could not start; " +
                   "direct traffic stays blocked, the chain cores " +
                   "are still permitted");
            return false;
        }
        try
        {
            var swept = await _helper!.SendAsync(
                new HelperRequest(HelperOp.SweepKillSwitch), ct)
                .ConfigureAwait(false);
            if (swept.Ok)
            {
                _strandedKillSwitch = false;
                _state.KillSwitchUp = false;
                ClearKillSwitchMarker();
                AddLog($"stranded kill switch swept: {swept.Message}");
                return true;
            }
            AddLog($"stranded kill switch sweep failed: {swept.Message}; " +
                   "filters remain up");
            return false;
        }
        finally
        {
            await StopHelperLockedAsync(removeKillSwitch: false)
                .ConfigureAwait(false);
        }
    }

    // Launch the elevated helper once; shared by TUN start and
    // the stranded sweep so decline narration has one source.
    private async Task<bool> LaunchHelperLockedAsync(CancellationToken ct)
    {
        _helper ??= new HelperClient();
        var outcome = await _helper.StartAsync(HelperExe, _stateDir, ct)
            .ConfigureAwait(false);
        var (allowed, _, narration) = ElevationRoad.Decide(outcome);
        AddLog(narration);
        if (!allowed)
            _log.Incident("tun", ("leg", _helper.LastFailureLeg),
                ("outcome", outcome.ToString()));
        if (!allowed)
        {
            // Keep the client: a cancelled UAC prompt may still be
            // standing, and its in-flight launch record is what
            // stops a reconnect raising a second prompt. The
            // client is disposed on clean helper stop or controller
            // dispose, never here.
            return false;
        }
        return true;
    }

    // The one shared bootstrap; its constructor download is the
    // direct road, tunnel and entry roads pass theirs per call.
    private ListBootstrap ListRoad => _listBootstrap ??= new ListBootstrap(
        CacheFile, SeedFile, _log,
        download: token => DownloadListAsync(token),
        isParseable: ConfigLinkParser.IsParseable);

    private void LoadCountryCountsFromDisk()
    {
        // Through the shared bootstrap's parsed cache, cache
        // first then seed at the same usable floor: startup
        // counts parse the list once and the connect after them
        // serves the identical parse instead of paying it again.
        var lines = ListRoad.ReadCachedOrSeedLines();
        if (lines is not null) UpdateCountryCounts(lines);
    }

    private void UpdateCountryCounts(IReadOnlyList<string> lines)
    {
        // Counts are a pure function of the exact lines; the
        // content key skips the remark walk when the same list
        // is counted again (startup, then connect, then a
        // refresh that landed identical content).
        if (ReferenceEquals(lines, _countryCountsLines))
            return;
        var key = PoolContentKey.Compute("country-counts", lines);
        if (key == _countryCountsKey)
        {
            _countryCountsLines = lines;
            return;
        }
        _countryCountsKey = key;
        _countryCountsLines = lines;
        var counts = new Dictionary<string, int>();
        foreach (var line in lines)
        {
            var code = ConfigLinkParser.CountryOfRemark(
                ConfigLinkParser.RemarkOf(line));
            if (code.Length == 2)
                counts[code] = counts.GetValueOrDefault(code) + 1;
        }
        _state.CountryCounts = counts;
    }

    // ---- state helpers -------------------------------------------

    private void SyncPoolState()
    {
        var signature = (
            _settings.PoolSelection, _settings.ExitCountryCode,
            _settings.KillSwitch, _settings.RoutingEnabled,
            _settings.SplitEnabled, _serving?.Candidate.Id ?? "",
            _saved.Version, _subscriptions.Version,
            _state.SubscriptionRowsVersion);
        if (signature == _poolStateSignature) return;
        _poolStateSignature = signature;
        // Entries copy only on a real change, never per Notify.
        var savedEntries = _saved.Entries;
        var subscriptionEntries = _subscriptions.Entries;
        _state.PoolSelection = _settings.PoolSelection;
        _state.SelectedCountryCode = _settings.ExitCountryCode;
        _state.SavedExits = savedEntries.Select(entry =>
            new SavedExitView(
                entry.Name, entry.Country, entry.ExitIp, entry.Raw))
            .ToList();
        HashSet<string> refreshing;
        lock (_refreshingGate)
            refreshing = new HashSet<string>(
                _refreshingSubscriptions, StringComparer.Ordinal);
        _state.Subscriptions = subscriptionEntries.Select(entry =>
            new SubscriptionView(
                entry.Id, entry.Name,
                SubscriptionsStore.MaskedDetail(entry),
                entry.Configs.Count, entry.IsSingle,
                entry.IsUrlSubscription, entry.AutoUpdate,
                refreshing.Contains(entry.Id),
                entry.Configs.Select(raw => new SubscriptionConfigView(
                    NameCleaning.Clean(
                        ConfigLinkParser.RemarkOf(raw), 100) is { Length: > 0 } remark
                        ? remark
                        : SubscriptionsStore.MaskedDetail(raw),
                    SubscriptionsStore.MaskedDetail(raw), raw)).ToList())).ToList();
        _state.SavedCount = _state.SavedExits.Count;
        _state.ExactPickRaw = _saved.ExactPickRaw;
        _state.SubscriptionCount = _state.Subscriptions.Count;
        _state.SubscriptionConfigCount =
            _state.Subscriptions.Sum(entry => entry.ConfigCount);
        _state.PoolLabel = _settings.PoolSelection switch
        {
            "SAVED" => "Saved exits",
            var pool when pool.StartsWith("SUB:", StringComparison.Ordinal) =>
                subscriptionEntries.FirstOrDefault(
                    entry => entry.Id == pool[4..])?.Name ?? "Subscriptions",
            var pool when pool.StartsWith("ONE:", StringComparison.Ordinal) =>
                subscriptionEntries.FirstOrDefault(
                    entry => entry.Id == pool[4..])?.Name ?? "Subscription",
            _ => "Automatic · checked first",
        };
        _state.ServingConfigName = _serving is null
            ? "" : NameCleaning.Clean(_serving.Name, 100);
        _state.ServingStarred = _serving is not null &&
            _saved.IsStarred(_serving.Raw);
        _state.ServingPinned = _serving is not null &&
            _saved.PinnedRaw == _serving.Raw;
        _state.KillSwitchEnabled = _settings.KillSwitch;
        _state.RoutingEnabled = _settings.RoutingEnabled;
        _state.SplitEnabled = _settings.SplitEnabled;
    }

    private void Notify(bool causedByUser)
    {
        SyncPoolState();
        StateChanged?.Invoke(causedByUser);
    }

    private long _nextStepId;

    private void AddStep(string step)
    {
        var (kind, tone) = SessionStep.Classify(step);
        var steps = new List<SessionStep>(_state.Steps);
        if (!SessionStep.Append(steps, new SessionStep(
                ++_nextStepId, DateTimeOffset.Now, kind, tone, step)))
            return;
        _state.Steps = steps;
        _log.Info("app", step);
    }

    private void AddLog(string line)
    {
        var lines = new List<string>(_state.LogLines)
            { DecisiveLog.Redact(line) };
        if (lines.Count > 200) lines.RemoveAt(0);
        _state.LogLines = lines;
        // File log too: AddLog lines name the exact failure leg
        // (helper, TUN, proxy) and the exported log is the
        // decisive evidence; UI-only lines left the 2026-12-23
        // TUN failure unnamed in the file Arman sent.
        _log.Info("app", DecisiveLog.Redact(line));
    }

    private bool SaveSettings()
    {
        if (_settings.TrySave(out var error)) return true;
        AddStep("Settings could not be saved");
        AddLog($"settings save failed: {error}");
        _log.Incident("settings", ("problem", "save-failed"), ("error", error));
        return false;
    }

    private void RestoreLanToState(
        TunVerificationRunner.LanShareAddress? snapshot = null)
    {
        _state.LanOn = _settings.LanOn;
        _state.LanAuthenticated = _settings.LanAuthenticated;
        _state.LanUser = _settings.LanUser;
        _state.LanPassword = _settings.LanPassword;
        // The panel shows the address other devices dial:
        // hotspot gateway first, then the real LAN IPv4 on the
        // physical uplink, never the 0.0.0.0 bind wildcard.
        // No usable address is said plainly.
        snapshot ??= _settings.LanOn ? ResolveGuestSnapshot() : null;
        _state.LanBind = !_settings.LanOn
            ? "127.0.0.1"
            : snapshot?.Ip ?? "no LAN address";
        _state.LanHotspot = _settings.LanOn &&
            snapshot?.Hotspot == true;
        _state.LanGuestFailed = _settings.LanOn &&
            (_lanFirewallBlocked ||
             (snapshot is not null &&
              (_guestProbeFailedKey == GuestKey(snapshot) ||
               AuthBlank())));
    }

    private void EnsureLanCredentials()
    {
        if (!_settings.LanOn || !_settings.LanAuthenticated) return;
        var changed = false;
        if (_settings.LanUser.Length == 0) { _settings.LanUser = "wayout"; changed = true; }
        if (_settings.LanPassword.Length == 0)
        {
            _settings.LanPassword = Convert.ToBase64String(
                    RandomNumberGenerator.GetBytes(12))
                .Replace('+', '-').Replace('/', '_').TrimEnd('=');
            changed = true;
        }
        if (changed) SaveSettings();
        RestoreLanToState();
    }

    private bool AuthBlank() =>
        _settings.LanAuthenticated &&
        (_settings.LanUser.Trim().Length == 0 ||
         _settings.LanPassword.Trim().Length == 0);

    private string GuestKey(
        TunVerificationRunner.LanShareAddress snapshot) =>
        snapshot.Ip + ":" + _state.SocksPort;

    /// <summary>Fresh guest snapshot for the share panel: the
    /// guide says reopen this panel after joining Wi-Fi or
    /// starting the hotspot, so opening it re-reads the
    /// adapters instead of rendering the stale bind. Android
    /// re-reads on every panel refresh; this is that road.</summary>
    public void RefreshLanBindForPanel()
    {
        RestoreLanToState();
    }

    private static TunVerificationRunner.LanShareAddress?
        ResolveGuestSnapshot()
    {
        try
        {
            return TunVerificationRunner.LanShareAddressNow();
        }
        catch (Exception ex) when (ex is NetworkInformationException
            or SocketException)
        {
            return null;
        }
    }

    // Bind preflight, the exact sockets Xray will bind, TCP
    // and UDP held at once then released: success also proves
    // the address is still assigned. A guest bind failure
    // inside Xray is indistinguishable from a dead core and a
    // failed swap stops the pair, so the failure must be
    // found here, before any swap, and degrade sharing alone.
    // Skipped when the snapshot is the applied bind: the
    // listener on that socket is our own Xray and the probe
    // would false-fail every exit switch.
    private bool GuestBindProven(
        TunVerificationRunner.LanShareAddress snapshot)
    {
        if (_appliedGuestBind?.Ip == snapshot.Ip &&
            _supervisor.State == ChainState.Running)
            return true;
        var key = GuestKey(snapshot);
        if (_guestProbeFailedKey == key) return false;
        string? failure = null;
        TcpListener? tcp = null;
        UdpClient? udp = null;
        try
        {
            var address = IPAddress.Parse(snapshot.Ip);
            tcp = new TcpListener(address, _state.SocksPort);
            tcp.Start();
            udp = new UdpClient(
                new IPEndPoint(address, _state.SocksPort));
        }
        catch (Exception ex) when (ex is SocketException
            or FormatException)
        {
            failure = ex is SocketException socket
                ? socket.SocketErrorCode.ToString()
                : "bad-address";
        }
        finally
        {
            udp?.Dispose();
            tcp?.Stop();
        }
        if (failure is null)
        {
            if (_guestProbeFailedKey is not null &&
                _guestProbeFailedKey != key)
            {
                _guestProbeFailedKey = null;
                _guestFailureNarrated = false;
            }
            return true;
        }
        _guestProbeFailedKey = key;
        _log.Incident("lan", ("problem", "guest-bind-failed"),
            ("error", failure),
            ("hotspot", snapshot.Hotspot.ToString()));
        if (!_guestFailureNarrated)
        {
            _guestFailureNarrated = true;
            AddStep("Sharing could not start on this network");
        }
        return false;
    }

    // No physical bind, no guest inbound: the wildcard fallback
    // would collide with the loopback inbound on the same port
    // or open every interface while the panel says no LAN
    // address. Sharing stays chosen, the guest road waits for
    // a network, and the panel already says so plainly. The
    // same guest-off degradation covers a probe-failed bind
    // and blank auth: the session never dies for sharing.
    // One snapshot per operation: callers that also install
    // the WFP permit or show the panel pass theirs in, so the
    // permit, the inbound and the QR can never name three
    // addresses from three enumerations.
    private LanSettings CurrentLan(
        TunVerificationRunner.LanShareAddress? snapshot = null,
        bool guestOff = false)
    {
        snapshot ??= _settings.LanOn ? ResolveGuestSnapshot() : null;
        var on = _settings.LanOn && !guestOff &&
            !_lanFirewallBlocked &&
            snapshot is not null && !AuthBlank() &&
            GuestBindProven(snapshot);
        _pendingGuestBind = on ? snapshot : null;
        return new LanSettings(
            on,
            _settings.LanAuthenticated,
            _settings.LanUser, _settings.LanPassword,
            snapshot?.Ip ?? "");
    }

    // The one kill switch install request shape, both install
    // sites and the LAN toggle reinstall alike, so the LAN guest
    // permit can never ride one install and vanish on the next.
    // Live socks port, not the settings wish: a busy-port repick
    // moves the guest inbound with it. LAN off sends no road.
    // No explicit snapshot means the applied bind is the truth:
    // the permit names the guest Xray actually bound, never a
    // fresh enumeration that could permit one address while
    // the inbound stands on another. Explicit snapshot is the
    // toggle and guest-move roads, permit before inbound.
    private HelperRequest KillSwitchInstallRequest(
        ulong? luid = null,
        TunVerificationRunner.LanShareAddress? snapshot = null,
        bool snapshotExplicit = false)
    {
        // Explicit null is a vanished guest: no road, never
        // the applied bind resurrected into the permit.
        var lan = snapshotExplicit
            ? CurrentLan(snapshot, guestOff: snapshot is null)
            : _appliedGuestBind is not null
                ? CurrentLan(_appliedGuestBind)
                : CurrentLan(null, guestOff: _serving is not null);
        return new HelperRequest(
            HelperOp.InstallKillSwitch,
            XrayPath: _folders.XrayFile, AetherPath: _folders.AetherFile,
            TunInterfaceLuid: luid,
            LanListenPort: lan.On ? _state.SocksPort : null,
            LanListenAddress: lan.On ? lan.Bind : null);
    }

    private (int Port, string Address) LanListenShape(
        TunVerificationRunner.LanShareAddress? snapshot = null)
    {
        // Applied truth, same discipline as the permit above:
        // the standing TUN shape records the bound guest, so a
        // later switch comparison judges the real road.
        var lan = snapshot is not null
            ? CurrentLan(snapshot)
            : _appliedGuestBind is not null
                ? CurrentLan(_appliedGuestBind)
                : CurrentLan(null, guestOff: _serving is not null);
        return lan.On ? (_state.SocksPort, lan.Bind) : (0, "");
    }

    // Reinstall standing filters with the current LAN road after
    // a live LAN toggle under TUN plus kill switch. The helper
    // replaces the set under the blocking hold; no new UAC, the
    // session already stands. False names the failure, caller
    // decides revert versus stale-permit narration.
    // A reinstall maintains a set this session installed, or
    // installs under the setting. Stranded filters with the
    // setting off are never reinstalled into a fresh set: the
    // only road for them is the sweep, so a LAN toggle or a
    // guest bind move cannot resurrect a kill switch the user
    // turned off. A standing session set (setting toggled off
    // mid-session, filters not stranded) still maintains its
    // LAN permit until teardown, as before.
    internal static bool KillSwitchReinstallAllowed(
        bool settingOn, bool stranded) => settingOn || !stranded;

    private async Task<bool> ReinstallKillSwitchLockedAsync(
        CancellationToken ct,
        TunVerificationRunner.LanShareAddress? snapshot = null,
        bool snapshotExplicit = false)
    {
        if (_helper is null || !_state.KillSwitchUp) return true;
        if (!KillSwitchReinstallAllowed(
                _settings.KillSwitch, _strandedKillSwitch))
        {
            var swept = await _helper.SendAsync(
                new HelperRequest(HelperOp.SweepKillSwitch), ct)
                .ConfigureAwait(false);
            if (swept.Ok)
            {
                _strandedKillSwitch = false;
                _state.KillSwitchUp = false;
                ClearKillSwitchMarker();
                AddLog("stranded kill switch swept instead of " +
                       "reinstalled, setting is off");
                return true;
            }
            AddLog("stranded kill switch remains, setting is " +
                   $"off, reinstall refused: {swept.Message}");
            return false;
        }
        var reply = await _helper.SendAsync(
            KillSwitchInstallRequest(
                TunVerificationRunner.AdapterLuid(), snapshot,
                snapshotExplicit), ct)
            .ConfigureAwait(false);
        if (!reply.Ok)
            AddLog($"kill switch LAN reinstall failed: {reply.Message}");
        return reply.Ok;
    }

    // Windows Firewall guest road. A correct standing rule
    // costs nothing: the read-only verdict gates elevation.
    // Missing or blocked, the elevated helper adds the narrow
    // rule pair, but elevation only ever rides the user's own
    // sharing toggle or a helper session already standing for
    // TUN; a connect never surprises with UAC for sharing.
    // Declined or failed, the prompt narration stands: Windows
    // may still ask when the guest first listens, and Allow
    // there is the same road by hand.
    private bool _firewallNarrated;

    // Elevation for the firewall rule rides a helper already
    // standing for TUN, or a clean launch that stops right
    // after the rule. With TUN up or filters standing but no
    // live helper, a fresh helper owns neither the core nor
    // the filters; launching one for the rule would leave it
    // elevated behind the session and mask the dead owner, so
    // the rule road narrates and suppresses instead.
    internal static bool FirewallHelperLaunchAllowed(
        bool helperStanding, bool tunUp, bool killSwitchUp) =>
        helperStanding || (!tunUp && !killSwitchUp);

    private async Task<bool> EnsureLanFirewallLockedAsync(
        bool userAction, CancellationToken ct,
        TunVerificationRunner.LanShareAddress? snapshot = null)
    {
        if (!_settings.LanOn) return true;
        var verdict = LanFirewall.Check(
            _folders.XrayFile, _state.SocksPort);
        if (verdict == LanFirewallVerdict.Allowed)
        {
            _firewallNarrated = false;
            _lanFirewallBlocked = false;
            return true;
        }
        snapshot ??= _appliedGuestBind ?? ResolveGuestSnapshot();
        var helperStanding = _helper is { IsConnected: true };
        if ((helperStanding || userAction) && snapshot is not null &&
            FirewallHelperLaunchAllowed(
                helperStanding, _tunUp, _state.KillSwitchUp))
        {
            var launchedHere = false;
            try
            {
                if (!helperStanding)
                {
                    if (!File.Exists(HelperExe) ||
                        !await LaunchHelperLockedAsync(ct)
                            .ConfigureAwait(false))
                        throw new InvalidOperationException(
                            "elevation declined or helper missing");
                    launchedHere = true;
                }
                var reply = await _helper!.SendAsync(
                    new HelperRequest(
                        HelperOp.EnsureLanFirewallRule,
                        LanListenPort: _state.SocksPort,
                        LanListenAddress: snapshot.Ip), ct)
                    .ConfigureAwait(false);
                if (reply.Ok)
                {
                    AddLog("LAN firewall rules stand: " +
                        reply.Message);
                    _lanFirewallBlocked = false;
                    _firewallNarrated = false;
                    return true;
                }
                AddLog($"LAN firewall rule refused: {reply.Message}");
            }
            catch (Exception ex) when (ex is not
                OperationCanceledException)
            {
                AddLog($"LAN firewall road failed: {ex.Message}");
            }
            finally
            {
                // A helper launched only for the rule never
                // stays elevated: it installed no filters and
                // started no core, so nothing it owns needs a
                // session. The launch gate below keeps this
                // road out of TUN and stranded-filter states,
                // where a fresh helper would mask the session
                // that actually owns them.
                if (launchedHere)
                    await StopHelperLockedAsync(
                        removeKillSwitch: false)
                        .ConfigureAwait(false);
            }
        }
        // Missing or blocked suppresses the guest; Unknown
        // (store unreadable, policy shapes) narrates but does
        // not kill a road that may already stand.
        if (verdict is LanFirewallVerdict.Missing
            or LanFirewallVerdict.Blocked)
            _lanFirewallBlocked = true;
        _log.Incident("lan",
            ("problem", "firewall-guest-road"),
            ("verdict", verdict.ToString()));
        if (!_firewallNarrated)
        {
            _firewallNarrated = true;
            AddStep(
                "Allow WayOut in Windows Firewall so other devices can connect");
        }
        RestoreLanToState(snapshot);
        return false;
    }

    // Pre-selection firewall verdict: the guest must not rise
    // into the Windows prompt during selection, so a missing
    // or blocked rule suppresses it before the serving config
    // builds. A standing helper after mode apply ensures the
    // rule and the guest rises then; proxy mode stays
    // suppressed and narrated until the user toggles sharing,
    // which is the consent road for elevation.
    private void CheckLanFirewallForConnect()
    {
        if (!_settings.LanOn) return;
        var verdict = LanFirewall.Check(
            _folders.XrayFile, _state.SocksPort);
        _lanFirewallBlocked = verdict is
            LanFirewallVerdict.Missing or
            LanFirewallVerdict.Blocked;
        if (_lanFirewallBlocked && !_firewallNarrated)
        {
            _firewallNarrated = true;
            AddStep(
                "Allow WayOut in Windows Firewall so other devices can connect");
        }
        _log.Incident("lan",
            ("problem", "firewall-connect-verdict"),
            ("verdict", verdict.ToString()));
    }

    // ---- connect -------------------------------------------------

    public async Task ConnectAsync(bool causedByUser)
    {
        if (_queuedTeardownPending) return;
        if (_state.IsConnected || _state.IsBusy) return;
        // One intent only: a second tap while the first waits for
        // the gate must not queue a second selection over the
        // session the first one is about to build.
        if (Interlocked.Exchange(ref _connectIntent, 1) == 1) return;
        // Registered like every gated operation, so Disconnect
        // cancels the gate wait and the connect itself through
        // one road; unregistered and disposed in the finally
        // below on success, failure and cancellation alike.
        var cts = _operations.Register();
        _connectCts = cts;
        var ct = cts.Token;
        try
        {
            await _gate.WaitAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            Interlocked.Exchange(ref _connectIntent, 0);
            if (_connectCts == cts) _connectCts = null;
            _operations.Unregister(cts);
            return;
        }
        try
        {
            if (_state.IsConnected || _state.IsBusy) return;
            _operating = true;
            _connectCeiling = DateTimeOffset.UtcNow + WholeStartCeiling;
            _state.State = ConnectionState.Connecting;
            _state.Steps = new List<SessionStep>();
            _state.SessionDownBytes = 0;
            _state.SessionUpBytes = 0;
            _state.DownloadBps = 0;
            _state.UploadBps = 0;
            _probeFailures = 0;
            EnsureLanCredentials();
            // Only-listed with no effective selection refuses
            // before any search, Android general-mode fail-closed:
            // zero allowed apps must never silently tunnel all.
            // Kill switch keeps split off entirely (narrated in
            // RoutingOptionsLocked), so it does not refuse here.
            if (_settings.ConnectionMode == ConnectionMode.Tun
                && OnlyListedEmpty())
            {
                AddLog("split tunneling only-listed selection " +
                       "is empty or all stale; refusing to " +
                       "tunnel every app");
                _log.Incident("tun",
                    ("leg", "split-only-listed"),
                    ("verdict", "no-effective-apps"));
                await FailLockedAsync(
                    "Select apps for split tunneling first",
                    causedByUser).ConfigureAwait(false);
                return;
            }
            PickLiveSocksPort();
            _consecutiveChainFailures = 0;
            _pendingListRefresh = false;
            _listSource = ListSource.None;
            _listRecovered = false;
            _selectionTested = 0;
            _selectionProved = 0;
            _poisonIds.Clear();
            ResetWatcherForConnect();
            NoteNetworkIdentity();
            // Stranded filters first, non-TUN modes only: a TUN
            // connect cleans stale filters inside its own helper
            // install, one prompt total. Decline narrates and the
            // connect continues; the cores are permitted either way.
            if (_strandedKillSwitch &&
                _settings.ConnectionMode != ConnectionMode.Tun)
            {
                await SweepStrandedLockedAsync(ct).ConfigureAwait(false);
                Notify(causedByUser);
            }
            // Name the physical uplink before selection when TUN is
            // the mode, so test and serving configs bind the
            // supervisor exit-node outside the TUN from the start.
            _egressInterface = _settings.ConnectionMode == ConnectionMode.Tun
                ? TunVerificationRunner.PhysicalUplinkInterfaceName()
                : null;
            _boundInterface = null;
            if (_settings.ConnectionMode == ConnectionMode.Tun &&
                _egressInterface is null)
                AddLog("no physical uplink interface found yet; " +
                       "TUN will refuse rather than loop egress");
            // Only Automatic and country pools draw on the mixed
            // list. Saved, subscription, one-config and sole
            // exact/pin pools never read it, so they must not pay
            // its parse or die on its download: a working saved
            // exit connects even when the list road is filtered.
            var poolSelection = _settings.PoolSelection;
            var listBacked = _saved.ExactPickRaw is null &&
                _saved.PinnedRaw is null &&
                (poolSelection.Length == 0 ||
                 poolSelection.Length == 2);
            if (listBacked)
            {
                AddStep("Fetching list");
                Notify(causedByUser);
                var list = await LoadListAsync(ct).ConfigureAwait(false);
                if (list is null)
                {
                    await FailLockedAsync("No list", causedByUser)
                        .ConfigureAwait(false);
                    return;
                }
                _poolLines = list;
                UpdateCountryCounts(list);
            }
            CheckLanFirewallForConnect();
            AddStep("Checking configs");
            Notify(causedByUser);
            // Generation first: batch evidence stamps it during
            // selection and the watcher verdict must match the
            // serving session it later judges.
            _sessionGeneration++;

            if (!await SelectWithEntryRotationAsync(ct).ConfigureAwait(false))
            {
                // Stale cache or seed that proved zero: recover
                // once in the connect path, download then seed,
                // and retry selection on the recovered list. The
                // refresh queued after connect never arrives when
                // nothing connects, so this is the only escape
                // from a dead list trapping every later connect.
                if (!await RecoverListAndReselectAsync(ct)
                        .ConfigureAwait(false))
                {
                    await FailLockedAsync("No answering config", causedByUser)
                        .ConfigureAwait(false);
                    return;
                }
            }
            await ApplyModeLockedAsync(_settings.ConnectionMode, ct)
                .ConfigureAwait(false);
            if (_state.State == ConnectionState.Error)
            {
                // Mode application killed the chain and already
                // tore down; Connected would be a lie.
                Notify(causedByUser);
                return;
            }
            _state.State = ConnectionState.Connected;
            Connections.BeginSession();
            Connections.StartRecorder(() => _state.SocksPort);
            ApplyTerminalEnvironmentLocked();
            _announcements.RecordSuccessfulConnection(
                _sessionGeneration);
            AddStep(_state.TunDegraded
                ? "Connected without VPN, proxy only"
                : "Connected");
            var firewallWasBlocked = _lanFirewallBlocked;
            if (await EnsureLanFirewallLockedAsync(
                    userAction: false, ct).ConfigureAwait(false) &&
                firewallWasBlocked && _settings.LanOn)
            {
                // Rule ensured under the standing helper: raise
                // the guest selection had to suppress, permit
                // first under the kill switch.
                var snapshot = ResolveGuestSnapshot();
                var permitOk = !_state.KillSwitchUp ||
                    await ReinstallKillSwitchLockedAsync(
                        ct, snapshot, snapshotExplicit: true)
                        .ConfigureAwait(false);
                if (permitOk)
                {
                    await ApplyServingInboundLockedAsync(
                        ct, snapshot, snapshotExplicit: true)
                        .ConfigureAwait(false);
                }
                else
                {
                    // Same road as the LAN toggle: a guest the
                    // kill switch will not permit does not rise
                    // behind a panel that says sharing is ready.
                    AddLog("LAN guest suppressed: kill switch " +
                           "refused the guest permit");
                    AddStep("Sharing could not start on this network");
                }
            }
            StartSessionLoop();
            Notify(causedByUser);
            // Background roads stagger behind received traffic
            // on the session token, one at a time: firing prove,
            // list refresh, announcements, geo and subscriptions
            // at once piles five downloads onto an entry that
            // has carried almost nothing yet, on the road least
            // able to carry them. Due auto-update subscriptions
            // are read when their turn comes, all of them, so a
            // toggle flipped during the stagger is honored and
            // no subscription refreshes for being selected alone.
            if (_sessionCts is not null)
                Fire(PostConnectFanOutAsync(_sessionCts.Token));
        }
        catch (OperationCanceledException)
        {
            await TeardownLockedAsync("cancelled").ConfigureAwait(false);
            _state.State = ConnectionState.Disconnected;
            Connections.EndSession();
        _state.TunDegraded = false;
            AddStep("Disconnected");
            Notify(causedByUser);
        }
        catch (Exception ex)
        {
            _log.Incident("connect", ("problem", "failed"),
                ("error", ex.GetType().Name), ("detail", ex.Message));
            AddLog($"connect failed: {ex.Message}");
            await FailLockedAsync("Connect failed", causedByUser).ConfigureAwait(false);
        }
        finally
        {
            // The ceiling bounds this connect only. Left standing
            // it leaked into watcher recovery and reselection
            // minutes later, which inherited a nearly spent
            // bound instead of their own.
            _connectCeiling = null;
            _operating = false;
            Interlocked.Exchange(ref _connectIntent, 0);
            _gate.Release();
            if (_connectCts == cts) _connectCts = null;
            _operations.Unregister(cts);
            RecheckPendingCoreDeath();
        }
    }

    // Post-connect background roads, staggered: exit proof and
    // cleanness first (small, and the proof itself is traffic),
    // then list refresh, announcements, geo data and every due
    // auto-update subscription, each one step apart and all
    // bound to the session token so disconnect stops the queue
    // where it stands instead of downloads outliving the
    // session. Subscription fetches ride the serving SOCKS
    // only, never direct: auto update has no direct road.
    private async Task PostConnectFanOutAsync(CancellationToken ct)
    {
        try
        {
            await ProveExitCountryAsync(ct).ConfigureAwait(false);
            await WaitForReceivedTrafficAsync(ct).ConfigureAwait(false);
            await Task.Delay(
                TimeSpan.FromSeconds(FanOutStepDelaySeconds), ct)
                .ConfigureAwait(false);
            // List refresh through the local SOCKS only, bounded:
            // a direct download on a filtered road was the
            // refresh that never landed.
            await RefreshListThroughSocksAsync(ct).ConfigureAwait(false);
            await Task.Delay(
                TimeSpan.FromSeconds(FanOutStepDelaySeconds), ct)
                .ConfigureAwait(false);
            await CheckAnnouncementsAsync(fetch: true, ct)
                .ConfigureAwait(false);
            await Task.Delay(
                TimeSpan.FromSeconds(FanOutStepDelaySeconds), ct)
                .ConfigureAwait(false);
            await EnsureGeoDataAsync(ct).ConfigureAwait(false);
            await RefreshDueSubscriptionsAsync(ct,
                    delayBeforeFirst: true)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            AddLog("post-connect background roads cancelled " +
                   "with the session");
        }
    }

    // Every due auto-update subscription, staggered one fetch
    // at a time in stored order, through the serving SOCKS
    // only. Recheck at each turn: a toggle flipped off or a
    // manual refresh landed during the stagger takes the
    // subscription out of the queue, and a tunnel that fell
    // ends it. A failure keeps its cache and the queue moves
    // on. One sweep at a time; the next half-hour mark is set
    // when a sweep starts, so a long queue cannot double-fire.
    private async Task RefreshDueSubscriptionsAsync(
        CancellationToken ct, bool delayBeforeFirst)
    {
        if (Interlocked.Exchange(ref _subscriptionSweepRunning, 1) == 1)
            return;
        try
        {
            _nextSubscriptionSweepUtc = DateTimeOffset.UtcNow
                .AddMinutes(SubscriptionSweepMinutes);
            var first = true;
            foreach (var id in _subscriptions.DueAutoUpdateIds())
            {
                if (delayBeforeFirst || !first)
                    await Task.Delay(
                        TimeSpan.FromSeconds(FanOutStepDelaySeconds), ct)
                        .ConfigureAwait(false);
                first = false;
                if (!_state.IsConnected) break;
                if (!_subscriptions.IsAutoUpdateDue(id)) continue;
                await RefreshSubscriptionCoreAsync(id, ct, manual: false)
                    .ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            AddLog("subscription sweep cancelled with the session");
        }
        finally
        {
            Interlocked.Exchange(ref _subscriptionSweepRunning, 0);
        }
    }

    // Received-traffic proof before the heavy background roads:
    // poll the session counters the traffic sampler fills, up
    // to a bound. No received bytes inside the bound still
    // proceeds after the stagger: the watcher owns judging a
    // silent road, the fan-out only refuses to be first load.
    private async Task WaitForReceivedTrafficAsync(
        CancellationToken ct)
    {
        for (var waited = 0; waited < 20; waited++)
        {
            if (_state.SessionDownBytes > 0) return;
            await Task.Delay(TimeSpan.FromSeconds(1), ct)
                .ConfigureAwait(false);
        }
        AddLog("no received traffic yet; background roads " +
               "proceed staggered anyway");
    }

    private async Task FailLockedAsync(string step, bool causedByUser)
    {
        await TeardownLockedAsync("connect-failed").ConfigureAwait(false);
        _state.State = ConnectionState.Error;
        AddStep(step);
        Notify(causedByUser);
    }

    private void PickLiveSocksPort()
    {
        var wanted = _settings.SocksPort;
        if (PortFree(wanted)) { _state.SocksPort = wanted; return; }
        _state.SocksPort = CheckedFirstSelection.PickLoopbackPort();
        AddStep("Local port was busy, using another");
        AddLog($"socks port {wanted} busy, live port {_state.SocksPort}");
    }

    private static bool PortFree(int port)
    {
        try
        {
            var listener = new TcpListener(IPAddress.Any, port);
            listener.Start();
            listener.Stop();
            return true;
        }
        catch (SocketException) { return false; }
    }

    private async Task<IReadOnlyList<string>?> LoadListAsync(CancellationToken ct)
    {
        var result = await ListRoad.LoadAsync(ct).ConfigureAwait(false);
        AddLog($"list source={result.Source} lines={result.Lines.Count} {result.Detail}");
        _listSource = result.Source;
        // Refresh is queued, not fired: it runs after connect,
        // through the local SOCKS (RefreshListThroughSocksAsync).
        _pendingListRefresh = result.RefreshInBackground;
        return result.Source == ListSource.None ? null : result.Lines;
    }

    private async Task<string?> DownloadListAsync(
        CancellationToken ct, int? socksPort = null,
        int? timeoutMs = null)
    {
        // Through the chain the road is slower but it exists;
        // bounded at 60 seconds either way, size cap below. The
        // recovery road names a shorter bound per leg so one
        // incident never holds the connect hostage twice.
        var timeout = timeoutMs
            ?? (socksPort is not null
                ? 60_000
                : File.Exists(SeedFile)
                    ? ListSeed.FetchTimeoutWithSeedMs
                    : ListSeed.FetchTimeoutWithoutSeedMs);
        // PinnedFetcher: direct road resolves once, screens every
        // answer and dials only the screened addresses, so a
        // rebinding name cannot land the fetch on the LAN; the
        // SOCKS road resolves at the exit by design. Timeout
        // throws OperationCanceledException, the ListBootstrap
        // timeout-versus-cancel distinction preserved.
        var result = await PinnedFetcher.FetchAsync(ListUrl,
            new PinnedFetchOptions
            {
                Timeout = TimeSpan.FromMilliseconds(timeout),
                MaxBodyBytes = EngineConstants.ListSizeCapBytes,
                UserAgent = "WayOut-Windows",
                SocksPort = socksPort,
            }, ct).ConfigureAwait(false);
        return result?.BodyText;
    }

    // Background list refresh after connect, through the local
    // SOCKS only, one bounded attempt per connect. A failed or
    // rejected download leaves the cache untouched (ListBootstrap
    // floor and cap decide); disconnect cancels it via the
    // session token.
    private async Task RefreshListThroughSocksAsync(CancellationToken ct)
    {
        if (!_pendingListRefresh) return;
        _pendingListRefresh = false;
        var generation = _sessionGeneration;
        try
        {
            var socksPort = _state.SocksPort;
            var refreshed = await ListRoad.RefreshCacheLinesAsync(
                ct, token => DownloadListAsync(token, socksPort))
                .ConfigureAwait(false);
            AddLog(refreshed is not null
                ? "list refreshed through the tunnel"
                : "list refresh through the tunnel did not land; cache kept");
            if (refreshed is not null && _state.IsConnected &&
                generation == _sessionGeneration)
            {
                // Adopt the refreshed lines as the standing list
                // now: the next pool build keys on their exact
                // content, so the stale pool can never serve
                // after a refresh, and counts come from the lines
                // in hand, not a disk re-read. Serving and spares
                // stand untouched; nothing re-probes beside live
                // traffic, the parse waits for the next switch.
                _poolLines = refreshed;
                UpdateCountryCounts(refreshed);
                Notify(causedByUser: true);
            }
        }
        catch (OperationCanceledException)
        {
            AddLog("list refresh cancelled with the session");
        }
        catch (Exception ex)
        {
            _log.Incident("list", ("problem", "socks-refresh-failed"),
                ("error", ex.GetType().Name));
            AddLog($"list refresh failed: {ex.Message}");
        }
    }

    // One stale-list recovery per connect, then one reselection
    // on the recovered list. Eligibility is the Core verdict:
    // stale cache or seed, a real round tested and proved zero,
    // no sole pick, not already recovered, and a pool that
    // actually draws on the mixed list (Saved and subscription
    // pools never recover a list they do not use). The latch is
    // set before the attempt starts, so a failed download and an
    // unusable seed cannot loop the connect. The download tries
    // the entry road first when a chain is standing, the Android
    // list-through-entry road, then direct; both bounded.
    private async Task<bool> RecoverListAndReselectAsync(
        CancellationToken ct)
    {
        var pool = _settings.PoolSelection;
        var listBacked = pool.Length == 0 || pool.Length == 2;
        var solePick = _saved.ExactPickRaw is not null
            || _saved.PinnedRaw is not null;
        var zeroProved = _selectionTested > 0 && _selectionProved == 0;
        var source = _listSource switch
        {
            ListSource.FreshCache => ListSeed.Source.FreshCache,
            ListSource.StaleCache => ListSeed.Source.StaleCache,
            ListSource.Download => ListSeed.Source.Downloaded,
            ListSource.Seed => ListSeed.Source.Seed,
            _ => ListSeed.Source.None,
        };
        if (!listBacked
            || ListSeed.StaleCacheRecovery(
                source, zeroProved, solePick, _listRecovered)
                != ListSeed.StaleRecovery.DownloadThenSeed)
        {
            return false;
        }
        _listRecovered = true;
        AddStep("List proved nothing, fetching a fresh list");
        Notify(causedByUser: true);
        var recovered = await ListRoad.RecoverAsync(
            _listSource, zeroProved, solePick,
            alreadyRecovered: false, ct,
            download: async token =>
            {
                if (_supervisor.State == ChainState.Running)
                {
                    var throughEntry = await DownloadListAsync(
                        token, EngineConstants.AetherListenPort,
                        ListSeed.FetchTimeoutWithSeedMs)
                        .ConfigureAwait(false);
                    if (throughEntry is not null) return throughEntry;
                }
                return await DownloadListAsync(token)
                    .ConfigureAwait(false);
            }).ConfigureAwait(false);
        if (recovered is null)
        {
            AddLog("list recovery found no new list; keeping the old one");
            return false;
        }
        _listSource = recovered.Source;
        _pendingListRefresh = recovered.RefreshInBackground;
        _poolLines = recovered.Lines;
        _selectionTested = 0;
        _selectionProved = 0;
        UpdateCountryCounts(recovered.Lines);
        AddLog($"list recovered source={recovered.Source} " +
               $"lines={recovered.Lines.Count}; selecting again");
        AddStep("Checking configs");
        Notify(causedByUser: true);
        return await SelectWithEntryRotationAsync(ct)
            .ConfigureAwait(false);
    }

    // Network identity for learned entry memory, read before
    // selection so the plan, the spawn and the winner save all
    // name the same road. The key is a hash of the physical
    // uplink interface and its gateway, equality without the
    // name, the Android hashedNetworkName shape. Known MCI is
    // detected on a mobile-broadband uplink whose adapter names
    // the operator, the Android operator-name fallback, and is
    // sticky per network key once detected. Wi-Fi and Ethernet
    // behind an unnamed firewall read not-MCI: the rotation
    // keeps grok.com second rather than guessing.
    private void NoteNetworkIdentity()
    {
        _networkKey = "other";
        _knownMci = false;
        _learned = null;
        try
        {
            // One adapter enumeration for uplink, identity and
            // key material together; the three separate reads
            // enumerated every adapter up to six times and
            // could name three different moments as one road.
            var identity =
                TunVerificationRunner.NetworkIdentityNow();
            if (identity is not null)
            {
                _networkKey = identity.Kind + ":" +
                    LearnedMemoryStore.HashNetworkName(
                        identity.Material);
                if (identity.Kind == "cell"
                    && (EntryRotation.IsMciOperator(
                            null, identity.AdapterName)
                        || EntryRotation.IsMciOperator(
                            null, identity.AdapterDescription)))
                {
                    _knownMci = true;
                }
            }
        }
        catch (Exception ex) when (ex is NetworkInformationException
            or SocketException)
        {
            _networkKey = "other";
        }
        if (_knownMci
            && !_settings.KnownMciNetworks.Contains(_networkKey))
        {
            _settings.KnownMciNetworks.Add(_networkKey);
            SaveSettings();
        }
        _knownMci = _knownMci
            || _settings.KnownMciNetworks.Contains(_networkKey);
        _learned = _learnedStore.Load(_networkKey);
        AddLog($"entry network key={_networkKey} knownMci={_knownMci} " +
               $"learned={_learned is not null}");
    }

    // Candidates for the selected pool. Parsed once per pool
    // identity and exact line content (PoolContentKey), then
    // shuffled copies serve connect, Next exit and country
    // switches without reparsing fourteen thousand lines beside
    // live traffic. Counts and tick sums never key the cache: a
    // same-count edit is a different pool and parses fresh, and
    // identical content after a refresh or reconnect never
    // re-parses. Exact pick and pin are sole checked candidates:
    // dead fails honest, never silent fallback.
    private List<ParsedCandidate> BuildPool()
    {
        var exact = _saved.ExactPickRaw;
        var pinned = _saved.PinnedRaw;
        var soleRaw = exact ?? pinned;
        if (soleRaw is not null)
        {
            var sole = ConfigLinkParser.TryParse(
                soleRaw, requireCountryProof: false);
            if (sole is null)
            {
                AddStep(exact is not null
                    ? "Saved exit unreadable" : "Pinned exit unreadable");
                return new List<ParsedCandidate>();
            }
            if (exact is null)
                AddStep("Pinned exit outside pool, using it");
            return new List<ParsedCandidate> { sole };
        }
        var pool = _settings.PoolSelection;
        var lines = PoolLines(pool);
        var key = ReferenceEquals(lines, _poolCacheLines) &&
                pool == _poolCachePool
            ? _poolCacheKey
            : PoolContentKey.Compute(pool, lines);
        _poolCacheLines = lines;
        _poolCachePool = pool;
        _poolCacheKey = key;
        if (!_poolCache.TryGetValue(key, out var cached))
        {
            cached = new List<ParsedCandidate>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var line in lines)
            {
                var dedupeKey = line.Length > 0 &&
                        (char.IsWhiteSpace(line[0]) ||
                         char.IsWhiteSpace(line[^1]))
                    ? line.Trim() : line;
                if (!seen.Add(dedupeKey)) continue;
                var parsed = ConfigLinkParser.TryParse(
                    line, requireCountryProof: pool.Length == 2);
                if (parsed is null) continue;
                if (pool.Length == 2 && parsed.CountryCode != pool)
                    continue;
                cached.Add(parsed);
            }
            _poolCache[key] = cached;
            _poolCacheOrder.Enqueue(key);
            while (_poolCache.Count > 4 &&
                   _poolCacheOrder.TryDequeue(out var evicted))
                _poolCache.Remove(evicted);
        }
        var shuffled = cached.ToList();
        // Candidate order is not a secret. Android shuffles with
        // ThreadLocalRandom; Random.Shared is the same road and
        // avoids a crypto call per swap on a five-figure pool.
        for (var i = shuffled.Count - 1; i > 0; i--)
        {
            var j = Random.Shared.Next(i + 1);
            (shuffled[i], shuffled[j]) = (shuffled[j], shuffled[i]);
        }
        // Dead-candidate memory deprioritizes, never excludes:
        // remembered failures go last, sole exact or pin above
        // never reaches here, and a pool of only remembered
        // candidates still tests them. One pass, one clock read,
        // same order as the two-filter shape it replaces.
        var now = NowMs();
        var ordered = new List<ParsedCandidate>(shuffled.Count);
        var remembered = new List<ParsedCandidate>();
        foreach (var candidate in shuffled)
        {
            if (_deadMemory.IsRemembered(candidate.Raw, now))
            {
                remembered.Add(candidate);
            }
            else
            {
                ordered.Add(candidate);
            }
        }
        ordered.AddRange(remembered);
        return ordered;
    }

    private IReadOnlyList<string> PoolLines(string pool)
    {
        if (pool == "SAVED")
            return _saved.Entries.Select(entry => entry.Raw).ToList();
        if (pool.StartsWith("SUB:", StringComparison.Ordinal) ||
            pool.StartsWith("ONE:", StringComparison.Ordinal))
        {
            var id = pool[4..];
            return _subscriptions.Entries
                .FirstOrDefault(entry => entry.Id == id)?.Configs
                ?? Array.Empty<string>();
        }
        // Automatic and country pools carry the Collector list plus
        // the user's manual configs, Android manualCandidates road.
        // No manual configs is the common shape: the standing
        // lines serve as they are, no fourteen-thousand-reference
        // copy per pool build.
        List<string>? manual = null;
        foreach (var entry in _subscriptions.Entries)
        {
            if (!entry.IsManual || entry.Configs.Count == 0) continue;
            manual ??= new List<string>();
            manual.AddRange(entry.Configs);
        }
        if (manual is null) return _poolLines;
        var combined = new List<string>(_poolLines.Count + manual.Count);
        combined.AddRange(_poolLines);
        combined.AddRange(manual);
        return combined;
    }

    private bool ServingInPool(string pool)
    {
        if (_serving is null) return false;
        if (pool.Length == 0) return true;
        if (pool.Length == 2) return _serving.CountryCode == pool;
        return PoolLines(pool).Contains(_serving.Raw);
    }

    private SelectionOptions Options(
        TimeSpan? probeTimeout = null,
        DateTimeOffset? batchDeadline = null,
        Func<ExitCandidate, SecondaryCredentials, string>? servingBuilder = null,
        bool nextPress = false,
        IReadOnlyDictionary<string, ParsedCandidate>? byId = null) => new(
        probeTimeout ?? ProbeTimeout,
        CountryProof: _settings.PoolSelection.Length == 2
            ? (candidate, port, token) => ProveCountryAsync(
                port, candidate.ExpectedCountry!, token)
            : null,
        EgressInterface: _egressInterface,
        BatchDeadline: batchDeadline,
        ServingConfigBuilder: servingBuilder,
        ExcludedPorts: [_apiPort, _tunLocalPort, _tunApiPort,
            _state.SocksPort],
        // Next press only: every other road passes none of
        // these and keeps completion order, star, pin and
        // exact picks included. No per-candidate data center
        // source stands in the app, so DataCenterOf reads
        // unknown and DifferentDataCenter stays off rather
        // than inventing a mapping.
        RecentExits: nextPress ? _recentExits : null,
        RawOf: nextPress && byId is not null
            ? candidate => byId.TryGetValue(candidate.Id,
                out var parsed) ? parsed.Raw : ""
            : null,
        DataCenterOf: nextPress ? _ => "" : null,
        CurrentRaw: nextPress ? _serving?.Raw : null,
        CurrentDataCenter: nextPress ? "" : null,
        DifferentDataCenter: false,
        NextExitRandom: null);

    // Batch verdicts, classified by layer. PoisonIsolated: selection
    // already isolated the poison candidate; retry the same entry
    // with the remaining candidates. CoreDied: a core died
    // mid-probe or at start; the candidates proved nothing and
    // stay reusable on a restarted pair. ChainFailed: entry or
    // systemic failure; bounded consecutive failures stop the
    // connect instead of burning the plan.
    private enum BatchOutcome
    {
        Served,
        NoAnswer,
        PoisonIsolated,
        CoreDied,
        ChainFailed,
        // Builder or core config-shape fault every candidate
        // shares: stop selection whole, never rotate entries
        // or batches against a verdict no candidate can change.
        SystemicConfig,
    }

    // Entry rotation over the learned plan: each carrier's winner
    // leads that carrier, known MCI fronts the prescribed names
    // with the learned name second and never runs chrome, ghost
    // demotion and incident avoidance keep condemned names out,
    // carriers alternate with no priority. Candidates ride a
    // wrapping cursor, reusable across entry attempts: a small
    // pool, a sole pick above all, gets every attempt, not only
    // the first, and a large pool walks forward before wrapping.
    // Quick attempts earn the silent-scan budget, deep retests the
    // no-evidence budget, and positive evidence (traffic proved,
    // country rejected) earns the lead cap. The same batch is
    // retested while the entry matures inside its budget instead
    // of consuming fresh candidates. The whole start is capped at
    // the BrainConstants ceiling, and every batch deadline is
    // capped by both the attempt and the ceiling.
    private async Task<bool> SelectWithEntryRotationAsync(
        CancellationToken ct,
        IReadOnlyList<ParsedCandidate>? preferred = null)
    {
        var pool = BuildPool()
            .Where(candidate => !_poisonIds.Contains(candidate.Candidate.Id))
            .ToList();
        if (preferred is { Count: > 0 })
        {
            // Entry recovery re-proves the standing exit and spares
            // first: they were alive, only the entry died.
            var preferredIds = preferred
                .Select(candidate => candidate.Candidate.Id)
                .ToHashSet(StringComparer.Ordinal);
            pool = preferred
                .Where(candidate => !_poisonIds.Contains(
                    candidate.Candidate.Id))
                .Concat(pool.Where(candidate =>
                    !preferredIds.Contains(candidate.Candidate.Id)))
                .ToList();
        }
        if (pool.Count == 0)
        {
            AddStep(_settings.PoolSelection == "SAVED"
                ? "No saved exits"
                : _settings.PoolSelection.StartsWith(
                      "SUB:", StringComparison.Ordinal)
                    ? "Subscription has no configs"
                    : _settings.PoolSelection.Length == 2
                        ? "No configs for chosen country"
                        : "No supported config found");
            return false;
        }
        var cursor = new CandidateCursor<ParsedCandidate>(
            pool, EngineConstants.BatchWidth);
        // First carrier from evidence only, Android order:
        // this network's learned last RX-proven carrier leads;
        // with no evidence the first slot goes by network-key
        // parity, stable per network, no systematic h2 bias
        // and no global last-carrier leaking across networks.
        var firstCarrier = _ghostLeadCarrier is { } ghostLead &&
                !_ghostIncident.Avoidance.IsEmpty
            ? ghostLead
            : _learned?.LastCarrier switch
            {
                "h3-stun" => Carrier.H3Stun,
                "h2" => Carrier.H2,
                _ => NetworkKeyParityCarrier(_networkKey),
            };
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        EntryRotation.LearnedCarrier? LearnedFor(Carrier carrier)
        {
            var winner = _learned?.WinnerFor(carrier.Type());
            if (winner is null) return null;
            var ghosts = _learned!.GhostsFor(carrier.Type());
            return new EntryRotation.LearnedCarrier(
                winner.Sni,
                winner.Fingerprint,
                WinnerDemoted: winner.Sni is not null
                    && GhostEntryGuard.NameDemoted(
                        ghosts, winner.Sni, winner.Fingerprint, nowMs),
                PrescribedDemoted: GhostEntryGuard.SniDemoted(
                    ghosts,
                    carrier == Carrier.H2
                        ? BrainConstants.KnownMciH2LeadSni
                        : BrainConstants.KnownMciH3LeadSni,
                    nowMs));
        }
        // Incident ghost avoidance stands across connect, watcher
        // recovery and handover until bulk RX clears it: a
        // combination condemned on the three-leg verdict never
        // re-enters this plan, deep pass included, and avoidance
        // never deletes learned memory.
        var avoidance = _ghostIncident.Avoidance;
        // One ceiling per connect: list recovery's second
        // selection and ghost witnesses inherit it instead of
        // minting a fresh ten minutes each. A selection outside
        // connect (watcher recovery) mints its own, publishes it
        // for its ghost witnesses, and clears it on the way out
        // so it never leaks into the next road.
        var mintedCeiling = _connectCeiling is null
            || _connectCeiling <= DateTimeOffset.UtcNow;
        var ceiling = mintedCeiling
            ? DateTimeOffset.UtcNow + WholeStartCeiling
            : _connectCeiling!.Value;
        if (mintedCeiling) _connectCeiling = ceiling;
        var plan = EntryRotation.Plan(
            firstCarrier, LearnedFor, _knownMci, avoidance);
        if (plan.Count == 0) return false;
        // Android has no persisted plan offset: every start
        // leads with evidence (proven peers, learned winner,
        // prescribed MCI names). An offset resumed mid-plan
        // after a ceiling failure or network change and could
        // skip the lead entirely. The settings field stays for
        // file compatibility and is reset, never read.
        _settings.EntryPlanOffset = 0;
        // Proven peers pin first; the scan plan follows. The
        // peer phase is one shared 20 second deadline per
        // carrier, Android PINNED_BUDGET_MS whole-phase shape,
        // never 20 seconds per peer.
        var entries = LearnedPeerAttempts(firstCarrier)
            .Concat(plan.Select(planned =>
                (Planned: planned, Peer: (string?)null)))
            .ToList();
        // Proven-peer budget accumulates per carrier: carriers
        // alternate attempt by attempt, so a wall-clock phase
        // deadline would spend one carrier's budget while the
        // other carrier runs. Android peers run consecutively
        // inside one 20 second phase; the accumulated shape is
        // the same bound under alternation.
        var peerBudgetLeft = new Dictionary<Carrier, TimeSpan>();
        try
        {
        for (var planIndex = 0; planIndex < entries.Count; planIndex++)
        {
            var (planned, peer) = entries[planIndex];
            ct.ThrowIfCancellationRequested();
            if (cursor.Count == 0)
            {
                AddLog("every candidate proved poison; selection stops");
                break;
            }
            if (DateTimeOffset.UtcNow >= ceiling)
            {
                AddLog("entry rotation stopped at the whole-start ceiling");
                break;
            }
            if (!EntryRotation.AttemptAllowed(
                    avoidance, planned.Carrier, planned.Sni,
                    planned.Fingerprint, _knownMci)
                || GhostEntryGuard.PeerCondemned(
                    avoidance, planned.Carrier.Type(), peer))
            {
                continue;
            }
            AddStep("Connecting entry");
            AddLog($"entry carrier={planned.Carrier.Type()} " +
                   $"sni={planned.Sni} fingerprint={planned.Fingerprint} " +
                   $"pass={planned.Pass} budget={planned.BudgetSeconds}s " +
                   $"peer={(peer is null ? "scan" : "remembered")} " +
                   $"knownMci={_knownMci}");
            Notify(causedByUser: true);
            // Ghost escape scan road, Android parity: an
            // incident avoidance standing means this spawn
            // looks afresh, no remembered ring, verified
            // scan on lead pass only. Normal connect and
            // plain recovery keep balanced quick-reconnect.
            var escapeScan = !avoidance.IsEmpty;
            _entryAttempt = new EntryAttempt(
                planned.Carrier == Carrier.H2
                    ? AetherCarrier.H2 : AetherCarrier.H3,
                planned.Sni, planned.Fingerprint,
                Peer: peer,
                KnownIrMci: _knownMci,
                ScanRoad: escapeScan,
                VerifiedScan: escapeScan && planned.Pass == 0);
            _aetherArguments = AetherArguments.Build(_entryAttempt);
            var attemptStarted = DateTimeOffset.UtcNow;
            var attemptDeadline = attemptStarted
                + TimeSpan.FromSeconds(planned.BudgetSeconds);
            DateTimeOffset? peerDeadline = null;
            if (peer is not null)
            {
                if (!peerBudgetLeft.TryGetValue(
                        planned.Carrier, out var budgetLeft))
                {
                    budgetLeft = TimeSpan.FromSeconds(
                        BrainConstants.ProvenPeerPerCarrierSeconds);
                    peerBudgetLeft[planned.Carrier] = budgetLeft;
                }
                peerDeadline = attemptStarted + budgetLeft;
                if (attemptDeadline > peerDeadline.Value)
                    attemptDeadline = peerDeadline.Value;
                if (attemptDeadline - attemptStarted
                    < TimeSpan.FromSeconds(3))
                {
                    AddLog("proven peer phase spent for " +
                           planned.Carrier.Type() +
                           "; moving to scan");
                    continue;
                }
            }
            if (attemptDeadline > ceiling) attemptDeadline = ceiling;
            var peerAttemptStarted = attemptStarted;
            var candidates = cursor.NextBatch();
            var testedThisAttempt = new HashSet<string>(StringComparer.Ordinal);
            var provedThisAttempt = 0;
            var chainRetries = 0;
            var positiveEvidence = false;
            while (true)
            {
                var remaining = attemptDeadline - DateTimeOffset.UtcNow;
                var probeTimeout = remaining < ProbeTimeout
                    ? remaining : ProbeTimeout;
                if (probeTimeout < TimeSpan.FromSeconds(3)) break;
                var (outcome, testedIds, proved) =
                    await RunSelectionBatchAsync(
                        candidates, probeTimeout, attemptDeadline, ct,
                        pool.Count)
                        .ConfigureAwait(false);
                foreach (var id in testedIds) testedThisAttempt.Add(id);
                provedThisAttempt += proved;
                if (outcome == BatchOutcome.Served)
                {
                    // A proved candidate is small data, not bulk
                    // proof: the winner waits as pending and commits
                    // to learned memory only after 4096 received
                    // bytes cross this spawn (NoteRxProof). Last
                    // carrier moves with that commit, never here.
                    NotePendingWinner();
                    return true;
                }
                // Scan gateway landed on a peer this incident
                // condemned, before any proof: reject this
                // attempt at once instead of burning its budget
                // on the ghost, bounded per incident. A proved
                // batch above already served and never reaches
                // here; data crossing is proof, not a greeting.
                if (peer is null && provedThisAttempt == 0 &&
                    GhostEntryGuard.GreetingPeerVerdictFor(
                        avoidance, planned.Carrier.Type(),
                        _supervisor.CurrentGatewayEndpoint) ==
                    GhostEntryGuard.GreetingPeerVerdict
                        .RejectCondemnedPeer)
                {
                    if (_condemnedPeerRejections <
                        GhostEntryGuard
                            .MaxCondemnedPeerRejectionsPerStart)
                    {
                        _condemnedPeerRejections++;
                        AddLog("scan gateway on condemned peer, " +
                               "rejecting this entry attempt");
                        _log.Incident("entry",
                            ("problem", "condemned-peer-scan"),
                            ("rejections",
                             _condemnedPeerRejections.ToString()));
                    }
                    else
                    {
                        AddLog("condemned peer scan, rejection " +
                               "budget spent; rotating anyway");
                    }
                    break;
                }
                if (outcome is BatchOutcome.PoisonIsolated
                    or BatchOutcome.CoreDied)
                {
                    // Poison already isolated inside selection, or
                    // a core died under the probes: the remaining
                    // candidates proved nothing and retry on the
                    // same entry, bounded, maturation restarted
                    // with the pair and still under the ceiling.
                    cursor.Remove(candidate =>
                        _poisonIds.Contains(candidate.Candidate.Id));
                    if (chainRetries >= 2 || cursor.Count == 0) break;
                    chainRetries++;
                    attemptStarted = DateTimeOffset.UtcNow;
                    attemptDeadline = attemptStarted
                        + TimeSpan.FromSeconds(planned.BudgetSeconds);
                    // A poison or core-death retry restarts
                    // maturation, never the proven-peer phase:
                    // the peer deadline stands across retries.
                    if (peerDeadline is { } peerCap &&
                        attemptDeadline > peerCap)
                        attemptDeadline = peerCap;
                    if (attemptDeadline > ceiling) attemptDeadline = ceiling;
                    candidates = cursor.NextBatch();
                    AddLog(outcome == BatchOutcome.PoisonIsolated
                        ? "poison candidate isolated; retrying the rest"
                        : "core died mid-probe; retrying the same candidates");
                    continue;
                }
                if (outcome == BatchOutcome.SystemicConfig)
                {
                    AddLog("systemic config fault; selection stops, " +
                           "candidates are not poison");
                    return false;
                }
                if (outcome == BatchOutcome.ChainFailed)
                {
                    if (_consecutiveChainFailures
                        >= MaxConsecutiveChainFailures)
                    {
                        AddLog("chain start keeps failing; stopping " +
                               "selection instead of burning the plan");
                        return false;
                    }
                    break;
                }
                // No answer yet. Positive evidence earns the lead
                // cap once: traffic proved through this entry, so
                // it is not rotated away on the silent window.
                if ((provedThisAttempt > 0
                        || _supervisor.Evidence.Positive)
                    && !positiveEvidence)
                {
                    positiveEvidence = true;
                    var earned = attemptStarted + TimeSpan.FromSeconds(
                        EntryRotation.AttemptBudgetSeconds(
                            planned, positiveEvidence: true));
                    if (peerDeadline is { } earnedPeerCap &&
                        earned > earnedPeerCap)
                        earned = earnedPeerCap;
                    if (earned > attemptDeadline)
                    {
                        attemptDeadline = earned > ceiling ? ceiling : earned;
                        AddLog("entry proved traffic; budget earned " +
                               "the lead cap");
                    }
                }
                // Evidence verdicts end a refused hello now,
                // Android awaitGreeting road: no usable gateway,
                // tunnel ended before validation twice, data-plane
                // drops at threshold, connect-ip 400 at the core's
                // own retry count. Silence ends on its windows:
                // 12s no candidate quick, 45s deep or no evidence.
                var entryEvidence = _supervisor.Evidence;
                var dropThreshold = planned.Pass == 0 ? 1 : 2;
                if (entryEvidence.SelectedDialExpired(planned.Pass))
                {
                    AddLog("selected gateway dial silent past " +
                           "10s without TLS; rotating");
                    break;
                }
                if (entryEvidence.NoGatewayVerdict
                    || entryEvidence.TunnelEndedBeforeValidation >= 2
                    || entryEvidence.DataPlaneDrops >= dropThreshold
                    || entryEvidence.ConnectIp400Count >= 4
                    || entryEvidence.BindFailed)
                {
                    AddLog("entry evidence verdict; rotating " +
                           $"noGateway={entryEvidence.NoGatewayVerdict} " +
                           $"drops={entryEvidence.DataPlaneDrops} " +
                           $"tunnelEnded={entryEvidence.TunnelEndedBeforeValidation} " +
                           $"connectIp400={entryEvidence.ConnectIp400Count}");
                    break;
                }
                if (!entryEvidence.Positive)
                {
                    var silentFor = entryEvidence.ScanStartedAt is { } scanAt
                        ? DateTimeOffset.UtcNow - scanAt
                        : DateTimeOffset.UtcNow - attemptStarted;
                    var silentCap = entryEvidence.ScanStartedAt is not null
                        && planned.Pass == 0
                        ? BrainConstants.SilentScanCutSeconds
                        : BrainConstants.NoEvidenceSeconds;
                    if (silentFor.TotalSeconds >= silentCap)
                    {
                        AddLog("entry silent past its evidence " +
                               $"window {silentCap}s; rotating");
                        break;
                    }
                }
                // Selection scan budget, Android act shape: 48
                // tested or 36s of selection per entry attempt,
                // then the rotation judges. Fresh batches walk
                // the pool; a small pool wraps through the cursor.
                if (testedThisAttempt.Count >= 48
                    || DateTimeOffset.UtcNow - attemptStarted
                        >= TimeSpan.FromSeconds(36)
                        && provedThisAttempt == 0
                        && entryEvidence.Positive)
                {
                    AddLog("selection scan budget spent on this " +
                           "entry; rotating");
                    break;
                }
                if (DateTimeOffset.UtcNow + TimeSpan.FromSeconds(5)
                    >= attemptDeadline)
                {
                    break;
                }
                AddLog("no answering config yet; entry still " +
                       "maturing, testing the next batch");
                candidates = cursor.NextBatch();
                await Task.Delay(TimeSpan.FromSeconds(2), ct)
                    .ConfigureAwait(false);
            }
            ct.ThrowIfCancellationRequested();
            if (peer is not null &&
                peerBudgetLeft.TryGetValue(planned.Carrier, out var left))
            {
                var spent = DateTimeOffset.UtcNow - peerAttemptStarted;
                peerBudgetLeft[planned.Carrier] =
                    left > spent ? left - spent : TimeSpan.Zero;
            }
            // Strong zero shape over the full budget earns the
            // three-leg ghost classification before the next
            // attempt: entry witness failing every host, then the
            // sequential outside witness answering. Condemnation
            // only on all three legs; outside dead waits, unknown
            // defers, and neither deletes learned memory.
            if (GhostEntryGuard.StrongZeroShape(
                    testedThisAttempt.Count, provedThisAttempt,
                    pool.Count)
                && _lastBatchEvidence is { } evidence
                && evidence.Combination is not null)
            {
                var bound = evidence with
                {
                    Tested = testedThisAttempt.Count,
                    Proved = provedThisAttempt,
                    StrongZeroShape = true,
                };
                var outcome = await ClassifyGhostAsync(
                    bound, "selection strong zero shape", ct)
                    .ConfigureAwait(false);
                avoidance = _ghostIncident.Avoidance;
                if (outcome.LeadCarrier is { } lead)
                {
                    // Remaining attempts re-lead with the ghost
                    // verdict carrier, stable inside each carrier:
                    // same carrier after a first pinned peer, the
                    // other carrier after a condemned name.
                    var rest = entries.Skip(planIndex + 1)
                        .OrderBy(entry => entry.Planned.Carrier == lead
                            ? 0 : 1)
                        .ToList();
                    entries.RemoveRange(planIndex + 1,
                        entries.Count - planIndex - 1);
                    entries.AddRange(rest);
                }
                if (outcome.Verdict ==
                    GhostEntryGuard.Verdict.WaitOutside)
                {
                    var wait = await WitnessAndWaitAsync(
                        "selection ghost check, outside dead",
                        outcome.Outside, ct, ceiling,
                        gateHeld: true)
                        .ConfigureAwait(false);
                    if (wait == OutsideWait.SessionEnded)
                        return false;
                }
            }
            AddStep("No answering config");
            Notify(causedByUser: true);
            // Next entry road needs a fresh Aether: stop the pair so
            // selection starts it with the new arguments.
            await _supervisor.StopAsync("entry-rotation").ConfigureAwait(false);
            _boundInterface = null;
        }
        return false;
        }
        finally
        {
            if (mintedCeiling && _connectCeiling == ceiling)
                _connectCeiling = null;
        }
    }

    private async Task<(BatchOutcome Outcome,
        IReadOnlyList<string> TestedIds, int Proved)>
        RunSelectionBatchAsync(
            List<ParsedCandidate> candidates, TimeSpan probeTimeout,
            DateTimeOffset batchDeadline, CancellationToken ct,
            int poolSize = 0, bool nextPress = false)
    {
        var byId = candidates.ToDictionary(c => c.Candidate.Id);
        SelectionResult result;
        try
        {
            // The serving builder installs the final LAN, stats
            // and routing config in selection's one swap, so
            // Xray never swaps twice for one selection.
            result = await _selection.SelectAndServeAsync(
                candidates.Select(c => c.Candidate).ToList(),
                _state.SocksPort,
                _entryAttempt ?? throw new InvalidOperationException(
                    "selection without an entry attempt"),
                Options(probeTimeout, batchDeadline,
                    servingBuilder: (serving, credentials) =>
                        ServingJsonFor(byId[serving.Id], credentials),
                    nextPress: nextPress, byId: byId),
                ct).ConfigureAwait(false);
            // The serving config selection installed carries the
            // egress bind the options named.
            _boundInterface = _egressInterface;
        }
        catch (ChainStartException ex)
        {
            _boundInterface = null;
            var failureClass =
                CheckedFirstSelection.ClassifyChainFailure(
                    ex.Layer, ex.Message);
            _log.Incident("selection", ("problem", "chain-start-failed"),
                ("layer", ex.Layer), ("class", failureClass.ToString()),
                ("detail", ex.Message));
            if (failureClass == ChainFailureClass.CandidatePoison
                && candidates.Count == 1)
            {
                // One candidate, Xray refused its config: poison
                // on its own proof. The batch around it was
                // already bisected inside selection; here the
                // candidate itself is isolated and the rest of
                // the pool retries on the same entry.
                _poisonIds.Add(candidates[0].Candidate.Id);
                AddLog("poison candidate isolated; retrying the rest");
                return (BatchOutcome.PoisonIsolated,
                    Array.Empty<string>(), 0);
            }
            _consecutiveChainFailures++;
            AddStep("Core failed");
            AddLog($"chain start failed layer={ex.Layer} " +
                   $"class={failureClass}: {ex.Message}");
            return (ex.Layer == "systemic-config" ||
                    ex.Message.Contains(
                        "has been removed and migrated to flat",
                        StringComparison.Ordinal)
                    ? BatchOutcome.SystemicConfig
                    : failureClass == ChainFailureClass.EntryOrCore
                    ? BatchOutcome.CoreDied
                    : BatchOutcome.ChainFailed,
                Array.Empty<string>(), 0);
        }
        _consecutiveChainFailures = 0;
        // Batch evidence and dead-candidate branding, cluster guard
        // inside: entry proven by a proved candidate or the entry
        // witness, never a whole failing cluster branded.
        await NoteBatchResultAsync(result, byId, poolSize, ct)
            .ConfigureAwait(false);
        // The credentials selection ran with are the only ones
        // Aether proves upstream; every later serving or TUN
        // config in this chain start must carry exactly these,
        // even on a failed batch whose test config still runs.
        if (result.Credentials is not null)
            _credentials = result.Credentials;
        foreach (var poisonId in result.Poison) _poisonIds.Add(poisonId);
        var proved = result.AnsweredIds.Count
            + result.CountryRejectedIds.Count;
        _selectionTested += result.Tested;
        _selectionProved += proved;
        AddLog($"selection tested={result.Tested} " +
               $"answered={result.AnsweredIds.Count} " +
               $"failed={result.FailedIds.Count} " +
               $"countryRejected={result.CountryRejectedIds.Count} " +
               $"poison={result.Poison.Count} " +
               $"coreDied={result.CoreDiedLayer ?? "none"}");
        var testedIds = result.AnsweredIds
            .Concat(result.FailedIds)
            .Concat(result.CountryRejectedIds)
            .Distinct().ToList();
        if (result.Serving is null)
        {
            if (result.CoreDiedLayer is not null)
            {
                // Mid-probe core death blames neither the
                // candidates nor the entry name; they retry on a
                // restarted pair.
                _consecutiveChainFailures++;
                return (BatchOutcome.CoreDied, testedIds, proved);
            }
            if (result.Poison.Count > 0 && proved == 0
                && result.Tested == 0)
            {
                return (BatchOutcome.PoisonIsolated, testedIds, proved);
            }
            return (BatchOutcome.NoAnswer, testedIds, proved);
        }
        _serving = byId[result.Serving.Id];
        _spares.Clear();
        _spareVerifiedAtMs.Clear();
        _spareProvenCountry.Clear();
        foreach (var spare in result.Spares)
            if (byId.TryGetValue(spare.Id, out var parsed))
            {
                _spares.Enqueue(parsed);
                _spareVerifiedAtMs[parsed.Candidate.Id] = NowMs();
                // Spares answered inside a country pool passed
                // the country proof hook; that proof, not the
                // remark, is their country membership.
                if (_settings.PoolSelection.Length == 2)
                    _spareProvenCountry[parsed.Candidate.Id] =
                        _settings.PoolSelection;
            }
        _appliedGuestBind = _pendingGuestBind;
        RestoreLanToState(_appliedGuestBind ??
            (_settings.LanOn ? ResolveGuestSnapshot() : null));
        SetExitCountry(_serving.CountryCode);
        return (BatchOutcome.Served, testedIds, proved);
    }

    // Reinstall the serving config with current LAN and stats.
    // Brief local inbound gap, chain intact.
    private async Task ApplyServingInboundLockedAsync(
        CancellationToken ct,
        TunVerificationRunner.LanShareAddress? snapshot = null,
        bool snapshotExplicit = false)
    {
        if (_serving is null) return;
        if (!snapshotExplicit)
            snapshot = _settings.LanOn
                ? ResolveGuestSnapshot() : null;
        var json = ServingJsonLocked(snapshot,
            guestOff: snapshotExplicit && snapshot is null);
        var guestIncluded = _pendingGuestBind is not null;
        try
        {
            await _supervisor.SwapXrayAsync(json, ct)
                .ConfigureAwait(false);
        }
        catch (ChainStartException ex)
            when (guestIncluded && ex.Layer == "xray" &&
                  !ct.IsCancellationRequested)
        {
            // Residual race the probe cannot close: the guest
            // socket was taken or the address vanished between
            // probe and Xray bind, and the failed swap stopped
            // the pair. Sharing degrades alone: suppress this
            // bind, restart the pair guest-off on the standing
            // entry attempt, session lives. A guest-off failure
            // propagates as the real core failure it is.
            if (snapshot is not null)
                _guestProbeFailedKey = GuestKey(snapshot);
            _log.Incident("lan",
                ("problem", "guest-swap-failed"),
                ("detail", ex.Message));
            if (!_guestFailureNarrated)
            {
                _guestFailureNarrated = true;
                AddStep("Sharing could not start on this network");
            }
            await _supervisor.StartAsync(
                ServingJsonLocked(snapshot, guestOff: true),
                _aetherArguments, ct).ConfigureAwait(false);
            _appliedGuestBind = null;
            if (_state.KillSwitchUp)
                await ReinstallKillSwitchLockedAsync(
                    ct, null, snapshotExplicit: true)
                    .ConfigureAwait(false);
        }
        _boundInterface = _egressInterface;
        if (_pendingGuestBind is not null)
            _appliedGuestBind = _pendingGuestBind;
        else if (!guestIncluded)
            _appliedGuestBind = null;
        RestoreLanToState(snapshot);
    }

    // The supervisor serving config, LAN and stats applied, with
    // the egress bind this session owes TUN. One builder so the
    // bind cannot be present on one road and missing on another.
    private string ServingJsonLocked(
        TunVerificationRunner.LanShareAddress? snapshot = null,
        bool guestOff = false) =>
        ServingJsonFor(_serving!, RequireCredentials(),
            snapshot, guestOff);

    // The final serving config for one proven candidate with the
    // selection credentials: LAN, stats and routing applied, the
    // egress bind this session owes TUN. Selection installs this
    // in its one swap; later roads rebuild the same shape here.
    private string ServingJsonFor(
        ParsedCandidate serving, SecondaryCredentials credentials,
        TunVerificationRunner.LanShareAddress? snapshot = null,
        bool guestOff = false)
    {
        // Stats port picked once and kept: rebuilding the
        // serving config must not move _apiPort to a config
        // that may never install, blinding traffic sampling
        // and the watcher on a failed swap.
        if (_apiPort == 0 || _apiPort == _state.SocksPort ||
            _apiPort == _tunLocalPort || _apiPort == _tunApiPort)
            _apiPort = PickDistinctPort(
                _state.SocksPort, _tunLocalPort, _tunApiPort);
        var lan = CurrentLan(snapshot, guestOff);
        return RoutingConfig.Apply(
            InboundConfig.Apply(
                ChainConfig.Serving(serving.Candidate, _state.SocksPort,
                    credentials, _egressInterface),
                lan, _apiPort),
            RoutingOptionsLocked(tunConfig: false, guestPresent: lan.On));
    }

    private SecondaryCredentials RequireCredentials() =>
        _credentials ?? throw new InvalidOperationException(
            "no selection credentials; refusing to build a serving config");

    // PickLoopbackPort closes its probe listener, so back-to-back
    // picks can repeat a port or land on a fixed chain port. Every
    // caller-picked port here stays distinct from the fixed
    // Aether and secondary ports and from its siblings.
    private static int PickDistinctPort(params int[] excluded)
    {
        for (var i = 0; i < 64; i++)
        {
            var port = CheckedFirstSelection.PickLoopbackPort();
            if (port != EngineConstants.AetherListenPort &&
                port != EngineConstants.SecondaryPort &&
                !excluded.Contains(port))
                return port;
        }
        throw new InvalidOperationException("no free loopback port found");
    }

    private void SetExitCountry(string code)
    {
        _state.ExitCountryCode = code;
        _state.ExitCountryName = code.Length == 2
            ? Countries.Of(code)?.EnglishName ?? code
            : "Automatic";
    }

    private async Task<bool> ProveCountryAsync(
        int socksPort, string expected, CancellationToken ct)
    {
        var (actual, _) = await ExitFactsViaSocksAsync(socksPort, ct)
            .ConfigureAwait(false);
        return string.Equals(actual, expected, StringComparison.OrdinalIgnoreCase);
    }

    // Exit country and exit IP from the same proof response:
    // Android line 1 flag/country and line 2 IP ride one fact.
    private async Task<(string Country, string Ip)> ExitFactsViaSocksAsync(
        int socksPort, CancellationToken ct)
    {
        try
        {
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
            deadline.CancelAfter(TimeSpan.FromSeconds(8));
            using var client = new HttpClient(new HttpClientHandler
            {
                Proxy = new WebProxy($"socks5://127.0.0.1:{socksPort}"),
                UseProxy = true,
            }) { Timeout = Timeout.InfiniteTimeSpan };
            // Capped read like every other road: a hostile or
            // broken exit must not stream unbounded into memory
            // inside the deadline.
            using var response = await client.GetAsync(
                "http://ip-api.com/json/?fields=countryCode,query",
                HttpCompletionOption.ResponseHeadersRead,
                deadline.Token).ConfigureAwait(false);
            await using var stream = await response.Content
                .ReadAsStreamAsync(deadline.Token)
                .ConfigureAwait(false);
            var buffer = new byte[64 * 1024];
            var read = 0;
            int chunk;
            while (read < buffer.Length
                   && (chunk = await stream.ReadAsync(
                       buffer.AsMemory(read),
                       deadline.Token).ConfigureAwait(false)) > 0)
                read += chunk;
            var json = System.Text.Encoding.UTF8.GetString(
                buffer, 0, read);
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            var country = root.TryGetProperty("countryCode", out var code)
                ? code.GetString() ?? "" : "";
            var ip = root.TryGetProperty("query", out var query)
                ? query.GetString() ?? "" : "";
            return (country, ip);
        }
        catch (OperationCanceledException)
            when (ct.IsCancellationRequested)
        {
            // Caller cancel is not a country rejection: feeding
            // it to dead and ghost shapes condemns on no evidence.
            throw;
        }
        catch
        {
            return ("", "");
        }
    }

    private async Task ProveExitCountryAsync(
        CancellationToken ct = default)
    {
        // Bind the proof to the session and serving exit that
        // fired it: a fast disconnect/reconnect must never
        // inherit the previous exit's country, IP, cleanness
        // or exact-pick consumption.
        var generation = _sessionGeneration;
        var servingRaw = _serving?.Raw;
        var socksPort = _state.SocksPort;
        bool StillMine() =>
            _state.IsConnected &&
            generation == _sessionGeneration &&
            servingRaw is not null &&
            _serving?.Raw == servingRaw;
        var (code, ip) = await ExitFactsViaSocksAsync(
            socksPort, ct).ConfigureAwait(false);
        if (!StillMine() || ct.IsCancellationRequested) return;
        if ((code.Length == 2 || ip.Length > 0) && _serving is not null &&
            _saved.ExactPickRaw == _serving.Raw)
        {
            _saved.ConsumeExactPick();
            _poolStateSignature = null;
            AddLog("exact pick consumed on exit proof");
        }
        if (code.Length == 2)
        {
            SetExitCountry(code);
            // Membership follows proof, not the remark claim:
            // pool switches judge the serving exit by where it
            // actually exits.
            if (_serving is not null && _serving.CountryCode != code)
                _serving = _serving with { CountryCode = code };
        }
        if (ip.Length > 0 && ip != _state.ExitIp)
        {
            _state.ExitIp = ip;
            _state.CleanPercent = -1;
            _state.CleanLevel = "";
            _state.Cleanness = null;
            Notify(causedByUser: true);
            // Cleanness behind live traffic, never in the
            // connect path: the gauge fills when scored.
            var result = await Cleanness.FetchAsync(
                ip, socksPort,
                new CleannessFetchOptions
                {
                    CacheFilePath = Path.Combine(
                        _stateDir, "cleanness-cache.json"),
                }, ct).ConfigureAwait(false);
            if (result is not null && StillMine() &&
                _state.ExitIp == ip)
            {
                _state.Cleanness = result;
                _state.CleanPercent = result.Percent;
                _state.CleanLevel = result.Level;
                Notify(causedByUser: true);
            }
        }
        else if (code.Length == 2) Notify(causedByUser: true);
    }

    private void ClearExitFacts()
    {
        _state.ExitIp = "";
        _state.PingMs = 0;
        _state.CleanPercent = -1;
        _state.CleanLevel = "";
        _state.Cleanness = null;
    }

    // ---- modes ---------------------------------------------------

    public async Task SetModeAsync(ConnectionMode mode)
    {
        // Registered before the gate wait: Disconnect cancels a
        // queued mode change and one sitting in the UAC prompt
        // alike. The token rides ApplyModeLockedAsync into the
        // helper launch; a prompt already on screen is the
        // operating system's, and cancellation lands the moment
        // it answers, before any road is dropped.
        var operation = _operations.Register();
        var gateHeld = false;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            _settings.Mode = mode.ToString();
            SaveSettings();
            if (_state.IsConnected)
            {
                _operating = true;
                await ApplyModeLockedAsync(mode, operation.Token)
                    .ConfigureAwait(false);
                if (_state.IsConnected)
                    ApplyTerminalEnvironmentLocked();
                AddStep("Connection mode");
            }
            else _state.Mode = mode;
            Notify(causedByUser: true);
        }
        catch (OperationCanceledException)
        {
            AddLog("mode change cancelled by disconnect; " +
                   "teardown owns the roads now");
        }
        catch (Exception ex)
        {
            AddLog($"mode change failed: {ex.Message}");
            AddStep("Connect failed");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    // Applies a mode to the live chain, replacement road first:
    // the old road is dropped only after the new one stands, so
    // a UAC prompt, a failed TUN rise or a refused proxy apply
    // never leaves the user uncovered on a filtered road while
    // the chain still runs. TUN rises while the system proxy
    // still covers proxy-aware apps, then the proxy is
    // restored. The system proxy applies while TUN still
    // captures everything, then TUN stops. SOCKS only is the
    // one mode whose whole meaning is dropping both roads, and
    // there TUN stops under proxy cover before the proxy is
    // restored. Every failure narrates its layer and lands in
    // a mode that actually works, never a silent
    // proxy-on-TUN-absent state.
    private async Task ApplyModeLockedAsync(ConnectionMode mode, CancellationToken ct)
    {
        switch (mode)
        {
            case ConnectionMode.Tun:
                if (await StartTunLockedAsync(ct).ConfigureAwait(false))
                {
                    _state.Mode = ConnectionMode.Tun;
                    _state.TunDegraded = false;
                    RestoreSystemProxyLocked();
                    return;
                }
                if (_supervisor.State != ChainState.Running)
                {
                    // The bind swap or a core failure killed the
                    // chain; claiming SOCKS keeps working would
                    // be a lie. Tear down and say so.
                    await TeardownLockedAsync("tun-bind-failed")
                        .ConfigureAwait(false);
                    _state.State = ConnectionState.Error;
                    AddStep("Core failed");
                    return;
                }
                // TUN failed with the chain alive: the old road
                // was never dropped, so keep it and say so. The
                // fallback is session-only (user ruling
                // 2026-12-23): persisting it silently overwrote
                // the VPN choice he set, so disconnect and
                // reconnect came back in proxy mode. The saved
                // mode stays his; the next connect retries TUN.
                var fallback = _systemProxy.IsApplied
                    || ApplySystemProxyLocked()
                    ? ConnectionMode.SystemProxy
                    : ConnectionMode.SocksOnly;
                _state.Mode = fallback;
                _state.TunDegraded = true;
                AddStep("TUN stays off; SOCKS and system proxy keep working");
                AddLog($"TUN fallback {fallback} this session only; " +
                       "saved mode stays " +
                       $"{_settings.ConnectionMode}, next connect " +
                       "retries it");
                return;
            case ConnectionMode.SystemProxy:
                if (ApplySystemProxyLocked())
                {
                    _state.Mode = ConnectionMode.SystemProxy;
                    _state.TunDegraded = false;
                    if (_tunUp)
                        await StopTunLockedAsync().ConfigureAwait(false);
                    return;
                }
                if (_tunUp)
                {
                    // Proxy refused, TUN never dropped: TUN keeps
                    // covering the whole computer and the mode
                    // says so instead of claiming SOCKS only.
                    _state.Mode = ConnectionMode.Tun;
                    AddLog("system proxy apply failed; tunnel " +
                           "keeps working, mode stays TUN");
                    return;
                }
                _state.Mode = ConnectionMode.SocksOnly;
                return;
            default:
                if (_tunUp)
                    await StopTunLockedAsync().ConfigureAwait(false);
                RestoreSystemProxyLocked();
                _state.Mode = ConnectionMode.SocksOnly;
                return;
        }
    }

    private void ApplyTerminalEnvironmentLocked()
    {
        if (!_settings.TerminalEnvironment ||
            _systemProxy.IsEnvironmentApplied)
            return;
        var outcome = _systemProxy.ApplyEnvironmentToggle(
            ProxyClientPort());
        if (outcome.Ok)
            AddLog("terminal environment applied; " +
                   TerminalProxy.AlreadyOpenWarning);
        else
        {
            AddStep("Terminal proxy failed");
            AddLog($"terminal environment failed leg=" +
                   $"{outcome.Leg} {outcome.Detail}");
        }
    }

    public async Task SetTerminalEnvironmentAsync(bool enabled)
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _settings.TerminalEnvironment = enabled;
            SaveSettings();
            if (enabled && _state.IsConnected)
                ApplyTerminalEnvironmentLocked();
            else if (!enabled &&
                     _systemProxy.IsEnvironmentApplied &&
                     !_systemProxy.IsApplied)
                RestoreSystemProxyLocked(
                    restoreEnvironment: true);
            else if (!enabled &&
                     _systemProxy.IsEnvironmentApplied)
            {
                // Attached to the system proxy record: restore
                // both, then re-apply the proxy alone so the
                // mode keeps standing without the variables.
                RestoreSystemProxyLocked(
                    restoreEnvironment: true);
                if (_state.Mode == ConnectionMode.SystemProxy)
                    ApplySystemProxyLocked();
            }
            Notify(causedByUser: true);
        }
        finally { _gate.Release(); }
    }

    // Restore the previous system proxy if ours is applied,
    // narrating a refusal. Callers run this only after the
    // replacement road stands, or in teardown after the TUN
    // core stops.
    private void RestoreSystemProxyLocked(
        bool restoreEnvironment = false)
    {
        if (!_systemProxy.IsApplied &&
            !(restoreEnvironment &&
              _systemProxy.IsEnvironmentApplied))
            return;
        var restored = _systemProxy.Restore();
        if (!restored.Ok)
        {
            _state.ProxyRecoveryPending = true;
            AddStep("Previous system proxy could not be restored");
            AddLog($"system proxy restore failed leg={restored.Leg} {restored.Detail}");
        }
    }

    // Proxy clients dial the Connections tap when it binds
    // (destinations and per-connection rates, Android road);
    // tap failure keeps the direct road to Xray, the tunnel
    // never breaks for a list.
    private int ProxyClientPort() =>
        Connections.EnsureTap(_state.SocksPort) is var tap
            && tap > 0 ? tap : _state.SocksPort;

    private bool ApplySystemProxyLocked()
    {
        var clientPort = ProxyClientPort();
        Connections.BeginSession();
        Connections.StartRecorder(() => _state.SocksPort);
        if (_systemProxy.IsApplied
            && _systemProxy.AppliedPort == clientPort)
            return true;
        var environmentWasApplied =
            _systemProxy.IsEnvironmentApplied;
        if (_systemProxy.IsApplied)
        {
            // Applied shape points at a dead port after a
            // reconnect port change: restore it, then apply
            // fresh at the live port. Claiming SystemProxy
            // while browsers dial a dead port is a lie. The
            // restore also restores attached terminal
            // variables, so they are re-applied below at the
            // live port instead of silently vanishing while
            // their toggle still says on.
            AddLog("system proxy applied at a stale port; " +
                   "restoring and re-applying at the live port");
            RestoreSystemProxyLocked();
            if (_systemProxy.IsApplied) return false;
        }
        var outcome = _systemProxy.Apply(clientPort);
        if (environmentWasApplied &&
            _settings.TerminalEnvironment)
            ApplyTerminalEnvironmentLocked();
        if (outcome.Ok)
        {
            AddLog($"system proxy applied {outcome.Detail}");
            return true;
        }
        AddStep("System proxy failed, SOCKS only");
        AddLog($"system proxy apply failed leg={outcome.Leg} {outcome.Detail}");
        _log.Incident("system-proxy", ("leg", outcome.Leg),
            ("detail", outcome.Detail));
        return false;
    }

    // Bind the supervisor exit-node to the physical uplink before
    // TUN rises, before the helper launches, before any UAC
    // prompt: Aether egress rides the supervisor secondary rule 0,
    // so that is the config whose freedom outbound must not route
    // into xray_tun. False means TUN refuses, honestly, and no
    // prompt was spent finding out.
    private async Task<bool> EnsureSupervisorBoundLockedAsync(
        CancellationToken ct, bool keepExistingIfUnresolved = false)
    {
        var physical = TunVerificationRunner.PhysicalUplinkInterfaceName();
        if (physical is null)
        {
            if (keepExistingIfUnresolved && _boundInterface is not null)
            {
                AddLog("physical uplink not re-resolved; keeping " +
                       $"existing egress bind {_boundInterface}");
                return true;
            }
            // PattN has no such precondition: its one core binds
            // its own outbounds through the TUN inbound's
            // autoOutboundsInterface auto, now copied into the
            // helper core. Named adaptation for the split GUI:
            // Aether egress rides this supervisor core, which has
            // no TUN inbound and no auto road, so an unresolved
            // uplink refuses TUN here, before any UAC prompt,
            // instead of looping egress into the TUN and failing
            // verification after the prompt was spent.
            AddLog("physical uplink not resolved; TUN refused " +
                   "before elevation, supervisor egress cannot " +
                   "bind outside the TUN");
            _log.Incident("tun", ("leg", "physical-interface"),
                ("verdict", "unresolved-refused-before-uac"));
            return false;
        }
        _egressInterface = physical;
        if (_boundInterface == physical) return true;
        if (_serving is null) return true;
        try
        {
            await ApplyServingInboundLockedAsync(ct).ConfigureAwait(false);
            AddLog($"supervisor egress bound to {physical} before TUN rises");
            return true;
        }
        catch (ChainStartException ex)
        {
            _boundInterface = null;
            AddStep("Core failed");
            AddLog($"egress bind swap failed layer={ex.Layer}: {ex.Message}");
            return false;
        }
    }

    // Only-listed fail-closed on every TUN road, not only
    // initial connect: mode switch and TUN restart rebuild
    // the same config, and an empty effective selection must
    // never silently become tunnel-everything.
    private bool OnlyListedEmpty() =>
        _settings.SplitEnabled && !_settings.SplitBypass &&
        !_settings.KillSwitch &&
        EffectiveSplitProcesses().Count == 0;

    private async Task<bool> StartTunLockedAsync(CancellationToken ct)
    {
        if (_tunUp) return true;
        if (OnlyListedEmpty())
        {
            AddStep("Select apps for split tunneling first");
            AddLog("split tunneling only-listed selection is " +
                   "empty or all stale; TUN refused rather " +
                   "than tunnel every app");
            _log.Incident("tun",
                ("leg", "split-only-listed"),
                ("verdict", "no-effective-apps"));
            return false;
        }
        if (_serving is null)
        {
            AddLog("TUN refused: no serving exit standing");
            return false;
        }
        if (!File.Exists(HelperExe))
        {
            AddLog($"helper missing at {HelperExe}");
            return false;
        }
        // Egress bind first, before elevation: no named uplink or
        // a failed bind swap refuses TUN without a UAC prompt.
        if (!await EnsureSupervisorBoundLockedAsync(ct).ConfigureAwait(false))
            return false;
        if (!await LaunchHelperLockedAsync(ct).ConfigureAwait(false))
            return false;
        // Marker before install is requested: a crash from here
        // on strands persistent filters, and launch detection
        // must find them.
        if (!_settings.KillSwitch && _strandedKillSwitch)
        {
            // Setting off: stale filters get swept, never a
            // fresh install forced on against the setting.
            var swept = await _helper!.SendAsync(
                new HelperRequest(HelperOp.SweepKillSwitch), ct)
                .ConfigureAwait(false);
            if (swept.Ok)
            {
                _strandedKillSwitch = false;
                // The verdict falls with the filters: leaving
                // KillSwitchUp set here fed the LUID reinstall
                // below and resurrected a fresh set against
                // the off setting.
                _state.KillSwitchUp = false;
                ClearKillSwitchMarker();
            }
            else
            {
                // Stranded filters still stand and the setting
                // is off: TUN refuses here rather than rising
                // under them and reinstalling them with the
                // TUN permit. The sweep road stays disconnect
                // or the next connect.
                AddLog("stranded kill switch sweep failed, " +
                       $"TUN refused with setting off: {swept.Message}");
                await StopHelperLockedAsync(
                    removeKillSwitch: false)
                    .ConfigureAwait(false);
                return false;
            }
        }
        if (_settings.KillSwitch)
        {
            if (!WriteKillSwitchMarker())
            {
                // No marker, no install: a crash would strand
                // persistent filters launch detection cannot see
                // when unelevated enumeration is refused.
                AddLog("kill switch install refused: marker write failed");
                await StopHelperLockedAsync(removeKillSwitch: false)
                    .ConfigureAwait(false);
                return false;
            }
            // Kill switch first, before TUN rises: blocking hold.
            // The install also removes stale filters a crashed
            // session stranded, inside this same helper session.
            // Kill switch off is the Android default posture: TUN
            // still rises, no WFP block is installed.
            var install = await _helper!.SendAsync(
                KillSwitchInstallRequest(), ct).ConfigureAwait(false);
            if (!install.Ok)
            {
                AddLog($"kill switch install failed: {install.Message}");
                await StopHelperLockedAsync(removeKillSwitch: true)
                    .ConfigureAwait(false);
                return false;
            }
            _state.KillSwitchUp = true;
            _strandedKillSwitch = false;
        }
        if (await StartTunCoreLockedAsync(ct).ConfigureAwait(false)
            != TunStartOutcome.Started)
        {
            await StopHelperLockedAsync(removeKillSwitch: true).ConfigureAwait(false);
            return false;
        }
        _tunUp = true;
        AddStep("Raising tunnel");
        return true;
    }

    // LightFailed is a switch start that reused standing shape
    // and failed any leg: the caller retries the full road once
    // before giving TUN up, so the light road never decides a
    // failure the full road would not have decided.
    private enum TunStartOutcome { Started, Failed, LightFailed }

    // standing is the exit-switch shape captured before the old
    // core stopped, null on a fresh TUN rise. The full road is
    // exactly the old start; the light road (TunSwitchCost)
    // reuses proven ports, skips the identical-LUID filter
    // reinstall, and re-proves the data plane, with every doubt
    // falling back to full inside this same start or, on a light
    // failure, to one full retry by the caller.
    private async Task<TunStartOutcome> StartTunCoreLockedAsync(
        CancellationToken ct, TunSwitchShape? standing = null)
    {
        if (_helper is null || _serving is null)
            return TunStartOutcome.Failed;
        var lightAttempted = false;
        try
        {
            // The supervisor config already binds egress to this
            // interface (EnsureSupervisorBoundLockedAsync, before
            // TUN rose). The helper config carries the same bind
            // as defense in depth, though its exit-node is not
            // the road Aether egress takes.
            var physicalInterface = _egressInterface ??
                TunVerificationRunner.PhysicalUplinkInterfaceName();
            if (physicalInterface is null)
            {
                AddLog("TUN refused: no physical uplink interface found");
                _log.Incident("tun", ("leg", "physical-interface"),
                    ("verdict", "none-found"));
                return TunStartOutcome.Failed;
            }
            _egressInterface = physicalInterface;
            var (ipv6Disabled, hasGlobalIpv6) = Ipv6Shape();
            var lanShape = LanListenShape();
            var decision = TunSwitchCost.BeforeStart(
                standing, physicalInterface, _state.KillSwitchUp,
                ipv6Disabled, hasGlobalIpv6, _state.SocksPort,
                lanShape.Port, lanShape.Address);
            lightAttempted = decision.ReusePorts;
            int secondaryPort;
            if (decision.ReusePorts)
            {
                // Ports the standing core already proved, reused:
                // no fresh probe binds, and the stats client on
                // the standing api port keeps its connection.
                _tunLocalPort = standing!.TunLocalPort;
                _tunApiPort = standing.TunApiPort;
                secondaryPort = standing.SecondaryPort;
            }
            else
            {
                _tunLocalPort = PickDistinctPort(
                    _state.SocksPort, _apiPort);
                _tunApiPort = PickDistinctPort(
                    _state.SocksPort, _apiPort, _tunLocalPort);
                secondaryPort = PickDistinctPort(
                    _state.SocksPort, _apiPort, _tunLocalPort,
                    _tunApiPort);
            }
            var json = RoutingConfig.Apply(
                InboundConfig.ApplyTun(
                    ChainConfig.ServingTun(_serving.Candidate, _tunLocalPort,
                        RequireCredentials(), physicalInterface,
                        enableIPv6Address: true, ipv6Disabled, hasGlobalIpv6),
                    _tunLocalPort, secondaryPort, _tunApiPort),
                RoutingOptionsLocked(tunConfig: true));
            await File.WriteAllTextAsync(TunConfigFile, json, ct)
                .ConfigureAwait(false);
            var started = await _helper.SendAsync(new HelperRequest(
                HelperOp.StartTunCore,
                XrayPath: _folders.XrayFile, ConfigPath: TunConfigFile), ct)
                .ConfigureAwait(false);
            if (!started.Ok)
            {
                AddLog($"TUN core start failed: {started.Message}");
                DeleteTunConfigFile();
                return lightAttempted
                    ? TunStartOutcome.LightFailed
                    : TunStartOutcome.Failed;
            }
            // Kill switch LUID permit BEFORE verification: the
            // filters installed before TUN rose carry no TUN
            // interface permit, and verification rides OS routing
            // from this GUI process, which the permit set does not
            // name. Verifying first fails clean TUN connects by
            // our own block. Wait for the adapter, reinstall with
            // its LUID, then verify. A switch whose adapter
            // returns under the standing LUID skips the reinstall:
            // the standing filters already permit that exact
            // interface, and deleting and re-adding the identical
            // set is pure BFE churn under the blocking hold. The
            // LUID poll also runs for a light candidate with the
            // kill switch off, because the same-LUID proof is
            // what earns the data-plane-only verification.
            ulong? luid = null;
            if (_state.KillSwitchUp || decision.ReusePorts)
            {
                for (var i = 0; i < 40 && luid is null; i++)
                {
                    luid = TunVerificationRunner.AdapterLuid();
                    if (luid is null)
                        await Task.Delay(250, ct).ConfigureAwait(false);
                }
                decision = TunSwitchCost.AfterStart(
                    decision, standing, luid);
            }
            if (_state.KillSwitchUp &&
                KillSwitchReinstallAllowed(
                    _settings.KillSwitch, _strandedKillSwitch) &&
                !decision.SkipFilterReinstall)
            {
                string? reinstallFailure = null;
                if (luid is not null)
                {
                    var reinstall = await _helper.SendAsync(
                        KillSwitchInstallRequest(luid), ct)
                        .ConfigureAwait(false);
                    if (!reinstall.Ok)
                        reinstallFailure = reinstall.Message;
                }
                else
                {
                    reinstallFailure = "TUN adapter LUID not found";
                }
                if (reinstallFailure is not null)
                {
                    // Filters without the TUN permit block our own
                    // verification legs. Judging that as a TUN
                    // failure would tear down and persist the
                    // fallback mode for a transient reinstall
                    // miss. Name the layer, stop the core, fail
                    // this start only. A light attempt narrates
                    // no failure step yet: the caller's full
                    // retry is still owed its verdict.
                    if (!lightAttempted) AddStep("Tunnel failed");
                    AddLog("kill switch LUID reinstall failed: " +
                           reinstallFailure);
                    _log.Incident("tun",
                        ("leg", "kill-switch-luid"));
                    await _helper.SendAsync(
                        new HelperRequest(HelperOp.StopTunCore), ct)
                        .ConfigureAwait(false);
                    DeleteTunConfigFile();
                    return lightAttempted
                        ? TunStartOutcome.LightFailed
                        : TunStartOutcome.Failed;
                }
            }
            // Post-start verification, mandatory: adapter, routes,
            // DNS, data, IPv6. One run only: every leg already
            // carries its own timeout and the adapter leg polls
            // while the adapter settles, so retrying the whole
            // run would stack those timeouts into minutes. The
            // switch light road runs the data-plane shape of the
            // same legs (RunSwitchAsync); its failure is not a
            // verdict either, the full retry decides.
            var verification = decision.DataPlaneOnlyVerification
                ? await TunVerificationRunner.RunSwitchAsync(
                    _tunLocalPort, tunCarriesIPv6: !ipv6Disabled, ct)
                    .ConfigureAwait(false)
                : await TunVerificationRunner.RunAsync(
                    _tunLocalPort, tunCarriesIPv6: !ipv6Disabled, ct)
                    .ConfigureAwait(false);
            if (!verification.Passed)
            {
                if (!lightAttempted) AddStep("Tunnel failed");
                AddLog(verification.Narration);
                AddLog($"TUN verification legs: {verification.Detail}");
                _log.Incident("tun",
                    ("leg", verification.FirstFailure?.ToString() ?? "unknown"),
                    ("detail", verification.Detail));
                await _helper.SendAsync(
                    new HelperRequest(HelperOp.StopTunCore), ct)
                    .ConfigureAwait(false);
                DeleteTunConfigFile();
                return lightAttempted
                    ? TunStartOutcome.LightFailed
                    : TunStartOutcome.Failed;
            }
            AddLog(verification.Narration);
            AddLog($"TUN verification legs: {verification.Detail}");
            if (decision.DataPlaneOnlyVerification)
                AddLog("TUN exit switch: standing adapter, routes, " +
                       "filters and ports reused; data plane " +
                       "re-proved on the new exit");
            else if (standing is not null)
                AddLog("TUN exit switch: standing shape moved; " +
                       "full restart proof ran");
            // The shape the next switch may reuse, from the start
            // that just proved. The LUID read here is the one
            // enumeration a kill-switch-off full rise pays so its
            // first switch can still take the light road.
            var standingLan = LanListenShape();
            _tunStanding = new TunSwitchShape(
                luid ?? TunVerificationRunner.AdapterLuid(),
                physicalInterface, _state.KillSwitchUp,
                ipv6Disabled, hasGlobalIpv6,
                _tunLocalPort, _tunApiPort, secondaryPort,
                standingLan.Port, standingLan.Address);
            return TunStartOutcome.Started;
        }
        catch (Exception ex)
        {
            // Any failure road: stop the core before the caller
            // removes the kill switch, and the credential file
            // never outlives the attempt.
            AddLog($"TUN core start failed: {ex.Message}");
            try
            {
                await _helper.SendAsync(new HelperRequest(HelperOp.StopTunCore))
                    .ConfigureAwait(false);
            }
            catch { /* helper ordering still guards removal */ }
            DeleteTunConfigFile();
            if (ex is OperationCanceledException) throw;
            return lightAttempted
                ? TunStartOutcome.LightFailed
                : TunStartOutcome.Failed;
        }
    }

    private static (bool Ipv6Disabled, bool HasGlobalIpv6) Ipv6Shape()
    {
        try
        {
            var hasGlobal = NetworkInterface.GetAllNetworkInterfaces()
                .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                            n.Name != TunInbound.AdapterName)
                .SelectMany(n => n.GetIPProperties().UnicastAddresses)
                .Any(a => a.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
                          !a.Address.IsIPv6LinkLocal && !a.Address.IsIPv6SiteLocal);
            return (Ipv6DisabledByOs(), hasGlobal);
        }
        catch
        {
            return (Ipv6DisabledByOs(), false);
        }
    }

    // Microsoft DisabledComponents road: 0xFF disables IPv6
    // except loopback, 0x10 disables native IPv6 interfaces.
    // Either means the TUN must not claim a v6 address the OS
    // will refuse; unreadable registry reads not disabled, the
    // adapter-shape leg still judges what materialized.
    internal static bool Ipv6DisabledVerdict(int? disabledComponents) =>
        disabledComponents is { } value
        && ((value & 0xFF) == 0xFF || (value & 0x10) != 0);

    private static bool Ipv6DisabledByOs()
    {
        if (!OperatingSystem.IsWindows()) return false;
        try
        {
            using var key = Microsoft.Win32.Registry.LocalMachine
                .OpenSubKey(
                    @"SYSTEM\CurrentControlSet\Services\Tcpip6\Parameters");
            return Ipv6DisabledVerdict(
                key?.GetValue("DisabledComponents") as int?);
        }
        catch (Exception ex) when (ex is
            System.Security.SecurityException
            or UnauthorizedAccessException or IOException)
        {
            return false;
        }
    }

    private async Task StopTunLockedAsync()
    {
        if (_helper is not null)
        {
            try
            {
                await _helper.SendAsync(new HelperRequest(HelperOp.StopTunCore))
                    .ConfigureAwait(false);
            }
            catch (Exception ex) { AddLog($"TUN core stop failed: {ex.Message}"); }
        }
        _tunUp = false;
        DeleteTunConfigFile();
        await StopHelperLockedAsync(removeKillSwitch: true).ConfigureAwait(false);
    }

    private async Task StopHelperLockedAsync(bool removeKillSwitch)
    {
        if (_helper is null)
        {
            DeleteTunConfigFile();
            return;
        }
        try
        {
            // Only roads that actually installed filters may
            // remove, sweep, mark stranded or prompt. Kill switch
            // off plus a dead helper must not manufacture stranded
            // filters out of a failed remove of nothing.
            var filtersExpected = _state.KillSwitchUp ||
                _strandedKillSwitch ||
                File.Exists(KillSwitchMarkerFile);
            if (removeKillSwitch && filtersExpected)
            {
                // Stop road, every path: the TUN core stops before
                // the kill switch falls. Helper ordering refuses
                // removal while the core runs, so a core that will
                // not die keeps the block up instead of failing open.
                var stopped = await _helper.SendAsync(
                    new HelperRequest(HelperOp.StopTunCore))
                    .ConfigureAwait(false);
                if (!stopped.Ok)
                    AddLog($"TUN core stop failed: {stopped.Message}");
                DeleteTunConfigFile();
                var removed = await _helper.SendAsync(
                    new HelperRequest(HelperOp.RemoveKillSwitch))
                    .ConfigureAwait(false);
                // Sweep after removal cleans provider leftovers a
                // crashed session or a partial removal left behind.
                // It is a recovery road: helper ordering refuses it
                // in a live session, so it can never drop the block
                // under a running core. Launch only detects
                // stranded filters (marker plus read-only
                // enumeration); the elevated sweep runs on connect
                // or disconnect, never as a launch prompt.
                var swept = await _helper.SendAsync(
                    new HelperRequest(HelperOp.SweepKillSwitch))
                    .ConfigureAwait(false);
                _state.KillSwitchUp = !(removed.Ok && swept.Ok) &&
                                      !(swept.Ok && stopped.Ok);
                if (!_state.KillSwitchUp)
                {
                    // Removal plus sweep confirmed: the marker and
                    // any stranded verdict clear with the filters.
                    _strandedKillSwitch = false;
                    ClearKillSwitchMarker();
                }
                else
                {
                    _strandedKillSwitch = true;
                    WriteKillSwitchMarker();
                    AddStep("Kill switch");
                    AddLog($"kill switch removal failed: {removed.Message}; " +
                           $"sweep: {swept.Message}; filters remain and " +
                           "will be swept on next connect or disconnect");
                }
            }
            await _helper.SendAsync(new HelperRequest(HelperOp.Shutdown))
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            AddLog($"helper shutdown failed: {ex.Message}");
            // Filters may still stand with no session to remove
            // them: mark stranded in-session so teardown and
            // disconnect sweep roads can reach them, not only
            // launch detection.
            if (_state.KillSwitchUp || _strandedKillSwitch)
            {
                _strandedKillSwitch = true;
                WriteKillSwitchMarker();
            }
        }
        finally
        {
            // Dispose isolated and state cleared regardless:
            // a throwing dispose must not leave a dead helper
            // standing as the session every later road trusts.
            try { _helper.Dispose(); }
            catch (Exception ex)
            {
                AddLog($"helper dispose failed: {ex.Message}");
            }
            _helper = null;
            _tunUp = false;
            _tunStanding = null;
            DeleteTunConfigFile();
        }
    }

    // Restart the helper TUN core on a new exit under the blocking
    // hold: filters stay up, only the core cycles. The standing
    // shape rides into the start so an unchanged adapter, routes
    // and filter set are not rebuilt (TunSwitchCost); a light
    // failure retries the full road once, filters still up,
    // before TUN is given up and the session fallback.
    private async Task RestartTunCoreLockedAsync(CancellationToken ct)
    {
        if (!_tunUp || _helper is null) return;
        if (OnlyListedEmpty())
        {
            AddStep("Select apps for split tunneling first");
            AddLog("split tunneling only-listed selection " +
                   "emptied mid-session; TUN stops and the " +
                   "fallback stands, never tunnel-all");
            await StopTunLockedAsync().ConfigureAwait(false);
            ApplyTunFallbackLocked();
            return;
        }
        // Re-bind supervisor egress first if the uplink changed
        // under the live TUN; the kill-switch hold covers the swap.
        if (!await EnsureSupervisorBoundLockedAsync(
                ct, keepExistingIfUnresolved: true).ConfigureAwait(false) ||
            _supervisor.State != ChainState.Running)
        {
            AddStep("Tunnel failed");
            await StopTunLockedAsync().ConfigureAwait(false);
            ApplyTunFallbackLocked();
            return;
        }
        var standing = _tunStanding;
        var stopReply = await _helper.SendAsync(
            new HelperRequest(HelperOp.StopTunCore), ct)
            .ConfigureAwait(false);
        if (!stopReply.Ok)
        {
            // Old core may still be healthy and standing: a
            // start now would refuse as already running and the
            // fallback road would claim TUN off over a working
            // tunnel. Keep the standing TUN and narrate.
            AddLog($"TUN core stop refused: {stopReply.Message}; " +
                   "standing TUN kept");
            return;
        }
        var outcome = await StartTunCoreLockedAsync(ct, standing)
            .ConfigureAwait(false);
        if (outcome == TunStartOutcome.LightFailed)
        {
            AddLog("TUN light switch start failed; retrying the " +
                   "full restart road once under the blocking hold");
            outcome = await StartTunCoreLockedAsync(ct)
                .ConfigureAwait(false);
        }
        if (outcome != TunStartOutcome.Started)
        {
            AddStep("Tunnel failed");
            await StopTunLockedAsync().ConfigureAwait(false);
            ApplyTunFallbackLocked();
        }
    }

    // TUN fell back mid-session: session-only fallback, the
    // saved mode stays the user's choice (2026-12-23 ruling
    // above), so the next connect retries TUN.
    private void ApplyTunFallbackLocked()
    {
        var fallback = ApplySystemProxyLocked()
            ? ConnectionMode.SystemProxy
            : ConnectionMode.SocksOnly;
        _state.Mode = fallback;
        _state.TunDegraded = true;
        AddStep("TUN stays off; SOCKS and system proxy keep working");
        AddLog($"TUN fallback {fallback} this session only; " +
               $"saved mode stays {_settings.ConnectionMode}");
    }

    // ---- next exit, country, LAN ---------------------------------

    public async Task NextExitAsync()
    {
        if (!_state.IsConnected) return;
        var operation = _operations.Register();
        var gateHeld = false;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            if (!_state.IsConnected) return;
            _operating = true;
            if (_saved.PinnedRaw is not null)
            {
                _saved.SetPin(null);
                _poolStateSignature = null;
                AddStep("Exit unpinned");
            }
            AddStep("Finding next exit");
            Notify(causedByUser: true);
            // Expired spares drop at take time, Android rule:
            // an exit verified over five minutes ago is not
            // swapped in unproven. With none fresh left the
            // reselection below is the refill window, probing
            // fresh candidates on the standing entry.
            PruneExpiredSpares();
            if (_spares.Count > 0)
            {
                var previous = _serving;
                // Policy pick among the proven spares, never
                // queue order: recent exits deprioritized,
                // uniform among equals.
                var spareList = _spares.ToList();
                var picked = NextExitPolicy.Choose(spareList,
                    spare => spare.Raw, _ => "",
                    previous?.Raw, "", _recentExits,
                    differentDataCenter: false, Random.Shared)
                    ?? spareList[0];
                _spares.Clear();
                foreach (var spare in spareList)
                    if (!ReferenceEquals(spare, picked))
                        _spares.Enqueue(spare);
                _serving = picked;
                _recentExits.Record(_serving.Raw, "");
                _spareVerifiedAtMs.Remove(_serving.Candidate.Id);
                if (previous is not null)
                {
                    // The previous serving exit was proven by
                    // live traffic until this switch, so its
                    // verification stamp is now.
                    _spares.Enqueue(previous);
                    _spareVerifiedAtMs[previous.Candidate.Id] = NowMs();
                    if (_settings.PoolSelection.Length == 2 &&
                        previous.CountryCode ==
                            _settings.PoolSelection)
                        _spareProvenCountry[previous.Candidate.Id] =
                            _settings.PoolSelection;
                }
                await ApplyServingInboundLockedAsync(operation.Token)
                    .ConfigureAwait(false);
                await RestartTunCoreLockedAsync(operation.Token)
                    .ConfigureAwait(false);
                SetExitCountry(_serving.CountryCode);
                AddStep("Exit switched");
            }
            else if (!await ReselectLockedAsync(operation.Token,
                             nextPress: true)
                         .ConfigureAwait(false))
            {
                if (_state.IsConnected) AddStep("Switch failed, staying");
            }
            else AddStep("Exit switched");
            // New serving exit, fresh watcher establish sequence;
            // entry pending winner and ghost incident stand.
            _watcher?.RestartMonitoring(NowMs());
            Notify(causedByUser: true);
            Fire(ProveExitCountryAsync(
                _sessionCts?.Token ?? CancellationToken.None));
        }
        catch (OperationCanceledException)
        {
            AddLog("next exit cancelled by disconnect; " +
                   "teardown owns the chain now");
        }
        catch (Exception ex)
        {
            AddLog($"next exit failed: {ex.Message}");
            if (_supervisor.State != ChainState.Running)
            {
                await TeardownLockedAsync("next-exit-failed")
                    .ConfigureAwait(false);
                _state.State = ConnectionState.Error;
                AddStep("Core failed");
            }
            else AddStep("Switch failed, staying");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    // Drop spares whose verification expired (SpareReprobeMs,
    // Android SPARE_REPROBE_MS). Called at take time here and
    // on the session tick, so the watcher switch road in the
    // other partial also only ever sees fresh spares. No
    // refill beside live serving: reselection is the refill.
    private void PruneExpiredSpares()
    {
        if (_spares.Count == 0) return;
        var now = NowMs();
        var kept = _spares.Where(spare =>
            _spareVerifiedAtMs.TryGetValue(
                spare.Candidate.Id, out var verifiedAt)
            && !SpareVerificationExpired(verifiedAt, now)).ToList();
        var dropped = _spares.Count - kept.Count;
        if (dropped == 0) return;
        _spares.Clear();
        foreach (var spare in kept) _spares.Enqueue(spare);
        AddLog($"dropped {dropped} expired spare(s); " +
               $"{kept.Count} fresh spare(s) left");
    }

    // Android retains only spares still in the selected pool.
    // A spare proven in the old country, subscription or saved
    // pool must never serve after a pool switch, Next exit and
    // watcher switch included.
    private void PruneSparesOutsidePool(string pool)
    {
        if (_spares.Count == 0) return;
        var lines = pool.Length == 2
            ? null : PoolLines(pool).ToHashSet(StringComparer.Ordinal);
        var kept = _spares.Where(spare => pool.Length == 2
            ? _spareProvenCountry.TryGetValue(
                    spare.Candidate.Id, out var proven)
                && proven == pool
            : lines!.Contains(spare.Raw)).ToList();
        if (kept.Count == _spares.Count) return;
        var dropped = _spares.Count - kept.Count;
        _spares.Clear();
        foreach (var spare in kept) _spares.Enqueue(spare);
        AddLog($"dropped {dropped} spare(s) outside the " +
               $"selected pool; {kept.Count} left");
    }

    // Fresh selection on the running entry. On failure the old
    // serving config goes back, because selection left the test
    // config installed; staying means staying on the old exit.
    private async Task<bool> ReselectLockedAsync(
        CancellationToken ct = default, bool nextPress = false)
    {
        // The watcher partial calls without a token; its road
        // is the session, so disconnect cancelling the session
        // token cancels a watcher reselection too. Gated user
        // operations pass their operation token explicitly.
        if (ct == default) ct = _sessionCts?.Token ?? CancellationToken.None;
        var previous = _serving;
        var pool = BuildPool()
            .Where(c => previous is null || c.Candidate.Id != previous.Candidate.Id)
            .Where(c => !_poisonIds.Contains(c.Candidate.Id))
            .ToList();
        // Entry is already proven on a reselection, so no
        // maturation retests. Batches ride the wrapping cursor:
        // a small pool retests its candidates instead of
        // exhausting after one batch, and poison isolated inside
        // selection drops out of the next batch.
        var cursor = new CandidateCursor<ParsedCandidate>(
            pool, EngineConstants.BatchWidth);
        var tested = new HashSet<string>(StringComparer.Ordinal);
        var provedTotal = 0;
        // One budget whole: 48 tested, 36 seconds total, proved
        // or not. A fresh probe timeout per batch let country
        // proof and batch after batch overrun the reselection
        // bound beside a standing exit the user is waiting on.
        var deadline = DateTimeOffset.UtcNow + SelectionZeroBudget;
        // Attempts, not only distinct ids: the wrapping cursor
        // retests a small pool, so distinct count alone can
        // stand still forever. The budget bounds total probes
        // either way, and a batch never overshoots it.
        var attempts = 0;
        while (cursor.Count > 0
            && tested.Count < SelectionTestedBudget
            && attempts < SelectionTestedBudget
            && DateTimeOffset.UtcNow < deadline)
        {
            ct.ThrowIfCancellationRequested();
            var candidates = cursor.NextBatch()
                .Take(SelectionTestedBudget - attempts).ToList();
            if (candidates.Count == 0) break;
            attempts += candidates.Count;
            var remaining = deadline - DateTimeOffset.UtcNow;
            var probeTimeout = remaining < ProbeTimeout
                ? remaining : ProbeTimeout;
            if (probeTimeout < TimeSpan.FromSeconds(3)) break;
            var (outcome, testedIds, proved) =
                await RunSelectionBatchAsync(
                candidates, probeTimeout, deadline,
                ct, pool.Count, nextPress)
                .ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();
            foreach (var id in testedIds) tested.Add(id);
            provedTotal += proved;
            if (outcome == BatchOutcome.Served)
            {
                await RestartTunCoreLockedAsync(ct)
                    .ConfigureAwait(false);
                return true;
            }
            cursor.Remove(candidate =>
                _poisonIds.Contains(candidate.Candidate.Id));
            if (outcome == BatchOutcome.SystemicConfig)
                break;
            if (outcome == BatchOutcome.ChainFailed &&
                _consecutiveChainFailures >= MaxConsecutiveChainFailures)
                break;
        }
        // Cancelled means disconnect owns the chain: restoring
        // the previous exit on a cancelled token only fails and
        // then tears down into Error over the disconnect.
        ct.ThrowIfCancellationRequested();
        if (previous is not null)
        {
            _serving = previous;
            if (!await RestorePreviousLockedAsync(ct).ConfigureAwait(false))
            {
                // The chain is dead and would not restart on the
                // previous exit: staying would be a lie.
                await TeardownLockedAsync("reselect-failed")
                    .ConfigureAwait(false);
                _state.State = ConnectionState.Error;
                AddStep("Core failed");
            }
            else if (_tunUp)
            {
                await RestartTunCoreLockedAsync(ct)
                    .ConfigureAwait(false);
            }
        }
        return false;
    }

    // Put the previous exit back. A poison batch can kill the
    // pair, so a failed swap falls to a full pair restart on the
    // previous serving config with the same entry attempt; the
    // config credentials are what Aether proves upstream either
    // way.
    private async Task<bool> RestorePreviousLockedAsync(
        CancellationToken ct = default)
    {
        if (ct == default) ct = _sessionCts?.Token ?? CancellationToken.None;
        try
        {
            await ApplyServingInboundLockedAsync(ct)
                .ConfigureAwait(false);
            return true;
        }
        catch (Exception ex) when (ex is ChainStartException
            or InvalidOperationException)
        {
            AddLog($"restoring previous exit by swap failed: {ex.Message}; " +
                   "restarting the pair on it");
        }
        try
        {
            await _supervisor.StartAsync(
                ServingJsonLocked(), _aetherArguments, ct)
                .ConfigureAwait(false);
            _appliedGuestBind = _pendingGuestBind;
            _boundInterface = _egressInterface;
            _consecutiveChainFailures = 0;
            return true;
        }
        catch (Exception ex) when (ex is ChainStartException
            or InvalidOperationException)
        {
            AddLog($"restoring previous exit failed: {ex.Message}");
            return false;
        }
    }

    public Task SetCountryAsync(string code) => SetPoolAsync(code);

    public async Task SetPoolAsync(string pool)
    {
        var normalized = NormalizePool(pool);
        var operation = _operations.Register();
        var gateHeld = false;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            var changed = _settings.PoolSelection != normalized;
            _settings.PoolSelection = normalized;
            _settings.ExitCountryCode = normalized.Length == 2
                ? normalized : "";
            _saved.SetExactPick(null);
            if (changed && _state.IsConnected &&
                _saved.PinnedRaw is not null &&
                !ServingInPool(normalized))
                _saved.SetPin(null);
            SaveSettings();
            _poolStateSignature = null;
            AddStep(normalized == "SAVED" ? "Saved exits"
                : normalized.StartsWith("SUB:", StringComparison.Ordinal)
                    ? "Subscriptions"
                    : "Exit country");
            if (changed) PruneSparesOutsidePool(normalized);
            if (_state.IsConnected && changed)
            {
                // Operating from the first leg, list load
                // included: the gate alone does not stop the
                // watcher polls and stall verdict from acting
                // beside a switch that has not reselected yet.
                _operating = true;
                // A session that connected from Saved, a
                // subscription, one config or a pin never loaded
                // the mixed list. Switching to Automatic or a
                // country must load it (cache, seed, download)
                // before reselection, never reselect from an
                // empty pool and narrate staying.
                if ((normalized.Length == 0 || normalized.Length == 2)
                    && _poolLines.Count == 0
                    && _saved.PinnedRaw is null)
                {
                    AddStep("Fetching list");
                    Notify(causedByUser: true);
                    var list = await LoadListAsync(operation.Token)
                        .ConfigureAwait(false);
                    if (list is null)
                    {
                        AddStep("No list, staying");
                        // The load held the watcher off beside
                        // the standing exit; its heartbeat
                        // timestamps aged through it, so the
                        // establish sequence restarts here too.
                        _watcher?.RestartMonitoring(NowMs());
                        Notify(causedByUser: true);
                        return;
                    }
                    _poolLines = list;
                    UpdateCountryCounts(list);
                    PruneSparesOutsidePool(normalized);
                }
                if (ServingInPool(normalized))
                {
                    AddStep("Exit already in this pool, staying");
                }
                else
                {
                    if (!await ReselectLockedAsync(operation.Token)
                            .ConfigureAwait(false) &&
                        _state.IsConnected)
                        AddStep("No answering config, staying");
                    // New serving exit, fresh watcher establish
                    // sequence, exactly the Next exit road; a
                    // failed switch staying on the old exit
                    // restarts too, its timestamps aged through
                    // the reselection either way.
                    _watcher?.RestartMonitoring(NowMs());
                    Fire(ProveExitCountryAsync(
                _sessionCts?.Token ?? CancellationToken.None));
                }
            }
            Notify(causedByUser: true);
        }
        catch (OperationCanceledException)
        {
            AddLog("pool change cancelled by disconnect; the " +
                   "pool pick itself stays saved for next connect");
        }
        catch (Exception ex)
        {
            AddLog($"pool change failed: {ex.Message}");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    // Stable FNV-1a parity of the network key: the same
    // network always leads with the same carrier, different
    // networks split evenly, h2 holds no priority.
    internal static Carrier NetworkKeyParityCarrier(string? key)
    {
        var hash = 2166136261u;
        foreach (var ch in key ?? "")
        {
            hash ^= ch;
            hash *= 16777619u;
        }
        return hash % 2 == 0 ? Carrier.H2 : Carrier.H3Stun;
    }

    private static string NormalizePool(string? pool)
    {
        var value = (pool ?? "").Trim();
        if (value == "SAVED") return value;
        if ((value.StartsWith("SUB:", StringComparison.Ordinal) ||
             value.StartsWith("ONE:", StringComparison.Ordinal)) &&
            Guid.TryParse(value[4..], out _))
            return value;
        var country = value.ToUpperInvariant();
        return country.Length == 2 &&
               country.All(c => c is >= 'A' and <= 'Z')
            ? country : "";
    }

    public async Task ToggleStarAsync()
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected || _serving is null ||
                _state.ExitIp.Length == 0)
                return;
            var starred = _saved.ToggleStar(
                _serving.Raw, _serving.Name,
                _state.ExitIp, _state.ExitCountryCode);
            _poolStateSignature = null;
            AddStep(starred ? "Exit saved" : "Exit removed from saved");
            Notify(causedByUser: true);
        }
        finally { _gate.Release(); }
    }

    public async Task TogglePinAsync()
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected || _serving is null ||
                _state.ExitIp.Length == 0)
                return;
            var pinned = _saved.PinnedRaw != _serving.Raw;
            _saved.SetPin(pinned ? _serving.Raw : null);
            if (pinned) { _spares.Clear(); _spareVerifiedAtMs.Clear(); }
            _poolStateSignature = null;
            AddStep(pinned ? "Exit pinned" : "Exit unpinned");
            Notify(causedByUser: true);
        }
        finally { _gate.Release(); }
    }

    public async Task RemoveSavedAsync(string raw)
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_saved.Remove(raw)) return;
            if (_saved.Entries.Count == 0 && _settings.PoolSelection == "SAVED")
            {
                _settings.PoolSelection = "";
                SaveSettings();
            }
            _poolStateSignature = null;
            AddStep("Saved exit removed");
            Notify(causedByUser: true);
        }
        finally { _gate.Release(); }
    }

    public async Task RestoreSavedAsync(SavedExitView entry)
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_saved.IsStarred(entry.Raw))
                _saved.ToggleStar(entry.Raw, entry.Name, entry.ExitIp, entry.CountryCode);
            _poolStateSignature = null;
            AddStep("Saved exit restored");
            Notify(causedByUser: true);
        }
        finally { _gate.Release(); }
    }

    public async Task PickSavedExactAsync(string raw)
    {
        var operation = _operations.Register();
        var gateHeld = false;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            if (_state.IsConnected && _serving?.Raw == raw)
            {
                AddStep("Already on this saved exit");
                Notify(causedByUser: true);
                return;
            }
            _settings.PoolSelection = "SAVED";
            _settings.ExitCountryCode = "";
            _saved.SetExactPick(raw);
            if (_saved.PinnedRaw is not null &&
                _saved.PinnedRaw != raw)
                _saved.SetPin(null);
            SaveSettings();
            _poolStateSignature = null;
            if (_state.IsConnected)
            {
                _operating = true;
                AddStep("Finding saved exit");
                if (!await ReselectLockedAsync(operation.Token)
                        .ConfigureAwait(false) &&
                    _state.IsConnected)
                    AddStep("Saved exit not answering, staying");
                else
                    AddStep("Exit switched");
                _watcher?.RestartMonitoring(NowMs());
                Fire(ProveExitCountryAsync(
                _sessionCts?.Token ?? CancellationToken.None));
            }
            else AddStep("Saved exit picked for next connection");
            Notify(causedByUser: true);
        }
        catch (OperationCanceledException)
        {
            AddLog("exit pick cancelled by disconnect; " +
                   "teardown owns the chain now");
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    public async Task SelectSubscriptionAsync(string id)
    {
        if (!_subscriptions.Entries.Any(
                entry => entry.Id == id && !entry.IsSingle))
        {
            AddStep("Subscription not found");
            Notify(causedByUser: true);
            return;
        }
        await SetPoolAsync("SUB:" + id).ConfigureAwait(false);
        // Selecting is not a manual refresh: only a due
        // auto-update subscription refreshes here, through the
        // tunnel, and a toggled off or pasted entry never does.
        // Disconnected, the cadence waits for the next connect.
        if (_state.IsConnected && _subscriptions.IsAutoUpdateDue(id))
            Fire(RefreshSubscriptionCoreAsync(id,
                _sessionCts?.Token ?? CancellationToken.None,
                manual: false));
    }

    public async Task PickSingleConfigAsync(string id)
    {
        var entry = _subscriptions.Entries.FirstOrDefault(
            item => item.Id == id && item.IsSingle);
        if (entry is null || entry.Configs.Count == 0)
        {
            AddStep("Config not found");
            Notify(causedByUser: true);
            return;
        }
        var operation = _operations.Register();
        var gateHeld = false;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            var raw = entry.Configs[0];
            if (_state.IsConnected && _serving?.Raw == raw)
            {
                AddStep("Already on this config");
                Notify(causedByUser: true);
                return;
            }
            _settings.PoolSelection = "ONE:" + id;
            _settings.ExitCountryCode = "";
            _saved.SetExactPick(raw);
            if (_saved.PinnedRaw is not null &&
                _saved.PinnedRaw != raw)
                _saved.SetPin(null);
            SaveSettings();
            _poolStateSignature = null;
            if (_state.IsConnected)
            {
                _operating = true;
                if (!await ReselectLockedAsync(operation.Token)
                        .ConfigureAwait(false) &&
                    _state.IsConnected)
                    AddStep("Saved exit not answering, staying");
                else AddStep("Exit switched");
                _watcher?.RestartMonitoring(NowMs());
                Fire(ProveExitCountryAsync(
                _sessionCts?.Token ?? CancellationToken.None));
            }
            else AddStep("Config picked for next connection");
            Notify(causedByUser: true);
        }
        catch (OperationCanceledException)
        {
            AddLog("exit pick cancelled by disconnect; " +
                   "teardown owns the chain now");
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    // Sole pick inside an opened subscription or pasted list:
    // pool stays that subscription, exact pick narrows serving
    // to this one config only, PattNG profile-pick shape.
    public async Task PickSubscriptionConfigAsync(string id, string raw)
    {
        var entry = _subscriptions.Entries.FirstOrDefault(
            item => item.Id == id && !item.IsSingle &&
                    item.Configs.Contains(raw));
        if (entry is null)
        {
            AddStep("Config not found");
            Notify(causedByUser: true);
            return;
        }
        var operation = _operations.Register();
        var gateHeld = false;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            if (_state.IsConnected && _serving?.Raw == raw &&
                _settings.PoolSelection == "SUB:" + id)
            {
                AddStep("Already on this config");
                Notify(causedByUser: true);
                return;
            }
            _settings.PoolSelection = "SUB:" + id;
            _settings.ExitCountryCode = "";
            _saved.SetExactPick(raw);
            if (_saved.PinnedRaw is not null && _saved.PinnedRaw != raw)
                _saved.SetPin(null);
            SaveSettings();
            _poolStateSignature = null;
            if (_state.IsConnected)
            {
                _operating = true;
                if (!await ReselectLockedAsync(operation.Token)
                        .ConfigureAwait(false) && _state.IsConnected)
                    AddStep("Saved exit not answering, staying");
                else AddStep("Exit switched");
                _watcher?.RestartMonitoring(NowMs());
                Fire(ProveExitCountryAsync(
                    _sessionCts?.Token ?? CancellationToken.None));
            }
            else AddStep("Config picked for next connection");
            Notify(causedByUser: true);
        }
        catch (OperationCanceledException)
        {
            AddLog("exit pick cancelled by disconnect; teardown owns the chain now");
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    // True when at least one entry landed or refreshed, so the
    // add sheet can close on success and stay open on failure
    // without guessing from published counts.
    public async Task<bool> AddSubscriptionInputAsync(string input)
    {
        var text = (input ?? "").Trim();
        if (text.Length == 0)
        {
            AddStep("Paste a config or subscription link first");
            Notify(causedByUser: true);
            return false;
        }
        var urls = text.Split(new[] { '\r', '\n' },
                StringSplitOptions.RemoveEmptyEntries |
                StringSplitOptions.TrimEntries)
            .Where(SubscriptionsStore.IsValidSubscriptionUrl)
            .Take(20).ToList();
        var added = 0;
        if (urls.Count > 0 &&
            urls.Count == text.Split(new[] { '\r', '\n' },
                StringSplitOptions.RemoveEmptyEntries |
                StringSplitOptions.TrimEntries).Length)
        {
            foreach (var url in urls)
            {
                var road = _state.IsConnected
                    ? SubscriptionRoad.Tunnel
                    : SubscriptionRoad.DirectWhenEngineOff;
                var entry = await _subscriptions.AddSubscriptionAsync(
                    url, _subscriptionFetcher, road)
                    .ConfigureAwait(false);
                if (entry is not null) added++;
            }
        }
        else if (_subscriptions.AddManual(text) is not null)
        {
            added = 1;
        }
        _poolStateSignature = null;
        AddStep(added > 0 ? "Subscriptions" : "Subscription has no configs");
        Notify(causedByUser: true);
        return added > 0;
    }

    public async Task RemoveSubscriptionAsync(string id)
    {
        var entry = _subscriptions.Entries.FirstOrDefault(
            item => item.Id == id);
        if (entry is null || !_subscriptions.Remove(id)) return;
        if (entry.Configs.Any(raw => raw == _saved.ExactPickRaw))
            _saved.SetExactPick(null);
        _poolStateSignature = null;
        AddStep(entry.IsSingle ? "Removed config" : "Removed subscription");
        if (_settings.PoolSelection == "SUB:" + id ||
            _settings.PoolSelection == "ONE:" + id)
            await SetPoolAsync("").ConfigureAwait(false);
        else
            Notify(causedByUser: true);
    }

    // The row refresh button: an explicit user road. Connected
    // it rides the serving SOCKS like every tunnel fetch;
    // disconnected it goes direct, the same explicit road adding
    // a subscription takes while the engine is off, with the
    // fetcher re-proving the engine phase before every hop.
    // While a connect stands between the two, neither road is
    // honest yet and the button disables in the sheet.
    public Task RefreshSubscriptionAsync(
        string id, CancellationToken ct = default) =>
        RefreshSubscriptionCoreAsync(id, ct, manual: true);

    // The row auto-update switch. Persisted in the store at
    // once; a failed save narrates and the rerendered switch
    // falls back to the stored value, never a lying toggle.
    public void SetSubscriptionAutoUpdate(string id, bool autoUpdate)
    {
        var ok = _subscriptions.SetAutoUpdate(id, autoUpdate);
        _state.SubscriptionRowsVersion++;
        if (!ok) AddStep("Auto update could not be saved");
        Notify(causedByUser: true);
    }

    // One refresh road for the button and the cadence. Manual
    // narrates its result; auto stays quiet in the steps, logs
    // its verdict by masked host and rerenders the list, so a
    // queue of due subscriptions never spams the narration.
    // Either way a failed or empty fetch keeps the old cache
    // whole, and the store refuses a second fetch of the same
    // subscription while one stands.
    private async Task<bool> RefreshSubscriptionCoreAsync(
        string id, CancellationToken ct, bool manual)
    {
        var entry = _subscriptions.Entries.FirstOrDefault(
            item => item.Id == id);
        if (entry is null || !entry.IsUrlSubscription)
        {
            if (manual)
            {
                AddStep(entry is null
                    ? "Subscription not found"
                    : "That subscription has no link to update");
                Notify(causedByUser: true);
            }
            return false;
        }
        SubscriptionRoad road;
        if (_state.IsConnected)
            road = SubscriptionRoad.Tunnel;
        else if (manual && !_state.IsBusy)
            road = SubscriptionRoad.DirectWhenEngineOff;
        else
        {
            // Auto never goes direct, and a manual tap during a
            // connect waits for a road that exists.
            if (manual)
            {
                AddStep("Connect first, then check again.");
                Notify(causedByUser: true);
            }
            return false;
        }
        lock (_refreshingGate)
        {
            if (!_refreshingSubscriptions.Add(id))
                return false;
        }
        _state.SubscriptionRowsVersion++;
        if (manual) AddStep("Updating subscription...");
        Notify(causedByUser: manual);
        var ok = false;
        var cancelled = false;
        try
        {
            ok = await _subscriptions.RefreshAsync(
                id, _subscriptionFetcher, road, ct)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            cancelled = true;
            AddLog("subscription refresh cancelled with the session");
        }
        finally
        {
            lock (_refreshingGate) _refreshingSubscriptions.Remove(id);
            _state.SubscriptionRowsVersion++;
        }
        if (cancelled) return false;
        if (manual)
        {
            // Android verdict shape: name and count after the
            // update, or the kept cache count after a failure.
            var after = _subscriptions.Entries.FirstOrDefault(
                item => item.Id == id) ?? entry;
            AddStep(ok
                ? $"Subscription updated: {after.Name} " +
                  $"({after.Configs.Count} configs)"
                : $"Update failed, cache kept: {after.Name} " +
                  $"({after.Configs.Count} configs)");
        }
        else
            AddLog("subscription auto-update " +
                   (ok ? "updated: " : "kept cache: ") +
                   SubscriptionsStore.MaskedDetail(entry));
        Notify(causedByUser: manual);
        return ok;
    }

    // LAN toggle from the panel. Persisted always; applied to the
    // live inbound at once when connected, on next connect
    // otherwise. A failed live apply reverts the toggle honestly.
    public async Task SetLanAsync(bool on, bool authenticated)
    {
        var operation = _operations.Register();
        var gateHeld = false;
        var previousOn = _settings.LanOn;
        var previousAuth = _settings.LanAuthenticated;
        try
        {
            await _gate.WaitAsync(operation.Token).ConfigureAwait(false);
            gateHeld = true;
            _settings.LanOn = on;
            _settings.LanAuthenticated = authenticated;
            EnsureLanCredentials();
            SaveSettings();
            // A fresh toggle is a fresh chance: a bind that
            // failed earlier re-probes instead of staying
            // suppressed under the user's explicit action.
            if (on)
            {
                _guestProbeFailedKey = null;
                _guestFailureNarrated = false;
            }
            else
            {
                // Sharing off stands down whole: no pending
                // guest key or armed bind check survives to
                // spend watcher polls, and none can resurrect
                // a guest move when sharing turns back on. The
                // next enable resolves its snapshot fresh.
                _pendingGuestKey = null;
                _pendingGuestSinceMs = 0;
                _guestBindCheckPending = false;
            }
            var snapshot = on ? ResolveGuestSnapshot() : null;
            RestoreLanToState(snapshot);
            if (on)
                await EnsureLanFirewallLockedAsync(
                    userAction: true, operation.Token, snapshot)
                    .ConfigureAwait(false);
            if (_state.IsConnected)
            {
                _operating = true;
                // Kill switch order: turning sharing on opens
                // the narrowed WFP guest permit before the guest
                // inbound rises, and a permit failure reverts
                // the toggle instead of showing a share address
                // guests cannot reach. Turning off removes the
                // inbound first; a stale permit then opens a
                // port nothing listens on, narrated, never a
                // reason to resurrect sharing.
                if (on && _state.KillSwitchUp &&
                    !await ReinstallKillSwitchLockedAsync(
                        operation.Token, snapshot,
                        snapshotExplicit: true)
                        .ConfigureAwait(false))
                {
                    throw new InvalidOperationException(
                        "kill switch refused the LAN guest road");
                }
                await ApplyServingInboundLockedAsync(
                        operation.Token, snapshot,
                        snapshotExplicit: true)
                    .ConfigureAwait(false);
                if (!on && _state.KillSwitchUp &&
                    !await ReinstallKillSwitchLockedAsync(
                        operation.Token).ConfigureAwait(false))
                {
                    AddLog("LAN off, stale guest permit remains " +
                        "until the next filter install; nothing " +
                        "listens on the guest road");
                }
                AddStep(on ? "Share proxy" : "Sharing is off");
                if (on && !authenticated)
                {
                    // Android posture narration, existing string:
                    // an open LAN proxy is said out loud, never
                    // silent.
                    AddStep(
                        "Local network proxy open without authentication");
                    AddLog("local network proxy sharing on " +
                        "without authentication, anyone on the " +
                        "local network can use it");
                }
            }
            Notify(causedByUser: true);
        }
        catch (OperationCanceledException)
        {
            // Disconnect won mid-apply: teardown stops the chain
            // the inbound swap was rebuilding, and the saved LAN
            // choice stands for the next connect. Reverting it
            // here would fight the user's own toggle.
            AddLog("LAN change cancelled by disconnect");
        }
        catch (Exception ex)
        {
            _settings.LanOn = previousOn;
            _settings.LanAuthenticated = previousAuth;
            SaveSettings();
            RestoreLanToState();
            // Filters follow the reverted road too: a guest
            // permit installed for a toggle that then failed
            // must not outlive the revert. Best effort under
            // the gate; failure is logged inside and the stale
            // permit opens a road nothing listens on.
            if (_state.KillSwitchUp)
            {
                try
                {
                    await ReinstallKillSwitchLockedAsync(
                        CancellationToken.None).ConfigureAwait(false);
                }
                catch (Exception reinstallEx)
                {
                    AddLog("LAN revert filter reinstall failed: " +
                        reinstallEx.Message);
                }
            }
            AddLog($"LAN change failed, reverted: {ex.Message}");
            AddStep("Connect failed");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            if (gateHeld) _gate.Release();
            _operations.Unregister(operation);
            RecheckPendingCoreDeath();
        }
    }

    public async Task RestoreProxyOnRulingAsync()
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            var outcome = _systemProxy.RestoreOnUserRuling();
            _state.ProxyRecoveryPending = !outcome.Ok;
            AddStep(outcome.Ok
                ? "Previous system proxy restored"
                : "Previous system proxy could not be restored");
            AddLog($"proxy ruling restore ok={outcome.Ok} leg={outcome.Leg}");
            Notify(causedByUser: true);
        }
        finally { _gate.Release(); }
    }

    // ---- disconnect and teardown ---------------------------------

    public async Task DisconnectAsync(bool causedByUser)
    {
        // Cancel first, gate second: the operation holding or
        // waiting for the gate (connect, next exit, reselect,
        // mode change in its UAC prompt, LAN apply) aborts at
        // its next await instead of Disconnect queueing behind
        // a minute of probing. The session token cancels the
        // watcher roads and the post-connect fan-out with it.
        // Teardown below registers nothing and runs on
        // CancellationToken.None roads, so this cancel can
        // never cancel the cleanup itself.
        _operations.CancelAll();
        SafeCancel(_connectCts);
        SafeCancel(_sessionCts);
        // Bounded quit: an operation ignoring cancellation must
        // not hang shutdown forever with proxy and filters
        // standing. Past the bound, crash-equivalent dispose
        // leaves recovery records and markers for launch roads.
        if (!await _gate.WaitAsync(TimeSpan.FromSeconds(20))
                .ConfigureAwait(false))
        {
            // Never dispose live machinery under the operation
            // still holding the gate: that bricks the session
            // while proxy, filters or cores may stand. The
            // teardown queues behind the gate and runs whole
            // when it frees; state stays honest until then.
            AddLog("disconnect gate wait timed out; teardown " +
                   "queued behind the running operation");
            // A fresh connect must not win the gate ahead of
            // this teardown and then be torn down by it, or
            // connect over machinery the teardown still owns.
            _queuedTeardownPending = true;
            _ = Task.Run(async () =>
            {
                await _gate.WaitAsync().ConfigureAwait(false);
                try
                {
                    _operating = true;
                    await TeardownLockedAsync("user")
                        .ConfigureAwait(false);
                    _state.State = ConnectionState.Disconnected;
            Connections.EndSession();
        _state.TunDegraded = false;
                    _state.DownloadBps = 0;
                    _state.UploadBps = 0;
                    AddStep("Disconnected");
                    Notify(causedByUser);
                }
                catch (Exception ex)
                {
                    AddLog($"queued teardown failed: {ex.Message}");
                }
                finally
                {
                    _operating = false;
                    _queuedTeardownPending = false;
                    _gate.Release();
                }
            });
            return;
        }
        try
        {
            if (_state.State == ConnectionState.Disconnected)
            {
                // Disconnect is also the sweep road for filters a
                // crashed session stranded, even with no live
                // connection to tear down.
                if (_strandedKillSwitch)
                {
                    _operating = true;
                    await SweepStrandedLockedAsync(CancellationToken.None)
                        .ConfigureAwait(false);
                    Notify(causedByUser);
                }
                return;
            }
            _operating = true;
            await TeardownLockedAsync("user").ConfigureAwait(false);
            _state.State = ConnectionState.Disconnected;
            Connections.EndSession();
        _state.TunDegraded = false;
            _state.DownloadBps = 0;
            _state.UploadBps = 0;
            AddStep("Disconnected");
            Notify(causedByUser);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    // Teardown order, fail closed throughout: session roads
    // cancel, the TUN core stops, the chain stops, the
    // system proxy restores, and only then do kill-switch filters
    // fall. Filters never drop before the chain stop, so no
    // window exists where direct traffic is unblocked while a
    // half-torn chain still stands; the helper removal road
    // itself refuses while its TUN core runs. Every leg here
    // is CancellationToken.None: teardown is never cancelled
    // by the operation cancel that summoned it.
    private async Task TeardownLockedAsync(string initiator)
    {
        Connections.StopRecorder();
        // Every leg isolated: one failing leg never skips
        // the rest. Order is fail-closed: session roads
        // cancel, TUN core stops, chain stops, only then
        // the system proxy restores (restoring it while the
        // chain still stood opened a direct window for
        // proxy-aware apps with TUN already down), and
        // kill-switch filters fall last.
        try { _sessionCts?.Cancel(); }
        catch (Exception ex) { AddLog($"session cancel failed: {ex.Message}"); }
        try { _sessionCts?.Dispose(); }
        catch (Exception ex) { AddLog($"session dispose failed: {ex.Message}"); }
        _sessionCts = null;
        _pendingListRefresh = false;
        if (_tunUp || _helper is not null)
        {
            try
            {
                await StopTunCoreOnlyLockedAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                AddLog($"TUN core stop failed: {ex.Message}");
            }
        }
        try
        {
            await _supervisor.StopAsync(initiator).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            AddLog($"chain stop failed: {ex.Message}");
        }
        try
        {
            RestoreSystemProxyLocked(restoreEnvironment: true);
        }
        catch (Exception ex)
        {
            _state.ProxyRecoveryPending = true;
            AddLog($"system proxy restore failed: {ex.Message}");
        }
        if (_helper is not null)
        {
            try
            {
                await StopHelperLockedAsync(removeKillSwitch: true)
                    .ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                AddLog($"helper stop failed: {ex.Message}");
            }
        }
        // Filters still stranded after the helper road (removal
        // failed, or they predated this session and TUN was never
        // picked): the elevated sweep is the disconnect road.
        if (_strandedKillSwitch && _helper is null &&
            initiator is "user" or "quit")
        {
            try
            {
                await SweepStrandedLockedAsync(CancellationToken.None)
                    .ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                AddLog($"stranded sweep failed: {ex.Message}");
            }
        }
        try { _statsClient?.Dispose(); }
        catch (Exception ex) { AddLog($"stats dispose failed: {ex.Message}"); }
        _statsClient = null;
        try { _tunStatsClient?.Dispose(); }
        catch (Exception ex) { AddLog($"TUN stats dispose failed: {ex.Message}"); }
        _tunStatsClient = null;
        _serving = null;
        try { ClearWatcherState(); }
        catch (Exception ex) { AddLog($"watcher clear failed: {ex.Message}"); }
        try { ClearExitFacts(); }
        catch (Exception ex) { AddLog($"exit facts clear failed: {ex.Message}"); }
        _credentials = null;
        _spares.Clear();
        _spareVerifiedAtMs.Clear();
        _spareProvenCountry.Clear();
        _egressInterface = null;
        _boundInterface = null;
        _appliedGuestBind = null;
        _pendingGuestBind = null;
    }

    // Stop only the helper TUN core, keeping the helper session
    // and its kill-switch filters standing. Teardown uses this
    // so filters fall last, after the chain stop; mode changes
    // use StopTunLockedAsync, where the replacement road
    // already covers traffic before filters drop.
    private async Task StopTunCoreOnlyLockedAsync()
    {
        if (_helper is not null)
        {
            try
            {
                await _helper.SendAsync(new HelperRequest(HelperOp.StopTunCore))
                    .ConfigureAwait(false);
            }
            catch (Exception ex) { AddLog($"TUN core stop failed: {ex.Message}"); }
        }
        _tunUp = false;
        DeleteTunConfigFile();
    }

    // Core death is never dropped. While an operation holds
    // the gate (a reselection restarting the pair, a mode
    // change swapping configs) the event queues and is
    // rechecked when the operation ends: still connected with
    // a dead supervisor tears down, a supervisor the operation
    // brought back to Running drops the queued event, and a
    // session already disconnected or in error drops it too.
    // The queue holds one event, first wins, and the handler
    // takes it under the lock, so no road tears down twice
    // for one death.
    private void OnCoreDied(string layer, int exitCode)
    {
        if (_state.State == ConnectionState.Disconnected) return;
        lock (_coreDeathLock)
            _pendingCoreDeath ??= (layer, exitCode);
        if (!_operating)
            Fire(HandlePendingCoreDeathAsync());
    }

    // Called at the end of every gated operation in this file
    // and on the session tick, which covers watcher operations
    // in the other partial within a second of their end.
    private void RecheckPendingCoreDeath()
    {
        bool pending;
        lock (_coreDeathLock) pending = _pendingCoreDeath is not null;
        if (pending && !_operating)
            Fire(HandlePendingCoreDeathAsync());
    }

    private async Task HandlePendingCoreDeathAsync()
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            (string Layer, int ExitCode)? death;
            lock (_coreDeathLock)
            {
                death = _pendingCoreDeath;
                _pendingCoreDeath = null;
            }
            if (death is null) return;
            if (!CoreDeathStillFatal(
                    _state.IsConnected, _supervisor.State))
            {
                AddLog($"core died layer={death.Value.Layer} " +
                       $"exitCode={death.Value.ExitCode} during an " +
                       "operation; recheck finds the session " +
                       $"{_state.State} and the supervisor " +
                       $"{_supervisor.State}, no teardown owed");
                return;
            }
            _operating = true;
            AddLog($"core died layer={death.Value.Layer} " +
                   $"exitCode={death.Value.ExitCode}");
            if (CoreDeathRecoveryAllowed(_coreDeathRecoveries))
            {
                _coreDeathRecoveries++;
                AddStep("Core failed, reconnecting");
                await RecoverEntryLockedAsync(
                        _sessionCts?.Token ?? CancellationToken.None)
                    .ConfigureAwait(false);
                return;
            }
            AddStep("Core failed");
            await TeardownLockedAsync($"core-died:{death.Value.Layer}")
                .ConfigureAwait(false);
            _state.State = ConnectionState.Error;
            Notify(causedByUser: false);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    // ---- traffic and heartbeat -----------------------------------

    private void StartSessionLoop()
    {
        var previous = _sessionCts;
        previous?.Cancel();
        _sessionCts = new CancellationTokenSource();
        // Old loop exits on its cancelled token within a tick;
        // dispose its source once that exit is assured by the
        // delay below, never while it may still register.
        if (previous is not null)
            _ = Task.Delay(TimeSpan.FromSeconds(5))
                .ContinueWith(_ => previous.Dispose(),
                    TaskScheduler.Default);
        _nextSubscriptionSweepUtc = DateTimeOffset.UtcNow
            .AddMinutes(SubscriptionSweepMinutes);
        _lastDownTotal = 0;
        _lastUpTotal = 0;
        _lastSampleAt = DateTime.UtcNow;
        // Fresh watcher per session, Mullvad establish sequence from
        // the incident count it carries; ghost and dead memory keep
        // their own roads in the watcher partial.
        _watcher = new WatcherSession(NowMs());
        _lastVerdictWasEntry = null;
        _lastGatewaySeen = _supervisor.CurrentGatewayEndpoint;
        Fire(SessionLoopAsync(_sessionCts.Token));
    }

    // One-second watcher tick (Mullvad connectivity interval).
    // Traffic sampling, TUN and helper death poll ride every third
    // tick inside WatcherTickAsync; the heartbeat probe runs only
    // when the evaluation asks and received flow is stale, never
    // beside fresh RX.
    private async Task SessionLoopAsync(CancellationToken ct)
    {
        var tick = 0;
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(
                    TimeSpan.FromMilliseconds(
                        Watcher.ConnectivityCheckIntervalMs), ct)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) { return; }
            if (!_state.IsConnected) continue;
            if (_operating)
            {
                // An operation owns probing and switching, never
                // the counters: traffic sampling and RX proof
                // keep running so the UI stays live and the
                // pending winner can commit on bytes the
                // operation itself carries. Helper and network
                // polls stay out: the operation may own the
                // helper pipe and the network identity.
                tick++;
                if (tick % 3 == 0)
                {
                    try
                    {
                        _lastTrafficTotals =
                            await SampleTrafficAsync(ct)
                                .ConfigureAwait(false);
                        NoteRxProof();
                    }
                    catch (OperationCanceledException) { return; }
                    catch (Exception ex)
                    {
                        _log.Incident("watcher",
                            ("problem", "operating-sample-threw"),
                            ("error", ex.GetType().Name));
                    }
                    Notify(causedByUser: true);
                }
                continue;
            }
            // Fresh spares only before the watcher can switch,
            // and a core death queued behind a watcher
            // operation gets its recheck here.
            tick++;
            try
            {
                PruneExpiredSpares();
                RecheckPendingCoreDeath();
                await WatcherTickAsync(tick, ct).ConfigureAwait(false);
                // Half-hourly subscription sweep, fired beside
                // the tick, never inside it: the queue staggers
                // its own fetches and the watcher keeps its
                // one-second road. An operation standing defers
                // it to a later tick through the operating
                // branch above.
                if (SubscriptionSweepDue(DateTimeOffset.UtcNow,
                        _nextSubscriptionSweepUtc,
                        _state.IsConnected,
                        Volatile.Read(ref _subscriptionSweepRunning) == 1))
                    Fire(RefreshDueSubscriptionsAsync(ct,
                        delayBeforeFirst: false));
            }
            catch (OperationCanceledException) { return; }
            catch (Exception ex)
            {
                // A throwing tick is logged and monitoring restarts
                // fresh; the watcher itself never dies on it.
                _log.Incident("watcher",
                    ("problem", "tick-threw"),
                    ("error", ex.GetType().Name));
                _watcher?.RestartMonitoring(NowMs());
            }
            try { Notify(causedByUser: true); }
            catch (Exception ex)
            {
                _log.Incident("watcher",
                    ("problem", "notify-threw"),
                    ("error", ex.GetType().Name));
            }
        }
    }

    private async Task<(long Down, long Up)?> SampleTrafficAsync(CancellationToken ct)
    {
        if (Interlocked.Exchange(ref _sampling, 1) == 1)
        {
            // A sample is already composing; the standing
            // session totals are the honest last value.
            return (_state.SessionDownBytes, _state.SessionUpBytes);
        }
        try
        {
            return await SampleTrafficOnceAsync(ct)
                .ConfigureAwait(false);
        }
        finally
        {
            Interlocked.Exchange(ref _sampling, 0);
        }
    }

    private async Task<(long Down, long Up)?> SampleTrafficOnceAsync(CancellationToken ct)
    {
        // Both cores in parallel: sequential queries stacked
        // two three-second deadlines into one sample and the
        // watcher tick drifted behind a hung core. The two
        // clients are independent connections, so the sample
        // costs one deadline at worst.
        // Guest traffic counts too: LAN-only flow must move
        // session bytes, suspend heartbeat probing beside it,
        // and earn the learned winner RX proof.
        var servingQuery = QueryStatsAsync(_apiPort,
            _appliedGuestBind is not null || _settings.LanOn
                ? new[]
                {
                    InboundConfig.StatsInboundTag,
                    RoutingRules.LanGuestInboundTag,
                }
                : new[] { InboundConfig.StatsInboundTag }, ct);
        var tunQuery = _tunUp
            ? QueryStatsAsync(_tunApiPort,
                new[] { TunInbound.TunTag }, ct)
            : null;
        var totals = await servingQuery.ConfigureAwait(false);
        if (tunQuery is not null)
        {
            var tun = await tunQuery.ConfigureAwait(false);
            // Partial composition manufactures bytes: a missing
            // core reads as a reset and re-adds the survivor.
            // Every expected core answers or the sample is null.
            if (tun is null || totals is null) return null;
            totals = (totals.Value.Down + tun.Value.Down,
                      totals.Value.Up + tun.Value.Up);
        }
        if (totals is null) return null;
        var now = DateTime.UtcNow;
        var seconds = Math.Max(0.1, (now - _lastSampleAt).TotalSeconds);
        var downDelta = Math.Max(0, totals.Value.Down - _lastDownTotal);
        var upDelta = Math.Max(0, totals.Value.Up - _lastUpTotal);
        // Counter reset on core swap reads as a smaller total; the
        // delta clamp keeps session bytes monotonic and honest.
        // Reset reads zero delta this tick, never the whole
        // smaller total re-added as fresh received bytes.
        if (totals.Value.Down < _lastDownTotal) downDelta = 0;
        if (totals.Value.Up < _lastUpTotal) upDelta = 0;
        _state.SessionDownBytes += downDelta;
        _state.SessionUpBytes += upDelta;
        _state.DownloadBps = downDelta * 8.0 / seconds;
        _state.UploadBps = upDelta * 8.0 / seconds;
        _lastDownTotal = totals.Value.Down;
        _lastUpTotal = totals.Value.Up;
        _lastSampleAt = now;
        // Session-monotonic totals for the watcher counters: a core
        // swap reset must not read as negative flow.
        return (_state.SessionDownBytes, _state.SessionUpBytes);
    }

    private async Task<(long Down, long Up)?> QueryStatsAsync(
        int apiPort, string[] tags, CancellationToken ct)
    {
        if (apiPort <= 0) return null;
        // One persistent gRPC stats connection per api port,
        // recreated only when the port changes; the old road
        // spawned xray api statsquery every tick.
        var isTun = apiPort == _tunApiPort && _tunUp;
        var client = isTun ? _tunStatsClient : _statsClient;
        if (client is null || client.ApiPort != apiPort)
        {
            client?.Dispose();
            client = new XrayStatsClient(apiPort);
            if (isTun) _tunStatsClient = client;
            else _statsClient = client;
        }
        return await client.QueryInboundTotalsAsync(tags, ct)
            .ConfigureAwait(false);
    }

    // ---- update check --------------------------------------------

    private readonly SemaphoreSlim _updateGate = new(1, 1);

    // One check at a time, manual and launch alike, Android's
    // single checking flag. Road discipline (UpdateCheck.RoadFor):
    // connected rides the tunnel SOCKS, a connecting or jammed
    // engine refuses instead of leaking beside the entry, and
    // only a settled disconnected app checks direct, the one
    // road whose transport failure may write network-off memory.
    // The road is held for the whole flight: if the state leaves
    // it mid-check (connect pressed during a direct check,
    // disconnect during a tunnel check) the check is cancelled
    // and reads Refused, never a direct answer gathered beside
    // a tunnel and never network-off memory for a road the user
    // themselves interrupted. The launch road arms its one
    // connected retry off that Refused.
    public async Task<UpdateResult> CheckUpdateAsync(
        CancellationToken ct = default)
    {
        if (!await _updateGate.WaitAsync(0, ct).ConfigureAwait(false))
            return new UpdateResult(UpdateVerdict.Failed, null,
                UpdateCheck.CurrentVersion(), "update check already running",
                UpdateFailure.Refused);
        try
        {
            var road = UpdateCheck.RoadFor(_state.State);
            if (road == UpdateRoad.Refused)
                return new UpdateResult(UpdateVerdict.Failed, null,
                    UpdateCheck.CurrentVersion(),
                    "tunnel not ready for update check",
                    UpdateFailure.Refused);
            using var roadLeft = new CancellationTokenSource();
            void OnStateChanged(bool _)
            {
                if (UpdateCheck.RoadFor(_state.State) == road)
                    return;
                // A notify already in flight can land after the
                // check finished and the source is disposed;
                // cancelling then is a no-op, never a throw into
                // whoever raised the state change.
                try { roadLeft.Cancel(); }
                catch (ObjectDisposedException) { }
            }
            StateChanged += OnStateChanged;
            try
            {
                // The state may have moved between the road read
                // and the subscription; re-prove before dialing.
                OnStateChanged(false);
                using var linked = CancellationTokenSource
                    .CreateLinkedTokenSource(ct, roadLeft.Token);
                var result = await UpdateCheck.CheckAsync(
                        road == UpdateRoad.Tunnel
                            ? _state.SocksPort : null,
                        UpdateCheck.DeadlineFor(road), linked.Token)
                    .ConfigureAwait(false);
                // A result that landed in the same instant the
                // road was left is still a road-left check: the
                // answer was gathered while the state was moving.
                return roadLeft.IsCancellationRequested &&
                       !ct.IsCancellationRequested
                    ? RoadLeftResult()
                    : result;
            }
            catch (OperationCanceledException)
                when (roadLeft.IsCancellationRequested &&
                      !ct.IsCancellationRequested)
            {
                return RoadLeftResult();
            }
            finally { StateChanged -= OnStateChanged; }

            static UpdateResult RoadLeftResult() => new(
                UpdateVerdict.Failed, null,
                UpdateCheck.CurrentVersion(),
                "connection state changed during update check",
                UpdateFailure.Refused);
        }
        finally { _updateGate.Release(); }
    }

    // Subscription fetch road, Android discipline adapted:
    // manual redirects, HTTPS never downgrades, embedded auth
    // stays same-origin, direct road refuses private resolution
    // and re-asks engine phase before every hop, tunnel road
    // rides serving SOCKS and refuses when no tunnel stands.
    private sealed class SubscriptionFetcher(AppController owner)
        : ISubscriptionFetcher
    {
        public async Task<SubscriptionFetchResult?> FetchAsync(
            string url, SubscriptionRoad road, CancellationToken ct)
        {
            // PinnedFetcher carries the Android discipline: DNS
            // answer pinned on the direct road (no rebinding),
            // user-entered LAN stands, public redirect into
            // private refused, HTTPS never downgrades, embedded
            // auth same-origin only, one 15s whole-road deadline,
            // 16 MiB decoded cap. BeforeHop re-proves the road
            // before resolving and before dialing every hop.
            var result = await PinnedFetcher.FetchAsync(url,
                new PinnedFetchOptions
                {
                    Timeout = TimeSpan.FromSeconds(15),
                    MaxBodyBytes = 16L * 1024 * 1024,
                    UserAgent = "v2rayNG/WayOut",
                    SocksPort = road == SubscriptionRoad.Tunnel
                        ? owner._state.SocksPort
                        : null,
                    BeforeHop = (_, _) => Task.FromResult(
                        road == SubscriptionRoad.Tunnel
                            ? owner._state.IsConnected
                            : !owner._state.IsConnected &&
                              !owner._state.IsBusy),
                }, ct).ConfigureAwait(false);
            return result is null
                ? null
                : new SubscriptionFetchResult(
                    result.BodyText, result.Headers);
        }
    }

    public void MarkWelcomeSeen() => _announcements.MarkWelcomeSeen();

    /// <summary>The announcement a launch offers before
    /// connecting, from the persisted queue with the bundled
    /// donation entry merged in: no fetch, never direct, and
    /// the connection count is the one previous sessions
    /// recorded, so the donation entry gated at ten proven
    /// connections stands before the power on the first
    /// launch of an updated install whose counter already
    /// stands at the gate, even when no fetch has brought
    /// the entry down yet, not after an eleventh connect it
    /// was meant to precede. A persisted entry with the same
    /// id overrides the bundled copy. Null when nothing
    /// stands eligible.</summary>
    public Announcement? LaunchAnnouncement() =>
        _announcements.NextEligible(
            L10n.Language, UpdateCheck.CurrentVersion(),
            DateTimeOffset.UtcNow);

    public void DismissAnnouncement(string id)
    {
        _announcements.Dismiss(id);
        Fire(Task.Run(async () =>
        {
            await Task.Delay(550).ConfigureAwait(false);
            await CheckAnnouncementsAsync(fetch: false)
                .ConfigureAwait(false);
        }));
    }

    private async Task CheckAnnouncementsAsync(
        bool fetch = true, CancellationToken ct = default)
    {
        if (!_state.IsConnected || ct.IsCancellationRequested) return;
        if (fetch)
        {
            // The store hands its own token to the fetcher; link
            // the session token in so disconnect stops the fetch
            // instead of it riding a dying SOCKS to its bound.
            // Session token goes to the store itself: disconnect
            // cancellation stamps no throttle, Android rule.
            var result = await _announcements.FetchIfDueAsync(
                token => FetchAnnouncementBodyAsync(token),
                DateTimeOffset.UtcNow, ct)
                .ConfigureAwait(false);
            if (result == AnnouncementFetchResult.Failed) return;
        }
        var next = _announcements.NextEligible(
            L10n.Language, UpdateCheck.CurrentVersion(),
            DateTimeOffset.UtcNow);
        if (next is not null && _state.IsConnected)
            AnnouncementAvailable?.Invoke(next);
    }

    private async Task<string?> FetchAnnouncementBodyAsync(
        CancellationToken ct)
    {
        // Serving SOCKS only, never direct. The store owns
        // throttle, retry, parse caps and dismissal.
        using var deadline = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        deadline.CancelAfter(TimeSpan.FromSeconds(15));
        using var handler = new HttpClientHandler
        {
            Proxy = new WebProxy(
                $"socks5://127.0.0.1:{_state.SocksPort}"),
            UseProxy = true,
            AllowAutoRedirect = false,
        };
        using var client = new HttpClient(handler)
            { Timeout = Timeout.InfiniteTimeSpan };
        using var request = new HttpRequestMessage(
            HttpMethod.Get, Announcements.Url);
        request.Headers.UserAgent.ParseAdd("WayOut-Windows");
        using var response = await client.SendAsync(request,
            HttpCompletionOption.ResponseHeadersRead, deadline.Token)
            .ConfigureAwait(false);
        if (!response.IsSuccessStatusCode) return null;
        await using var stream = await response.Content
            .ReadAsStreamAsync(deadline.Token).ConfigureAwait(false);
        using var memory = new MemoryStream();
        var buffer = new byte[16 * 1024];
        int read;
        while ((read = await stream.ReadAsync(
                   buffer, deadline.Token).ConfigureAwait(false)) > 0)
        {
            memory.Write(buffer, 0, read);
            // Oversize reads as Refused in the store, queue
            // still offered, never Failed with queue suppressed.
            if (memory.Length > 1024 * 1024)
                return null;
        }
        return System.Text.Encoding.UTF8.GetString(memory.ToArray());
    }

    // The split selection that can actually match: a bare
    // process name always can, a path entry only while the file
    // stands. A stale path is skipped and logged once per
    // config build, Android stale-package road; it stays in
    // settings so the picker can still unpick it.
    private List<string> EffectiveSplitProcesses()
    {
        var effective = new List<string>();
        var stale = 0;
        foreach (var entry in _settings.SplitProcesses)
        {
            var isPath = entry.Contains('\\') || entry.Contains('/');
            if (isPath && !File.Exists(entry))
            {
                stale++;
                continue;
            }
            effective.Add(entry);
        }
        if (stale > 0)
            AddLog($"split tunneling: {stale} selected app " +
                   "path(s) not found, skipped");
        return effective;
    }

    private RoutingOptions RoutingOptionsLocked(
        bool tunConfig, bool guestPresent = false)
    {
        var preset = _settings.RoutingEnabled
            ? RoutingPresetMode.Iran
            : _settings.BypassLan && !_settings.KillSwitch
                ? RoutingPresetMode.PrivateOnly
                : RoutingPresetMode.Off;
        var required = preset switch
        {
            RoutingPresetMode.Iran => GeoData.FileNames,
            RoutingPresetMode.PrivateOnly => new[]
                { "geosite.dat", "geoip-only-cn-private.dat" },
            _ => Array.Empty<string>(),
        };
        // Seed extraction first, fingerprint-cached inside
        // GeoData so an unchanged disk answers without touching
        // seed bytes: a file lost or corrupted mid-session
        // heals from the bundle before routing judges it gone.
        // Manual bypass parses once at this seam; builders
        // never re-parse text beside live traffic. Invalid
        // lines cannot stand here through the settings tick,
        // and a hand-edited file's invalid lines simply do
        // not become rules: the valid entries stand, the UI
        // validation line names the rest on next open.
        var manual = ManualRouting.Parse(
            _settings.ManualBypassText);
        var manualGeoFiles = RoutingRules.ManualRequiredGeoFiles(
            new RoutingOptions(
                new[] { EngineConstants.LocalInboundTag },
                Manual: manual.Entries > 0 ? manual : null));
        if (preset != RoutingPresetMode.Off ||
            manualGeoFiles.Count > 0) ExtractGeoSeed();
        // AllValid runs journal recovery first, so a crashed apply
        // with a valid backup reads ready here, not routing-off.
        // Only the files this preset names decide: PrivateOnly
        // never reads geoip.dat, so a missing or corrupt geoip
        // cannot stick LAN bypass off.
        var geoReady = preset == RoutingPresetMode.Off ||
            GeoData.AllValid(_stateDir, required);
        if (!geoReady && preset != RoutingPresetMode.Off)
        {
            if (_geoRoutingOffNarratedGeneration != _sessionGeneration)
            {
                _geoRoutingOffNarratedGeneration = _sessionGeneration;
                AddStep(
                    "Routing data downloading in background, routing off for now");
            }
            preset = RoutingPresetMode.Off;
        }
        _state.RoutingActive = preset != RoutingPresetMode.Off;
        if (tunConfig && _settings.SplitEnabled && _settings.KillSwitch)
            AddStep("Split tunneling off while kill switch is on");
        // Both modes ride the TUN core config. Bypass with an
        // empty selection is honestly off (Android road);
        // only-listed with no effective selection never reaches
        // here, ConnectAsync refuses it fail-closed. Stale path
        // entries are dropped from the rule and counted in the
        // log, Android stale-selection road.
        var effective = tunConfig && _settings.SplitEnabled &&
                        !_settings.KillSwitch
            ? EffectiveSplitProcesses()
            : new List<string>();
        var split = effective.Count == 0
            ? SplitTunnelingMode.Off
            : _settings.SplitBypass
                ? SplitTunnelingMode.BypassListed
                : SplitTunnelingMode.OnlyListed;
        return new RoutingOptions(
            InternalInboundTags: tunConfig
                ? new[]
                {
                    EngineConstants.LocalInboundTag, TunInbound.TunTag,
                }
                : new[] { EngineConstants.LocalInboundTag },
            Preset: preset,
            // The guest options follow the guest inbound the
            // config actually carries, never the LAN setting
            // alone: a suppressed guest (firewall, probe, no
            // bind, blank auth) with guard rules naming the
            // absent socks-lan inbound is an invalid config.
            IncludeLanGuard: !tunConfig && guestPresent,
            LanGuestInboundTag: !tunConfig && guestPresent
                ? RoutingRules.LanGuestInboundTag : null,
            SplitMode: split,
            SplitProcesses: split == SplitTunnelingMode.Off
                ? null : effective,
            // TUN default presence is a fact about the standing
            // road, not the picked mode: during selection in TUN
            // mode no TUN route stands yet, and demanding the
            // physical bind there killed a connect that could
            // still fall back to system proxy. The helper config
            // states it by construction; the supervisor config
            // states it only while TUN actually stands.
            TunDefaultRoutePresent: tunConfig || _tunUp,
            DirectBindInterface: _egressInterface,
            // Manual and DNS choices, ENGINE-INTEGRATION
            // section 1 field names. Manual geo entries ride
            // only while every geo file they name stands
            // valid; missing or refused geo drops the geo
            // entries and the plain entries stand, never a
            // failed connect for a geo entry.
            Manual: manual.Entries > 0 ? manual : null,
            ManualIncludeGeo: GeoData.AllValid(
                _stateDir, manualGeoFiles),
            RemoteDnsMode: _settings.RemoteDnsMode,
            RemoteDnsCustom: _settings.RemoteDnsCustom,
            DomesticDnsMode: _settings.DomesticDnsMode,
            DomesticDnsCustom: _settings.DomesticDnsCustom);
    }

    public async Task<bool> UpdateGeoDataAsync()
    {
        var ok = await GeoData.UpdateAsync(
            _stateDir, _settings.GeoSource,
            _state.IsConnected ? _state.SocksPort : null,
            () => !_state.IsConnected && !_state.IsBusy)
            .ConfigureAwait(false);
        if (ok)
        {
            // Update downloads and applies the whole set fresh,
            // so the whole set earns the source record.
            RecordGeoApplied(GeoData.FileNames);
            AddStep("Routing data updated");
        }
        else AddStep("Routing data update failed");
        Notify(causedByUser: true);
        return ok;
    }

    // Per-file applied-source record. The legacy single field
    // claimed the whole set; read it as every file only while
    // the per-file record is empty, and never write a source
    // for a file this run did not download and apply.
    private Dictionary<string, string> GeoAppliedSources()
    {
        var applied = new Dictionary<string, string>(
            _settings.GeoAppliedSources);
        if (applied.Count == 0 &&
            _settings.GeoAppliedSource.Length > 0)
            foreach (var name in GeoData.FileNames)
                applied[name] = _settings.GeoAppliedSource;
        return applied;
    }

    private void RecordGeoApplied(
        IReadOnlyCollection<string> appliedNames)
    {
        if (appliedNames.Count == 0) return;
        var applied = GeoAppliedSources();
        foreach (var name in appliedNames)
            applied[name] = name == GeoData.SmallFileName
                ? GeoData.SmallSource : _settings.GeoSource;
        _settings.GeoAppliedSources = applied;
        // The legacy whole-set claim stands only when both
        // source-provided files really came from the source.
        _settings.GeoAppliedSource =
            applied.GetValueOrDefault("geosite.dat") ==
                _settings.GeoSource &&
            applied.GetValueOrDefault("geoip.dat") ==
                _settings.GeoSource
                ? _settings.GeoSource : "";
        _settings.GeoUpdatedAtMs =
            DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        SaveSettings();
    }

    // Bundled seed extraction plus its record: extracted files
    // earn the bundled-seed applied-source marker, never the
    // chosen source, so the background ensure fetches the full
    // set over the trimmed seed. Files the extraction kept,
    // downloaded copies above all, keep the record they had.
    // The legacy whole-set claim follows the same rule as a
    // download record: it stands only when both source files
    // really came from the chosen source.
    private void ExtractGeoSeed()
    {
        var result = GeoData.ExtractSeedIfNeeded(
            _stateDir, _exeDir);
        if (!result.Extracted) return;
        var applied = GeoAppliedSources();
        foreach (var name in result.ExtractedNames)
            applied[name] = GeoData.BundledSeedSource;
        _settings.GeoAppliedSources = applied;
        _settings.GeoAppliedSource =
            applied.GetValueOrDefault("geosite.dat") ==
                _settings.GeoSource &&
            applied.GetValueOrDefault("geoip.dat") ==
                _settings.GeoSource
                ? _settings.GeoSource : "";
        _settings.GeoSeedGeneration = result.Generation;
        SaveSettings();
        AddLog(
            $"geo seed generation {result.Generation} extracted: " +
            string.Join(", ", result.ExtractedNames));
    }

    // Background geo ensure on the proven road, Android
    // GeoRoadPolicy parity: bounded rounds spaced a minute
    // apart, session token cancels, standing set kept on
    // failure, routing joins at the next serving rebuild.
    // Never blocks serving or TUN; the fan-out already
    // staggered it behind received traffic.
    private async Task EnsureGeoDataAsync(
        CancellationToken ct = default)
    {
        for (var attempt = 1; attempt <= 4; attempt++)
        {
            // Heal from the bundle before judging the fetch
            // list: a seed extracted here marks its files
            // bundled-seed, so this same round fetches the
            // full set over them on the proven road.
            ExtractGeoSeed();
            var required = GeoData.RequiredNames(
                _settings.RoutingEnabled, _settings.BypassLan,
                _settings.KillSwitch);
            if (required.Length == 0) return;
            List<string> FetchList()
            {
                var appliedNow = GeoAppliedSources();
                var validNow = required
                    .Where(name => GeoData.IsValid(
                        Path.Combine(_stateDir, name)))
                    .ToHashSet();
                return GeoData.FilesToFetch(
                    required, validNow, appliedNow,
                    _settings.GeoSource);
            }
            if (FetchList().Count == 0) return;
            var result = await GeoData.EnsureAsync(
                _stateDir, _settings.GeoSource, _state.SocksPort,
                required, GeoAppliedSources(), ct)
                .ConfigureAwait(false);
            RecordGeoApplied(result.AppliedNames);
            // Ready means the full set stands, not merely a
            // valid one: a trimmed seed standing valid while
            // its full fetch failed keeps the bounded retry
            // road instead of returning ready early and never
            // fetching the full set this session.
            if (FetchList().Count == 0)
            {
                AddLog("geo data ready");
                if (!_state.RoutingActive)
                    AddStep(
                        "Routing data ready, applies on next exit switch");
                return;
            }
            AddLog(
                $"geo data fetch failed round {attempt}, " +
                (result.Ready
                    ? "bundled seed kept, full set still owed"
                    : "standing set kept"));
            if (attempt < 4)
                await Task.Delay(TimeSpan.FromSeconds(60), ct)
                    .ConfigureAwait(false);
        }
        var stillRequired = GeoData.RequiredNames(
            _settings.RoutingEnabled, _settings.BypassLan,
            _settings.KillSwitch);
        if (stillRequired.Length > 0 &&
            GeoData.AllValid(_stateDir, stillRequired))
        {
            // The seed carries routing; only the full set is
            // owed, and the next session ensure retries it.
            AddLog("geo full set unavailable, bundled seed kept");
            return;
        }
        AddLog("geo data unavailable, routing off this session");
        if (_geoRoutingOffNarratedGeneration != _sessionGeneration)
        {
            _geoRoutingOffNarratedGeneration = _sessionGeneration;
            AddStep("Routing data unavailable, routing off");
        }
    }

    public async Task ShutdownAsync()
    {
        _operations.CancelAll();
        SafeCancel(_connectCts);
        SafeCancel(_sessionCts);
        // Bounded quit: an operation ignoring cancellation must
        // not hang shutdown forever with proxy and filters
        // standing. Past the bound, crash-equivalent dispose
        // leaves recovery records and markers for launch roads.
        if (!await _gate.WaitAsync(TimeSpan.FromSeconds(20))
                .ConfigureAwait(false))
        {
            AddLog("shutdown gate wait timed out; disposing " +
                   "with recovery state standing");
            _helper?.Dispose();
            _helper = null;
            _supervisor.Dispose();
            _state.State = ConnectionState.Disconnected;
            Connections.EndSession();
        _state.TunDegraded = false;
            return;
        }
        try
        {
            _operating = true;
            await TeardownLockedAsync("quit").ConfigureAwait(false);
            _state.State = ConnectionState.Disconnected;
            Connections.EndSession();
        _state.TunDegraded = false;
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        System.Net.NetworkInformation.NetworkChange
            .NetworkAddressChanged -= OnNetworkAddressChanged;
        _operations.CancelAll();
        SafeCancel(_sessionCts);
        // Dispose is also the OS-shutdown road (App.OnExit with
        // no quit teardown before it): restore the prior system
        // proxy and terminal variables synchronously here, or
        // the machine keeps pointing at a dead port until the
        // next launch recovery. After a clean teardown this is
        // a no-op (not applied). Kill-switch filters stay by
        // design, fail closed, swept on next launch/disconnect.
        try { RestoreSystemProxyLocked(restoreEnvironment: true); }
        catch { /* recovery record stands for launch road */ }
        _helper?.Dispose();
        _statsClient?.Dispose();
        _tunStatsClient?.Dispose();
        _supervisor.Dispose();
        _log.Dispose();
        _gate.Dispose();
    }
}
