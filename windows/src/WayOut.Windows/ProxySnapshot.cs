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

/// <summary>Full snapshot comparison, pure: every connection by
/// name with flags and all three strings, registry presence, value
/// and kind exact. Two readback normalizations, named: WinINET sets
/// the DIRECT flag bit on readback regardless of what was written,
/// and a cleared string can read back empty instead of null, so
/// those two shapes compare equal here while the write road still
/// writes the recorded null exactly. LAN-server-only
/// comparison is how a half-applied or half-restored proxy used to
/// pass verification.</summary>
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
        var byName = new Dictionary<string, ConnectionProxyState>(
            StringComparer.OrdinalIgnoreCase);
        foreach (var connection in b)
        {
            if (!byName.TryAdd(connection.ConnectionName ?? "", connection))
            {
                return false;
            }
        }
        foreach (var connection in a)
        {
            if (!byName.TryGetValue(connection.ConnectionName ?? "", out var other) ||
                (connection.Flags & ~1) != (other.Flags & ~1) ||
                !StringEqual(connection.ProxyServer, other.ProxyServer) ||
                !StringEqual(connection.ProxyBypass, other.ProxyBypass) ||
                !StringEqual(connection.AutoConfigUrl, other.AutoConfigUrl))
            {
                return false;
            }
        }
        return true;
    }

    private static bool StringEqual(string? a, string? b) =>
        string.Equals(a, b, StringComparison.Ordinal) ||
        (string.IsNullOrEmpty(a) && string.IsNullOrEmpty(b));

    public static bool RegistryEqual(
        IReadOnlyList<RegistryValueState> a,
        IReadOnlyList<RegistryValueState> b)
    {
        if (a.Count != b.Count)
        {
            return false;
        }
        var byName = b.ToDictionary(v => v.Name, StringComparer.OrdinalIgnoreCase);
        return a.All(v => byName.TryGetValue(v.Name, out var other) &&
            v.Present == other.Present && v.Kind == other.Kind &&
            string.Equals(v.Value, other.Value, StringComparison.Ordinal));
    }

    public static bool FullEqual(ProxySnapshot a, ProxySnapshot b) =>
        ConnectionsEqual(a.Connections, b.Connections) &&
        RegistryEqual(a.RegistryValues, b.RegistryValues);

    /// <summary>The applied shape every connection should read back
    /// as after Apply: DIRECT|PROXY flags (3), our server and
    /// bypass, autoconfig cleared to null.</summary>
    public static IReadOnlyList<ConnectionProxyState> ExpectedApplied(
        IReadOnlyList<ConnectionProxyState> prior,
        string appliedServer, string appliedBypass) =>
        prior.Select(c => new ConnectionProxyState(
            c.ConnectionName, 3, appliedServer, appliedBypass, null)).ToList();
}
