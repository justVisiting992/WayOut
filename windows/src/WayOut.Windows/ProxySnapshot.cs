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
