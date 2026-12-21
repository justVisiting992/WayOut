// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original, plan sections 3 and 6 (M2). PattN writes WinINET
// proxy settings with no snapshot of what was there before, so a crash
// or a disconnect destroys a pre-existing user proxy. The named WayOut
// adaptation: snapshot the full prior state first, restore it exactly.
//
// A snapshot is per connection: the LAN entry (ConnectionName null)
// plus every RAS entry, because PattN writes all of them and restore
// must therefore cover all of them. Strings keep null distinct from
// empty: null means the value was absent, and restore removes it
// rather than writing an empty string in its place.

namespace WayOut.Windows;

/// <summary>Prior WinINET state of one connection, exactly as read.</summary>
public sealed record ConnectionProxyState(
    string? ConnectionName,
    int Flags,
    string? ProxyServer,
    string? ProxyBypass,
    string? AutoConfigUrl);

/// <summary>
/// Prior registry state of the LAN Internet Settings key, kept as the
/// fallback road. PattN's registry fallback is incomplete (it writes
/// empties and never restores); ours records presence, value and kind
/// for every value it may touch, so the fallback restores exactly too.
/// </summary>
public sealed record RegistryValueState(string Name, bool Present, string? Value, int Kind);

/// <summary>Everything needed to put the machine back as it was.</summary>
public sealed record ProxySnapshot(
    IReadOnlyList<ConnectionProxyState> Connections,
    IReadOnlyList<RegistryValueState> RegistryValues);

/// <summary>
/// Prior user-environment state for the terminal proxy toggle, same
/// presence rule: absent variables are deleted on restore, never
/// recreated empty.
/// </summary>
public sealed record EnvironmentSnapshot(IReadOnlyList<RegistryValueState> Variables);

/// <summary>
/// Snapshot comparison, pure, in two strengths. ConnectionsEqual
/// and RegistryEqual are the strict set comparisons classification
/// uses. WrittenConnectionsMatch and FullEqual are the verify
/// road (risk 16): they compare only the fields WayOut wrote, on
/// the connections WayOut wrote that still exist, with the LAN
/// entry always required. A RAS entry added or deleted by the
/// user mid-session, or a registry value Windows normalized on
/// readback, must not wedge restore verification forever and
/// leave Apply refusing recovery-pending with no exit.
///
/// Readback normalizations, named: WinINET sets the DIRECT flag
/// bit on readback regardless of what was written; a cleared
/// string can read back empty instead of null; the bypass list
/// can come back reordered, respaced or recased, so it compares
/// as a token set; ProxyEnable and AutoDetect are DWORD flags
/// Windows may recreate as 0 where the snapshot recorded absent,
/// so absent and 0 compare equal there, and only there; a string
/// registry value may change kind between String and
/// ExpandString without changing its text. Binary and
/// multi-string values still compare kind and text exact: those
/// are not shapes WinINET writes, and a change there is real.
/// </summary>
public static class ProxySnapshotEquality
{
    public static bool ConnectionsEqual(
        IReadOnlyList<ConnectionProxyState> a,
        IReadOnlyList<ConnectionProxyState> b)
    {
        if (a.Count != b.Count)
        {
            return false;
        }
        var byName = ByName(b);
        return byName is not null && a.All(connection =>
            byName.TryGetValue(connection.ConnectionName ?? "",
                out var other) &&
            ConnectionFieldsEqual(connection, other));
    }

    /// <summary>
    /// Verify road: every written connection that still exists
    /// must read back with the written fields. Extra connections
    /// are the user's, never written by us, and are ignored. A
    /// written RAS entry that no longer exists took its proxy
    /// settings with it and is ignored; the LAN entry is the one
    /// connection that must always be there to judge.
    /// </summary>
    public static bool WrittenConnectionsMatch(
        IReadOnlyList<ConnectionProxyState> current,
        IReadOnlyList<ConnectionProxyState> written)
    {
        var byName = ByName(current);
        if (byName is null ||
            !written.Any(c => c.ConnectionName is null) ||
            !byName.ContainsKey(""))
        {
            return false;
        }
        return written.All(connection =>
            !byName.TryGetValue(connection.ConnectionName ?? "",
                out var other) ||
            ConnectionFieldsEqual(connection, other));
    }

    private static Dictionary<string, ConnectionProxyState>? ByName(
        IReadOnlyList<ConnectionProxyState> connections)
    {
        var byName = new Dictionary<string, ConnectionProxyState>(
            StringComparer.OrdinalIgnoreCase);
        foreach (var connection in connections)
        {
            if (!byName.TryAdd(connection.ConnectionName ?? "", connection))
            {
                return null;
            }
        }
        return byName;
    }

    private static bool ConnectionFieldsEqual(
        ConnectionProxyState a, ConnectionProxyState b) =>
        (a.Flags & ~1) == (b.Flags & ~1) &&
        StringEqual(a.ProxyServer, b.ProxyServer) &&
        BypassEqual(a.ProxyBypass, b.ProxyBypass) &&
        StringEqual(a.AutoConfigUrl, b.AutoConfigUrl);

    private static bool StringEqual(string? a, string? b) =>
        string.Equals(a, b, StringComparison.Ordinal) ||
        (string.IsNullOrEmpty(a) && string.IsNullOrEmpty(b));

    /// <summary>Bypass lists compare as token sets: order,
    /// spacing, case and a trailing separator are readback
    /// normalization; a token more or less is a real change,
    /// because every token is a host that skips the proxy.</summary>
    private static bool BypassEqual(string? a, string? b) =>
        BypassTokens(a).SetEquals(BypassTokens(b));

    private static HashSet<string> BypassTokens(string? bypass) =>
        (bypass ?? "")
            .Split(';', StringSplitOptions.RemoveEmptyEntries |
                StringSplitOptions.TrimEntries)
            .ToHashSet(StringComparer.OrdinalIgnoreCase);

    public static bool RegistryEqual(
        IReadOnlyList<RegistryValueState> a,
        IReadOnlyList<RegistryValueState> b) =>
        a.Count == b.Count && RegistryWrittenMatch(a, b);

    /// <summary>Verify road for the registry half: every value
    /// we wrote must read back semantically as written; values
    /// outside the written set are not ours to judge.</summary>
    public static bool RegistryWrittenMatch(
        IReadOnlyList<RegistryValueState> written,
        IReadOnlyList<RegistryValueState> current)
    {
        var byName = new Dictionary<string, RegistryValueState>(
            StringComparer.OrdinalIgnoreCase);
        foreach (var value in current)
        {
            if (!byName.TryAdd(value.Name, value))
            {
                return false;
            }
        }
        return written.All(v =>
            byName.TryGetValue(v.Name, out var other) &&
            RegistryValueEqual(v, other));
    }

    private static bool RegistryValueEqual(
        RegistryValueState a, RegistryValueState b)
    {
        // DWORD flag values: absent reads as 0, and Windows
        // recreating the value as 0 after a restore deleted it
        // is the same machine state, not a failed restore.
        if (a.Name is "ProxyEnable" or "AutoDetect")
        {
            return FlagValue(a) is { } av && FlagValue(b) is { } bv &&
                av == bv;
        }
        if (!a.Present || !b.Present)
        {
            // Absent and present-empty are one state for the
            // string values; WinINET clears by writing empty as
            // readily as by deleting.
            return (!a.Present || string.IsNullOrEmpty(a.Value)) &&
                (!b.Present || string.IsNullOrEmpty(b.Value));
        }
        // Binary (3) and multi-string (7) keep kind and text
        // exact. String (1) and expand-string (2) compare by
        // text: the kind flip alone changes nothing a proxy
        // reader sees.
        if (a.Kind is 3 or 7 || b.Kind is 3 or 7)
        {
            return a.Kind == b.Kind &&
                string.Equals(a.Value, b.Value, StringComparison.Ordinal);
        }
        return a.Name == "ProxyOverride"
            ? BypassEqual(a.Value, b.Value)
            : StringEqual(a.Value, b.Value);
    }

    private static int? FlagValue(RegistryValueState value)
    {
        if (!value.Present)
        {
            return 0;
        }
        return int.TryParse(value.Value, out var parsed) ? parsed : null;
    }

    /// <summary>
    /// Restore verification: the written connections match as
    /// written, and the registry values we restored read back
    /// semantically as recorded. Extra connections and values
    /// outside the written set never block the record delete.
    /// </summary>
    public static bool FullEqual(ProxySnapshot current, ProxySnapshot written) =>
        WrittenConnectionsMatch(current.Connections, written.Connections) &&
        RegistryWrittenMatch(written.RegistryValues, current.RegistryValues);

    /// <summary>The applied shape every connection should read back
    /// as after Apply: DIRECT|PROXY flags (3), our server and
    /// bypass, autoconfig cleared to null.</summary>
    public static IReadOnlyList<ConnectionProxyState> ExpectedApplied(
        IReadOnlyList<ConnectionProxyState> prior,
        string appliedServer, string appliedBypass) =>
        prior.Select(c => new ConnectionProxyState(
            c.ConnectionName, 3, appliedServer, appliedBypass, null)).ToList();
}
