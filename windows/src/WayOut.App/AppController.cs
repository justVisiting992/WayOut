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
//    may reach the freedom exit-node. ServingTun also names the
//    physical uplink adapter (default-route interface, never
//    xray_tun) so egress binds outside the TUN.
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
using System.Security.Cryptography;
using System.Text.Json;
using WayOut.Core;
using WayOut.Engine;
using WayOut.Windows;

namespace WayOut.App;

public sealed class AppController : IDisposable
{
    private const string ListUrl =
        "https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt";
    private const int EntryAttempts = 8;
    private const int BatchesPerAttempt = 3;
    private static readonly TimeSpan ProbeTimeout = TimeSpan.FromSeconds(10);

    private readonly Settings _settings;
    private readonly AppState _state;
    private readonly string _stateDir;
    private readonly string _exeDir;
    private readonly EngineFolders _folders;
    private readonly DecisiveLog _log;
    private readonly ChainSupervisor _supervisor;
    private readonly CheckedFirstSelection _selection;
    private readonly SystemProxySession _systemProxy;
    private readonly SemaphoreSlim _gate = new(1, 1);

    private HelperClient? _helper;
    private bool _tunUp;
    private int _tunLocalPort;
    private int _apiPort;
    private int _tunApiPort;
    private ParsedCandidate? _serving;
    private SecondaryCredentials? _credentials;
    private string? _updatePreviousDir;
    private readonly Queue<ParsedCandidate> _spares = new();
    private IReadOnlyList<string> _poolLines = Array.Empty<string>();
    private IReadOnlyList<string> _aetherArguments = Array.Empty<string>();
    private CancellationTokenSource? _connectCts;
    private CancellationTokenSource? _sessionCts;
    private bool _operating;
    private bool _disposed;
    private long _lastDownTotal;
    private long _lastUpTotal;
    private DateTime _lastSampleAt = DateTime.UtcNow;
    private int _probeFailures;

    /// <summary>Every state write, with whether the user caused it.
    /// The tray balloon and the window render both hang off this.</summary>
    public event Action<bool>? StateChanged;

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
        _supervisor.CoreDied += OnCoreDied;

        intents.ConnectRequested += () => Fire(ConnectAsync(causedByUser: true));
        intents.DisconnectRequested += () => Fire(DisconnectAsync(causedByUser: true));
        intents.NextExitRequested += () => Fire(NextExitAsync());
        intents.ModeRequested += mode => Fire(SetModeAsync(mode));
        intents.CountryRequested += code => Fire(SetCountryAsync(code));
    }

    private static void Fire(Task task) =>
        task.ContinueWith(t => { _ = t.Exception; },
            TaskContinuationOptions.OnlyOnFaulted);

    // ---- startup -------------------------------------------------

    public void Initialize()
    {
        _state.Mode = _settings.ConnectionMode;
        _state.SelectedCountryCode = _settings.ExitCountryCode;
        _state.SocksPort = _settings.SocksPort;
        RestoreLanToState();
        EnsureLanCredentials();
        _log.Header(UpdateCheck.CurrentVersion(),
            File.Exists(SeedFile) ? "seed-present" : "seed-missing",
            File.Exists(CacheFile)
                ? $"{(DateTime.UtcNow - File.GetLastWriteTimeUtc(CacheFile)).TotalHours:0.0}h"
                : "no-cache");
        // Launch recovery first: an interrupted update swap is
        // finished or rolled back by its journal rule before this
        // build trusts its own folder, and a credential-bearing
        // TUN config a crash left behind is deleted, never reused.
        DeleteTunConfigFile();
        RecoverUpdateSwapOnLaunch();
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
        LoadCountryCountsFromDisk();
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

    private void RecoverUpdateSwapOnLaunch()
    {
        try
        {
            var journal = VerifiedUpdate.ReadJournal(_exeDir);
            var recovery = VerifiedUpdate.RecoverInterruptedSwap(_exeDir);
            switch (recovery)
            {
                case SwapRecovery.None:
                    break;
                case SwapRecovery.AlreadySwapped:
                case SwapRecovery.FinishSwap:
                    // New build is in place but not proven: keep
                    // the previous folder until this build connects
                    // once, then CleanPrevious runs (ConnectAsync).
                    _updatePreviousDir = journal?.PreviousDir;
                    AddStep("Update installed; previous version kept until connected");
                    break;
                case SwapRecovery.RollBack:
                    AddStep("Interrupted update rolled back");
                    break;
                case SwapRecovery.DiscardJournal:
                    AddLog("stale update journal discarded");
                    break;
                case SwapRecovery.NeedsUser:
                    AddStep("An interrupted update needs your ruling");
                    _log.Incident("update", ("leg", "swap-recovery"),
                        ("verdict", "needs-user"));
                    break;
            }
        }
        catch (Exception ex)
        {
            _log.Incident("update", ("leg", "swap-recovery"),
                ("error", ex.GetType().Name), ("detail", ex.Message));
            AddLog($"update swap recovery failed: {ex.Message}");
        }
    }

    // First proven connect of a swapped-in build: the previous
    // folder and its journal go together. Failure keeps both, so
    // the next launch or connect retries instead of guessing.
    private void CleanPreviousAfterConnect()
    {
        if (_updatePreviousDir is null) return;
        try
        {
            VerifiedUpdate.CleanPrevious(_exeDir, _updatePreviousDir);
            _updatePreviousDir = null;
            AddLog("previous version cleaned after first connect");
        }
        catch (Exception ex)
        {
            _log.Incident("update", ("leg", "clean-previous"),
                ("error", ex.GetType().Name), ("detail", ex.Message));
            AddLog($"previous version cleanup failed: {ex.Message}");
        }
    }

    private void LoadCountryCountsFromDisk()
    {
        foreach (var file in new[] { CacheFile, SeedFile })
        {
            try
            {
                if (!File.Exists(file)) continue;
                var lines = File.ReadAllLines(file)
                    .Where(ConfigLinkParser.IsSupportedScheme).ToList();
                if (lines.Count >= EngineConstants.UsableListFloor)
                {
                    UpdateCountryCounts(lines);
                    return;
                }
            }
            catch (IOException) { /* counts arrive with the list */ }
        }
    }

    private void UpdateCountryCounts(IReadOnlyList<string> lines)
    {
        _state.CountryCounts.Clear();
        foreach (var line in lines)
        {
            var code = ConfigLinkParser.CountryOfRemark(
                ConfigLinkParser.RemarkOf(line));
            if (code.Length == 2)
                _state.CountryCounts[code] =
                    _state.CountryCounts.GetValueOrDefault(code) + 1;
        }
    }

    // ---- state helpers -------------------------------------------

    private void Notify(bool causedByUser) => StateChanged?.Invoke(causedByUser);

    private void AddStep(string step)
    {
        _state.Steps.Add(step);
        if (_state.Steps.Count > 200) _state.Steps.RemoveAt(0);
        _log.Info("app", step);
    }

    private void AddLog(string line)
    {
        _state.LogLines.Add(DecisiveLog.Redact(line));
        if (_state.LogLines.Count > 200) _state.LogLines.RemoveAt(0);
    }

    private bool SaveSettings()
    {
        if (_settings.TrySave(out var error)) return true;
        AddStep("Settings could not be saved");
        AddLog($"settings save failed: {error}");
        _log.Incident("settings", ("problem", "save-failed"), ("error", error));
        return false;
    }

    private void RestoreLanToState()
    {
        _state.LanOn = _settings.LanOn;
        _state.LanAuthenticated = _settings.LanAuthenticated;
        _state.LanUser = _settings.LanUser;
        _state.LanPassword = _settings.LanPassword;
        _state.LanBind = _settings.LanOn ? "0.0.0.0" : "127.0.0.1";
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

    private LanSettings CurrentLan() => new(
        _settings.LanOn, _settings.LanAuthenticated,
        _settings.LanUser, _settings.LanPassword);

    // ---- connect -------------------------------------------------

    public async Task ConnectAsync(bool causedByUser)
    {
        if (_state.IsConnected || _state.IsBusy) return;
        _connectCts = new CancellationTokenSource();
        var ct = _connectCts.Token;
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _operating = true;
            _state.State = ConnectionState.Connecting;
            _state.Steps.Clear();
            _state.SessionDownBytes = 0;
            _state.SessionUpBytes = 0;
            _state.DownloadBps = 0;
            _state.UploadBps = 0;
            _probeFailures = 0;
            EnsureLanCredentials();
            PickLiveSocksPort();
            AddStep("Fetching list");
            Notify(causedByUser);

            var list = await LoadListAsync(ct).ConfigureAwait(false);
            if (list is null)
            {
                await FailLockedAsync("No list", causedByUser).ConfigureAwait(false);
                return;
            }
            _poolLines = list;
            UpdateCountryCounts(list);
            AddStep("Checking configs");
            Notify(causedByUser);

            if (!await SelectWithEntryRotationAsync(ct).ConfigureAwait(false))
            {
                await FailLockedAsync("No answering config", causedByUser)
                    .ConfigureAwait(false);
                return;
            }
            await ApplyModeLockedAsync(_settings.ConnectionMode, ct)
                .ConfigureAwait(false);
            _state.State = ConnectionState.Connected;
            AddStep("Connected");
            CleanPreviousAfterConnect();
            StartSessionLoop();
            Notify(causedByUser);
            Fire(ProveExitCountryAsync());
        }
        catch (OperationCanceledException)
        {
            await TeardownLockedAsync("cancelled").ConfigureAwait(false);
            _state.State = ConnectionState.Disconnected;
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
            _operating = false;
            _gate.Release();
        }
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
        var bootstrap = new ListBootstrap(
            CacheFile, SeedFile, _log,
            download: token => DownloadListAsync(token),
            isParseable: ConfigLinkParser.IsSupportedScheme);
        var result = await bootstrap.LoadAsync(ct).ConfigureAwait(false);
        AddLog($"list source={result.Source} lines={result.Lines.Count} {result.Detail}");
        if (result.RefreshInBackground)
            Fire(bootstrap.RefreshCacheAsync(CancellationToken.None));
        return result.Source == ListSource.None ? null : result.Lines;
    }

    private async Task<string?> DownloadListAsync(CancellationToken ct)
    {
        var timeout = File.Exists(SeedFile)
            ? ListSeed.FetchTimeoutWithSeedMs
            : ListSeed.FetchTimeoutWithoutSeedMs;
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        deadline.CancelAfter(timeout);
        using var client = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
        client.DefaultRequestHeaders.UserAgent.ParseAdd("WayOut-Windows");
        using var response = await client.GetAsync(ListUrl,
            HttpCompletionOption.ResponseHeadersRead, deadline.Token)
            .ConfigureAwait(false);
        if (!response.IsSuccessStatusCode) return null;
        await using var stream = await response.Content
            .ReadAsStreamAsync(deadline.Token).ConfigureAwait(false);
        using var memory = new MemoryStream();
        var buffer = new byte[64 * 1024];
        int read;
        while ((read = await stream.ReadAsync(buffer, deadline.Token)
                   .ConfigureAwait(false)) > 0)
        {
            memory.Write(buffer, 0, read);
            if (memory.Length > EngineConstants.ListSizeCapBytes) return null;
        }
        return System.Text.Encoding.UTF8.GetString(memory.ToArray());
    }

    // Candidates for the selected pool, shuffled once per connect.
    // Country filtering uses the remark; the proof hook still runs
    // before a chosen-country candidate may serve.
    private List<ParsedCandidate> BuildPool()
    {
        var selected = _settings.ExitCountryCode;
        var pool = new List<ParsedCandidate>();
        foreach (var line in _poolLines)
        {
            if (selected.Length == 2 &&
                ConfigLinkParser.CountryOfRemark(
                    ConfigLinkParser.RemarkOf(line)) != selected)
                continue;
            var parsed = ConfigLinkParser.TryParse(
                line, requireCountryProof: selected.Length == 2);
            if (parsed is not null) pool.Add(parsed);
        }
        for (var i = pool.Count - 1; i > 0; i--)
        {
            var j = RandomNumberGenerator.GetInt32(i + 1);
            (pool[i], pool[j]) = (pool[j], pool[i]);
        }
        return pool;
    }

    private SelectionOptions Options() => new(
        ProbeTimeout,
        CountryProof: _settings.ExitCountryCode.Length == 2
            ? (candidate, port, token) => ProveCountryAsync(
                port, candidate.ExpectedCountry!, token)
            : null);

    private async Task<bool> SelectWithEntryRotationAsync(CancellationToken ct)
    {
        var pool = BuildPool();
        if (pool.Count == 0)
        {
            AddStep(_settings.ExitCountryCode.Length == 2
                ? "No configs for chosen country"
                : "No supported config found");
            return false;
        }
        var firstCarrier = _settings.LastCarrier == "h3-stun"
            ? Carrier.H3Stun : Carrier.H2;
        var index = 0;
        for (var attempt = 0; attempt < EntryAttempts; attempt++)
        {
            ct.ThrowIfCancellationRequested();
            var carrier = attempt % 2 == 0 ? firstCarrier : firstCarrier.Other();
            var round = attempt / 2;
            var snis = EntryRotation.SnisFor(carrier, null, knownMci: false);
            var fingerprints = EntryRotation.AllowedFingerprints(
                null, knownMci: false);
            var sni = snis[round % snis.Count];
            var fingerprint = fingerprints[round % fingerprints.Count];
            AddStep("Connecting entry");
            AddLog($"entry attempt {attempt + 1} carrier={carrier.Type()} " +
                   $"sni={sni} fingerprint={fingerprint}");
            Notify(causedByUser: true);
            _aetherArguments = AetherArguments.Build(new EntryAttempt(
                carrier == Carrier.H2 ? AetherCarrier.H2 : AetherCarrier.H3,
                sni, fingerprint));
            for (var batch = 0; batch < BatchesPerAttempt; batch++)
            {
                if (index >= pool.Count) break;
                var candidates = pool.Skip(index)
                    .Take(EngineConstants.BatchWidth).ToList();
                index += candidates.Count;
                if (await RunSelectionBatchAsync(candidates, ct)
                        .ConfigureAwait(false))
                {
                    _settings.LastCarrier = carrier.Type();
                    SaveSettings();
                    return true;
                }
                AddStep("No answering config");
                Notify(causedByUser: true);
            }
            // Next entry road needs a fresh Aether: stop the pair so
            // selection starts it with the new arguments.
            await _supervisor.StopAsync("entry-rotation").ConfigureAwait(false);
            if (index >= pool.Count) break;
        }
        return false;
    }

    private async Task<bool> RunSelectionBatchAsync(
        List<ParsedCandidate> candidates, CancellationToken ct)
    {
        var byId = candidates.ToDictionary(c => c.Candidate.Id);
        SelectionResult result;
        try
        {
            result = await _selection.SelectAndServeAsync(
                candidates.Select(c => c.Candidate).ToList(),
                _state.SocksPort, _aetherArguments, Options(), ct)
                .ConfigureAwait(false);
        }
        catch (ChainStartException ex)
        {
            AddStep("Core failed");
            AddLog($"chain start failed layer={ex.Layer}: {ex.Message}");
            throw;
        }
        // The credentials selection ran with are the only ones
        // Aether proves upstream; every later serving or TUN
        // config in this chain start must carry exactly these,
        // even on a failed batch whose test config still runs.
        if (result.Credentials is not null)
            _credentials = result.Credentials;
        AddLog($"selection tested={result.Tested} " +
               $"answered={result.AnsweredIds.Count} failed={result.FailedIds.Count}");
        if (result.Serving is null) return false;
        _serving = byId[result.Serving.Id];
        _spares.Clear();
        foreach (var spare in result.Spares)
            if (byId.TryGetValue(spare.Id, out var parsed)) _spares.Enqueue(parsed);
        await ApplyServingInboundLockedAsync(ct).ConfigureAwait(false);
        SetExitCountry(_serving.CountryCode);
        return true;
    }

    // Swap the plain serving config selection installed for the
    // LAN-and-stats config. Brief local inbound gap, chain intact.
    private async Task ApplyServingInboundLockedAsync(CancellationToken ct)
    {
        if (_serving is null) return;
        _apiPort = PickDistinctPort(_state.SocksPort);
        var json = InboundConfig.Apply(
            ChainConfig.Serving(_serving.Candidate, _state.SocksPort,
                RequireCredentials()),
            CurrentLan(), _apiPort);
        await _supervisor.SwapXrayAsync(json, ct).ConfigureAwait(false);
        RestoreLanToState();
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
        var actual = await ExitCountryViaSocksAsync(socksPort, ct)
            .ConfigureAwait(false);
        return string.Equals(actual, expected, StringComparison.OrdinalIgnoreCase);
    }

    private async Task<string> ExitCountryViaSocksAsync(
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
            var json = await client.GetStringAsync(
                "http://ip-api.com/json/?fields=countryCode", deadline.Token)
                .ConfigureAwait(false);
            using var doc = JsonDocument.Parse(json);
            return doc.RootElement.TryGetProperty("countryCode", out var code)
                ? code.GetString() ?? "" : "";
        }
        catch
        {
            return "";
        }
    }

    private async Task ProveExitCountryAsync()
    {
        var code = await ExitCountryViaSocksAsync(
            _state.SocksPort, CancellationToken.None).ConfigureAwait(false);
        if (code.Length == 2 && _state.IsConnected)
        {
            SetExitCountry(code);
            Notify(causedByUser: true);
        }
    }

    // ---- modes ---------------------------------------------------

    public async Task SetModeAsync(ConnectionMode mode)
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _settings.Mode = mode.ToString();
            SaveSettings();
            if (_state.IsConnected)
            {
                _operating = true;
                await ApplyModeLockedAsync(mode, CancellationToken.None)
                    .ConfigureAwait(false);
                AddStep("Connection mode");
            }
            else _state.Mode = mode;
            Notify(causedByUser: true);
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
            _gate.Release();
        }
    }

    // Applies a mode to the live chain. Every failure narrates its
    // layer and lands in a mode that actually works, never a silent
    // proxy-on-TUN-absent state.
    private async Task ApplyModeLockedAsync(ConnectionMode mode, CancellationToken ct)
    {
        if (mode != ConnectionMode.Tun && _tunUp)
            await StopTunLockedAsync().ConfigureAwait(false);
        if (mode != ConnectionMode.SystemProxy && _systemProxy.IsApplied)
        {
            var restored = _systemProxy.Restore();
            if (!restored.Ok)
            {
                AddStep("Previous system proxy could not be restored");
                AddLog($"system proxy restore failed leg={restored.Leg} {restored.Detail}");
            }
        }
        switch (mode)
        {
            case ConnectionMode.Tun:
                if (await StartTunLockedAsync(ct).ConfigureAwait(false))
                {
                    _state.Mode = ConnectionMode.Tun;
                    return;
                }
                AddStep("TUN stays off; SOCKS and system proxy keep working");
                if (ApplySystemProxyLocked())
                {
                    _state.Mode = ConnectionMode.SystemProxy;
                    return;
                }
                _state.Mode = ConnectionMode.SocksOnly;
                return;
            case ConnectionMode.SystemProxy:
                _state.Mode = ApplySystemProxyLocked()
                    ? ConnectionMode.SystemProxy
                    : ConnectionMode.SocksOnly;
                return;
            default:
                _state.Mode = ConnectionMode.SocksOnly;
                return;
        }
    }

    private bool ApplySystemProxyLocked()
    {
        if (_systemProxy.IsApplied) return true;
        var outcome = _systemProxy.Apply(_state.SocksPort);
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

    private async Task<bool> StartTunLockedAsync(CancellationToken ct)
    {
        if (_tunUp) return true;
        if (_serving is null) return false;
        if (!File.Exists(HelperExe))
        {
            AddLog($"helper missing at {HelperExe}");
            return false;
        }
        _helper ??= new HelperClient();
        var outcome = await _helper.StartAsync(HelperExe, _stateDir, ct).ConfigureAwait(false);
        var (tunAllowed, _, narration) = ElevationRoad.Decide(outcome);
        AddLog(narration);
        if (!tunAllowed)
        {
            _helper.Dispose();
            _helper = null;
            return false;
        }
        // Kill switch first, before TUN rises: blocking hold.
        var install = await _helper.SendAsync(new HelperRequest(
            HelperOp.InstallKillSwitch,
            XrayPath: _folders.XrayFile, AetherPath: _folders.AetherFile), ct)
            .ConfigureAwait(false);
        if (!install.Ok)
        {
            AddLog($"kill switch install failed: {install.Message}");
            await StopHelperLockedAsync(removeKillSwitch: true).ConfigureAwait(false);
            return false;
        }
        _state.KillSwitchUp = true;
        if (!await StartTunCoreLockedAsync(ct).ConfigureAwait(false))
        {
            await StopHelperLockedAsync(removeKillSwitch: true).ConfigureAwait(false);
            return false;
        }
        _tunUp = true;
        AddStep("Raising tunnel");
        return true;
    }

    private async Task<bool> StartTunCoreLockedAsync(CancellationToken ct)
    {
        if (_helper is null || _serving is null) return false;
        try
        {
            // Egress must bind to the real uplink, named from the
            // default route before TUN rises (on a core restart the
            // TUN default route may still linger, so xray_tun is
            // refused and the next default route wins). No named
            // uplink, no TUN config: fail closed to system proxy.
            var physicalInterface =
                TunVerificationRunner.PhysicalUplinkInterfaceName();
            if (physicalInterface is null)
            {
                AddLog("TUN refused: no physical uplink interface found");
                _log.Incident("tun", ("leg", "physical-interface"),
                    ("verdict", "none-found"));
                return false;
            }
            _tunLocalPort = PickDistinctPort(_state.SocksPort);
            _tunApiPort = PickDistinctPort(_state.SocksPort, _tunLocalPort);
            var secondaryPort = PickDistinctPort(
                _state.SocksPort, _tunLocalPort, _tunApiPort);
            var (ipv6Disabled, hasGlobalIpv6) = Ipv6Shape();
            var json = InboundConfig.ApplyTun(
                ChainConfig.ServingTun(_serving.Candidate, _tunLocalPort,
                    RequireCredentials(), physicalInterface,
                    enableIPv6Address: true, ipv6Disabled, hasGlobalIpv6),
                _tunLocalPort, secondaryPort, _tunApiPort);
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
                return false;
            }
            // Post-start verification, mandatory: adapter, routes,
            // DNS, data, IPv6. One run only: every leg already
            // carries its own timeout and the adapter leg polls
            // while the adapter settles, so retrying the whole
            // run would stack those timeouts into minutes.
            var verification = await TunVerificationRunner.RunAsync(
                _tunLocalPort, tunCarriesIPv6: !ipv6Disabled, ct)
                .ConfigureAwait(false);
            if (!verification.Passed)
            {
                AddStep("Tunnel failed");
                AddLog(verification.Narration);
                _log.Incident("tun",
                    ("leg", verification.FirstFailure?.ToString() ?? "unknown"));
                await _helper.SendAsync(
                    new HelperRequest(HelperOp.StopTunCore), ct)
                    .ConfigureAwait(false);
                DeleteTunConfigFile();
                return false;
            }
            AddLog(verification.Narration);
            // Reinstall the kill switch with the adapter LUID permit;
            // the helper replaces the set only after the new one is up.
            var luid = TunVerificationRunner.AdapterLuid();
            if (luid is not null)
            {
                var reinstall = await _helper.SendAsync(new HelperRequest(
                    HelperOp.InstallKillSwitch,
                    XrayPath: _folders.XrayFile, AetherPath: _folders.AetherFile,
                    TunInterfaceLuid: luid), ct).ConfigureAwait(false);
                if (!reinstall.Ok)
                    AddLog($"kill switch LUID reinstall failed: {reinstall.Message}");
            }
            return true;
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
            return false;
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
            return (false, hasGlobal);
        }
        catch
        {
            return (false, false);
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
            if (removeKillSwitch)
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
                // under a running core. No launch sweep: that would
                // mean a UAC prompt on every start, and the next
                // install removes stale filters fail-closed anyway.
                var swept = await _helper.SendAsync(
                    new HelperRequest(HelperOp.SweepKillSwitch))
                    .ConfigureAwait(false);
                _state.KillSwitchUp = !(removed.Ok && swept.Ok) &&
                                      !(swept.Ok && stopped.Ok);
                if (_state.KillSwitchUp)
                {
                    AddStep("Kill switch");
                    AddLog($"kill switch removal failed: {removed.Message}; " +
                           $"sweep: {swept.Message}");
                }
            }
            await _helper.SendAsync(new HelperRequest(HelperOp.Shutdown))
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            AddLog($"helper shutdown failed: {ex.Message}");
        }
        finally
        {
            _helper.Dispose();
            _helper = null;
            _tunUp = false;
            DeleteTunConfigFile();
        }
    }

    // Restart the helper TUN core on a new exit under the blocking
    // hold: filters stay up, only the core cycles.
    private async Task RestartTunCoreLockedAsync(CancellationToken ct)
    {
        if (!_tunUp || _helper is null) return;
        await _helper.SendAsync(new HelperRequest(HelperOp.StopTunCore), ct)
            .ConfigureAwait(false);
        if (!await StartTunCoreLockedAsync(ct).ConfigureAwait(false))
        {
            AddStep("Tunnel failed");
            await StopTunLockedAsync().ConfigureAwait(false);
            _state.Mode = ApplySystemProxyLocked()
                ? ConnectionMode.SystemProxy : ConnectionMode.SocksOnly;
        }
    }

    // ---- next exit, country, LAN ---------------------------------

    public async Task NextExitAsync()
    {
        if (!_state.IsConnected) return;
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _operating = true;
            AddStep("Finding next exit");
            Notify(causedByUser: true);
            if (_spares.Count > 0)
            {
                var previous = _serving;
                _serving = _spares.Dequeue();
                if (previous is not null) _spares.Enqueue(previous);
                await ApplyServingInboundLockedAsync(CancellationToken.None)
                    .ConfigureAwait(false);
                await RestartTunCoreLockedAsync(CancellationToken.None)
                    .ConfigureAwait(false);
                SetExitCountry(_serving.CountryCode);
                AddStep("Exit switched");
            }
            else if (!await ReselectLockedAsync().ConfigureAwait(false))
            {
                AddStep("Switch failed, staying");
            }
            else AddStep("Exit switched");
            Notify(causedByUser: true);
            Fire(ProveExitCountryAsync());
        }
        catch (Exception ex)
        {
            AddLog($"next exit failed: {ex.Message}");
            AddStep("Switch failed, staying");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    // Fresh selection on the running entry. On failure the old
    // serving config goes back, because selection left the test
    // config installed; staying means staying on the old exit.
    private async Task<bool> ReselectLockedAsync()
    {
        var previous = _serving;
        var pool = BuildPool()
            .Where(c => previous is null || c.Candidate.Id != previous.Candidate.Id)
            .ToList();
        var index = 0;
        for (var batch = 0; batch < BatchesPerAttempt && index < pool.Count; batch++)
        {
            var candidates = pool.Skip(index)
                .Take(EngineConstants.BatchWidth).ToList();
            index += candidates.Count;
            if (await RunSelectionBatchAsync(candidates, CancellationToken.None)
                    .ConfigureAwait(false))
            {
                await RestartTunCoreLockedAsync(CancellationToken.None)
                    .ConfigureAwait(false);
                return true;
            }
        }
        if (previous is not null)
        {
            _serving = previous;
            try
            {
                await ApplyServingInboundLockedAsync(CancellationToken.None)
                    .ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                AddLog($"restoring previous exit failed: {ex.Message}");
            }
        }
        return false;
    }

    public async Task SetCountryAsync(string code)
    {
        var normalized = (code ?? "").Trim().ToUpperInvariant();
        if (normalized.Length != 0 &&
            (normalized.Length != 2 || !normalized.All(c => c is >= 'A' and <= 'Z')))
            normalized = "";
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _settings.ExitCountryCode = normalized;
            _state.SelectedCountryCode = normalized;
            SaveSettings();
            AddStep("Exit country");
            if (_state.IsConnected)
            {
                _operating = true;
                if (!await ReselectLockedAsync().ConfigureAwait(false))
                    AddStep("No answering config, staying");
                Fire(ProveExitCountryAsync());
            }
            Notify(causedByUser: true);
        }
        catch (Exception ex)
        {
            AddLog($"country change failed: {ex.Message}");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    // LAN toggle from the panel. Persisted always; applied to the
    // live inbound at once when connected, on next connect
    // otherwise. A failed live apply reverts the toggle honestly.
    public async Task SetLanAsync(bool on, bool authenticated)
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        var previousOn = _settings.LanOn;
        var previousAuth = _settings.LanAuthenticated;
        try
        {
            _settings.LanOn = on;
            _settings.LanAuthenticated = authenticated;
            EnsureLanCredentials();
            SaveSettings();
            RestoreLanToState();
            if (_state.IsConnected)
            {
                _operating = true;
                await ApplyServingInboundLockedAsync(CancellationToken.None)
                    .ConfigureAwait(false);
                AddStep(on ? "Share proxy" : "Sharing is off");
            }
            Notify(causedByUser: true);
        }
        catch (Exception ex)
        {
            _settings.LanOn = previousOn;
            _settings.LanAuthenticated = previousAuth;
            SaveSettings();
            RestoreLanToState();
            AddLog($"LAN change failed, reverted: {ex.Message}");
            AddStep("Connect failed");
            Notify(causedByUser: true);
        }
        finally
        {
            _operating = false;
            _gate.Release();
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
        _connectCts?.Cancel();
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (_state.State == ConnectionState.Disconnected) return;
            _operating = true;
            await TeardownLockedAsync("user").ConfigureAwait(false);
            _state.State = ConnectionState.Disconnected;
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

    private async Task TeardownLockedAsync(string initiator)
    {
        _sessionCts?.Cancel();
        _sessionCts?.Dispose();
        _sessionCts = null;
        if (_tunUp || _helper is not null)
            await StopTunLockedAsync().ConfigureAwait(false);
        if (_systemProxy.IsApplied)
        {
            var restored = _systemProxy.Restore();
            if (!restored.Ok)
            {
                _state.ProxyRecoveryPending = true;
                AddStep("Previous system proxy could not be restored");
                AddLog($"system proxy restore failed leg={restored.Leg}");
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
        _serving = null;
        _credentials = null;
        _spares.Clear();
    }

    private void OnCoreDied(string layer, int exitCode)
    {
        if (_operating || _state.State == ConnectionState.Disconnected) return;
        Fire(Task.Run(async () =>
        {
            await _gate.WaitAsync().ConfigureAwait(false);
            try
            {
                _operating = true;
                AddStep("Core failed");
                AddLog($"core died layer={layer} exitCode={exitCode}");
                await TeardownLockedAsync($"core-died:{layer}")
                    .ConfigureAwait(false);
                _state.State = ConnectionState.Error;
                Notify(causedByUser: false);
            }
            finally
            {
                _operating = false;
                _gate.Release();
            }
        }));
    }

    // ---- traffic and heartbeat -----------------------------------

    private void StartSessionLoop()
    {
        _sessionCts?.Cancel();
        _sessionCts = new CancellationTokenSource();
        _lastDownTotal = 0;
        _lastUpTotal = 0;
        _lastSampleAt = DateTime.UtcNow;
        Fire(SessionLoopAsync(_sessionCts.Token));
    }

    private async Task SessionLoopAsync(CancellationToken ct)
    {
        var tick = 0;
        while (!ct.IsCancellationRequested)
        {
            try { await Task.Delay(3000, ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { return; }
            if (_operating || !_state.IsConnected) continue;
            tick++;
            await SampleTrafficAsync(ct).ConfigureAwait(false);
            if (tick % 5 == 0)
                await HeartbeatProbeAsync(ct).ConfigureAwait(false);
            Notify(causedByUser: true);
        }
    }

    private async Task SampleTrafficAsync(CancellationToken ct)
    {
        var totals = await QueryStatsAsync(_apiPort,
            new[] { InboundConfig.StatsInboundTag }, ct).ConfigureAwait(false);
        if (_tunUp)
        {
            var tun = await QueryStatsAsync(_tunApiPort,
                new[] { TunInbound.TunTag }, ct).ConfigureAwait(false);
            if (tun is not null)
                totals = totals is null ? tun
                    : (totals.Value.Down + tun.Value.Down,
                       totals.Value.Up + tun.Value.Up);
        }
        if (totals is null) return;
        var now = DateTime.UtcNow;
        var seconds = Math.Max(0.1, (now - _lastSampleAt).TotalSeconds);
        var downDelta = Math.Max(0, totals.Value.Down - _lastDownTotal);
        var upDelta = Math.Max(0, totals.Value.Up - _lastUpTotal);
        // Counter reset on core swap reads as a smaller total; the
        // delta clamp keeps session bytes monotonic and honest.
        if (totals.Value.Down < _lastDownTotal) downDelta = totals.Value.Down;
        if (totals.Value.Up < _lastUpTotal) upDelta = totals.Value.Up;
        _state.SessionDownBytes += downDelta;
        _state.SessionUpBytes += upDelta;
        _state.DownloadBps = downDelta * 8.0 / seconds;
        _state.UploadBps = upDelta * 8.0 / seconds;
        _lastDownTotal = totals.Value.Down;
        _lastUpTotal = totals.Value.Up;
        _lastSampleAt = now;
    }

    private async Task<(long Down, long Up)?> QueryStatsAsync(
        int apiPort, string[] tags, CancellationToken ct)
    {
        if (apiPort <= 0 || !File.Exists(_folders.XrayFile)) return null;
        try
        {
            var info = new ProcessStartInfo
            {
                FileName = _folders.XrayFile,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            };
            info.ArgumentList.Add("api");
            info.ArgumentList.Add("statsquery");
            info.ArgumentList.Add($"--server=127.0.0.1:{apiPort}");
            using var process = Process.Start(info);
            if (process is null) return null;
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
            deadline.CancelAfter(TimeSpan.FromSeconds(3));
            var output = await process.StandardOutput
                .ReadToEndAsync(deadline.Token).ConfigureAwait(false);
            await process.WaitForExitAsync(deadline.Token).ConfigureAwait(false);
            return InboundConfig.ParseInboundTotals(output, tags);
        }
        catch
        {
            return null;
        }
    }

    private async Task HeartbeatProbeAsync(CancellationToken ct)
    {
        var ok = await CheckedFirstSelection.Socks204ProbeAsync(
            _state.SocksPort, TimeSpan.FromSeconds(5), ct).ConfigureAwait(false);
        if (ok)
        {
            _probeFailures = 0;
            if (_state.State == ConnectionState.Jammed)
            {
                _state.State = ConnectionState.Connected;
                AddStep("Connected");
                Notify(causedByUser: false);
            }
            return;
        }
        _probeFailures++;
        if (_probeFailures >= 2 && _state.State == ConnectionState.Connected)
        {
            _state.State = ConnectionState.Jammed;
            AddStep("Traffic blocked");
            _log.Incident("watcher", ("problem", "heartbeat-failed"),
                ("failures", _probeFailures.ToString()));
            Notify(causedByUser: false);
        }
    }

    // ---- update check --------------------------------------------

    public Task<UpdateResult> CheckUpdateAsync(CancellationToken ct = default) =>
        UpdateCheck.CheckAsync(
            _state.IsConnected ? _state.SocksPort : null, ct);

    public async Task ShutdownAsync()
    {
        _connectCts?.Cancel();
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            _operating = true;
            await TeardownLockedAsync("quit").ConfigureAwait(false);
            _state.State = ConnectionState.Disconnected;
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
        _sessionCts?.Cancel();
        _helper?.Dispose();
        _supervisor.Dispose();
        _log.Dispose();
        _gate.Dispose();
    }
}
