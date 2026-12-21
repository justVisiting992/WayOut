// SPDX-License-Identifier: AGPL-3.0-only
// Windows Firewall road for LAN sharing guests.
//
// Why this exists: the guest inbound binds a LAN or hotspot
// address on the socks port, TCP and UDP. Windows Firewall
// inbound default is block, and the first listen raises the
// allow prompt for p-xray-p.exe; a user who cancels it, or a
// public-profile network the prompt rule does not cover,
// leaves guests silently unable to reach a panel that says
// ready. The installer is per-user (PrivilegesRequired=lowest)
// and cannot add a rule, and PattN's whole-GUI elevation is
// rejected here, so the founded road is the existing elevated
// helper adding one narrow rule pair through the documented
// COM firewall policy API (HNetCfg.FwPolicy2 / HNetCfg.FWRule),
// gated by a read-only registry verdict in the GUI so a
// correct standing rule costs no UAC on later toggles.
//
// The rule is narrow on every axis the API offers: the pinned
// shipped Xray program only, the live guest port only, TCP
// and UDP as two rules, inbound allow, remote addresses
// LocalSubnet only, all profiles because a hotspot or LAN
// adapter can sit on any of them and LocalSubnet is the
// narrowing that matters. No shell, no netsh, no arbitrary
// program: the helper validates the pinned core path before
// this code runs, and only rules carrying our exact names are
// ever removed or replaced.
//
// Named limits: uninstall cannot remove the rule (per-user
// installer, no admin), so a narrow rule naming a deleted
// program can stand; it opens nothing while the program is
// gone and a reinstall at the same path reuses it. A portable
// copy at another path gets its own rule on its own toggle.
// The registry verdict reads the local policy store; group
// policy rules can still block above it, which the verdict
// cannot see and device proof must name.

using System.Runtime.InteropServices;
using Microsoft.Win32;

namespace WayOut.Windows;

public enum LanFirewallVerdict
{
    Allowed,
    Missing,
    Blocked,
    Unknown,
}

public static class LanFirewall
{
    public const string TcpRuleName = "WayOut LAN sharing TCP";
    public const string UdpRuleName = "WayOut LAN sharing UDP";

    private const string RulesKey =
        @"SYSTEM\CurrentControlSet\Services\SharedAccess\" +
        @"Parameters\FirewallPolicy\FirewallRules";
    private const string PolicyRulesKey =
        @"SOFTWARE\Policies\Microsoft\WindowsFirewall\" +
        @"FirewallRules";

    /// <summary>Read-only verdict from the local policy store,
    /// no elevation, no prompt. Unknown when the store cannot
    /// be read: the caller narrates the prompt road instead of
    /// claiming either way.</summary>
    public static LanFirewallVerdict Check(
        string programPath, int port)
    {
        try
        {
            var rules = new List<string>();
            var readAny = false;
            foreach (var path in new[] { RulesKey, PolicyRulesKey })
            {
                using var key =
                    Registry.LocalMachine.OpenSubKey(path);
                if (key is null) continue;
                readAny = true;
                rules.AddRange(key.GetValueNames()
                    .Select(name => key.GetValue(name) as string)
                    .Where(value => value is not null)
                    .Select(value => value!));
            }
            return readAny
                ? Judge(rules, programPath, port)
                : LanFirewallVerdict.Unknown;
        }
        catch (Exception ex) when (ex is System.Security.SecurityException
            or UnauthorizedAccessException or IOException)
        {
            return LanFirewallVerdict.Unknown;
        }
    }

    /// <summary>Pure verdict over registry rule strings, tests
    /// pin it. Shape: v2.28|Action=Allow|Active=TRUE|Dir=In|
    /// Protocol=6|LPort=10808|Profile=Private|RA4=LocalSubnet|
    /// App=C:\path\p-xray-p.exe|Name=...| Block wins over allow
    /// at the same coverage, as Windows judges it. Allowed
    /// needs TCP and UDP both covered for this program and
    /// port, remote LocalSubnet or wider, profiles covering
    /// Private and Public (a prompt rule is often Private
    /// only, and a public LAN or hotspot would still block).</summary>
    internal static LanFirewallVerdict Judge(
        IReadOnlyList<string> rules, string programPath, int port)
    {
        var tcp = false;
        var udp = false;
        foreach (var raw in rules)
        {
            var fields = Parse(raw);
            if (fields is null) continue;
            if (!Eq(fields, "Active", "TRUE") ||
                !Eq(fields, "Dir", "In"))
                continue;
            // Absent App is any program: a broad allow covers,
            // a broad block vetoes. Svc restricts to a service
            // host this program is not; AppPkgId and security
            // requirements cannot cover plain guest SOCKS.
            if (Get(fields, "Svc") is not null) continue;
            var app = Get(fields, "App");
            if (app is not null && !string.Equals(app, programPath,
                    StringComparison.OrdinalIgnoreCase))
                continue;
            if (Get(fields, "RPort") is not null ||
                Get(fields, "RPort2_10") is not null)
                continue;
            var protocol = Get(fields, "Protocol");
            var coversTcp = protocol is null or "6" or "256";
            var coversUdp = protocol is null or "17" or "256";
            if (!coversTcp && !coversUdp) continue;
            var lport = Get(fields, "LPort");
            var lportRange = Get(fields, "LPort2_10");
            if ((lport is not null || lportRange is not null) &&
                !(lport is not null && PortCovers(lport, port)) &&
                !(lportRange is not null &&
                  PortCovers(lportRange, port)))
                continue;
            if (Eq(fields, "Action", "Block"))
            {
                // Block wins only at guest coverage: a Domain
                // only block, or one scoped away from the local
                // subnet, does not veto a Private and Public
                // guest road that otherwise stands.
                if (ProfileOverlapsGuest(fields) &&
                    RemoteOverlapsGuest(fields))
                    return LanFirewallVerdict.Blocked;
                continue;
            }
            if (!Eq(fields, "Action", "Allow")) continue;
            if (!RemoteCovers(fields)) continue;
            if (!ProfileCovers(fields)) continue;
            tcp |= coversTcp;
            udp |= coversUdp;
        }
        return tcp && udp
            ? LanFirewallVerdict.Allowed
            : LanFirewallVerdict.Missing;
    }

    private static Dictionary<string, string>? Parse(string raw)
    {
        if (!raw.StartsWith("v2.", StringComparison.Ordinal))
            return null;
        var fields = new Dictionary<string, string>(
            StringComparer.OrdinalIgnoreCase);
        foreach (var part in raw.Split('|'))
        {
            var eq = part.IndexOf('=');
            if (eq <= 0) continue;
            var name = part[..eq];
            var value = part[(eq + 1)..];
            // Repeated fields are union, not last-wins:
            // Profile, RA4 and LPort all repeat. Accumulate.
            fields[name] = fields.TryGetValue(name, out var prior)
                ? prior + "," + value
                : value;
        }
        return fields;
    }

    private static string? Get(
        Dictionary<string, string> fields, string name) =>
        fields.TryGetValue(name, out var value) ? value : null;

    private static bool Eq(
        Dictionary<string, string> fields, string name,
        string want) =>
        string.Equals(Get(fields, name), want,
            StringComparison.OrdinalIgnoreCase);

    // LPort absent means any port. Values are one port, a
    // comma list, or a range like 1024-65535.
    private static bool PortCovers(string? lport, int port)
    {
        if (string.IsNullOrWhiteSpace(lport)) return true;
        foreach (var part in lport.Split(','))
        {
            var text = part.Trim();
            var dash = text.IndexOf('-');
            if (dash > 0 &&
                int.TryParse(text[..dash], out var low) &&
                int.TryParse(text[(dash + 1)..], out var high))
            {
                if (port >= low && port <= high) return true;
            }
            else if (int.TryParse(text, out var single) &&
                     single == port)
                return true;
        }
        return false;
    }

    // The guest bind is IPv4, so RA4 alone decides remote
    // coverage: RA6 LocalSubnet beside a narrow RA4 proves
    // nothing for the guests who actually dial. RA4 absent
    // means any IPv4 remote. LocalSubnet covers the LAN and
    // hotspot guests; a named subnet list is not judged
    // covering, the snapshot address can move.
    private static bool RemoteCovers(
        Dictionary<string, string> fields)
    {
        var ra4 = Get(fields, "RA4");
        return ra4 is null || RemoteListCoversGuest(ra4);
    }

    private static bool RemoteOverlapsGuest(
        Dictionary<string, string> fields) => RemoteCovers(fields);

    private static bool RemoteListCoversGuest(string remote) =>
        remote.Split(',').Any(part =>
            string.Equals(part.Trim(), "LocalSubnet",
                StringComparison.OrdinalIgnoreCase) ||
            part.Trim() is "*" or "Any");

    // Profile absent means all profiles. Present values are
    // names or bitmask values (Domain 1, Private 2, Public 4),
    // repeated fields already accumulated with commas, so the
    // verdict is over the union of every token.
    private static int ProfileBits(
        Dictionary<string, string> fields)
    {
        var profile = Get(fields, "Profile");
        if (string.IsNullOrWhiteSpace(profile)) return 7;
        var bits = 0;
        foreach (var part in profile.Split(','))
        {
            var token = part.Trim();
            if (int.TryParse(token, out var value))
                bits |= value;
            else if (string.Equals(token, "Domain",
                         StringComparison.OrdinalIgnoreCase))
                bits |= 1;
            else if (string.Equals(token, "Private",
                         StringComparison.OrdinalIgnoreCase))
                bits |= 2;
            else if (string.Equals(token, "Public",
                         StringComparison.OrdinalIgnoreCase))
                bits |= 4;
            else if (string.Equals(token, "All",
                         StringComparison.OrdinalIgnoreCase))
                bits |= 7;
        }
        return bits;
    }

    private static bool ProfileCovers(
        Dictionary<string, string> fields)
    {
        var bits = ProfileBits(fields);
        return (bits & 2) != 0 && (bits & 4) != 0;
    }

    private static bool ProfileOverlapsGuest(
        Dictionary<string, string> fields) =>
        (ProfileBits(fields) & 6) != 0;

    /// <summary>Add or replace our two rules through COM.
    /// Elevated helper only; the caller validated the pinned
    /// program path and port. Idempotent: our named rules are
    /// removed first, so a port change replaces instead of
    /// accumulating. Throws with the COM failure named; the
    /// helper reply carries it and the GUI narrates.</summary>
    public static void EnsureRules(string programPath, int port)
    {
        var policyType = Type.GetTypeFromProgID("HNetCfg.FwPolicy2")
            ?? throw new InvalidOperationException(
                "Windows Firewall policy API is not available");
        var ruleType = Type.GetTypeFromProgID("HNetCfg.FWRule")
            ?? throw new InvalidOperationException(
                "Windows Firewall rule API is not available");
        dynamic policy = Activator.CreateInstance(policyType)!;
        try
        {
            // Ours is name plus exact program path, never name
            // alone: a same-name rule for another user or a
            // portable copy is not ours and is never touched,
            // and Rules.Remove(name) would take it too. Add
            // the exact rules first, verify by re-enumeration,
            // then remove stale copies of ours, so no window
            // stands with no rule and no live rule is mutated
            // property by property.
            var exact = ((List<RuleShape>)OurRules(policy, programPath))
                .Where(r => ExactTuple(r, port)).ToList();
            if (!exact.Any(r => r.Protocol == 6))
                AddRule(policy, ruleType, TcpRuleName,
                    6, programPath, port);
            if (!exact.Any(r => r.Protocol == 17))
                AddRule(policy, ruleType, UdpRuleName,
                    17, programPath, port);
            var verified = ((List<RuleShape>)OurRules(policy, programPath))
                .Where(r => ExactTuple(r, port)).ToList();
            if (!verified.Any(r => r.Protocol == 6) ||
                !verified.Any(r => r.Protocol == 17))
                throw new InvalidOperationException(
                    "LAN firewall rules did not verify after add");
            // Duplicate exact copies and stale-port copies of
            // ours go; one exact pair stands. Rules.Remove
            // takes a name alone and would take the kept rule
            // and another path's same-name rule with it, so a
            // doomed copy is first renamed to a unique name
            // only it carries, then removed by that name.
            var keepTcp = false;
            var keepUdp = false;
            foreach (dynamic existing in policy.Rules)
            {
                try
                {
                    string name = existing.Name;
                    string app = existing.ApplicationName ?? "";
                    if (name is not (TcpRuleName or UdpRuleName) ||
                        !string.Equals(app, programPath,
                            StringComparison.OrdinalIgnoreCase))
                        continue;
                    var shape = new RuleShape(
                        name, (int)existing.Protocol,
                        (string?)existing.LocalPorts ?? "",
                        (string?)existing.RemoteAddresses ?? "",
                        (int)existing.Profiles,
                        (bool)existing.Enabled,
                        (int)existing.Direction,
                        (int)existing.Action);
                    var keep = ExactTuple(shape, port) &&
                        (shape.Protocol == 6
                            ? !keepTcp && (keepTcp = true)
                            : !keepUdp && (keepUdp = true));
                    if (!keep)
                    {
                        var doomed = name + " stale " +
                            Guid.NewGuid().ToString("N");
                        existing.Name = doomed;
                        policy.Rules.Remove(doomed);
                    }
                }
                finally
                {
                    Marshal.FinalReleaseComObject(existing);
                }
            }
        }
        finally
        {
            Marshal.FinalReleaseComObject(policy);
        }
    }

    private sealed record RuleShape(
        string Name, int Protocol, string LocalPorts,
        string RemoteAddresses, int Profiles, bool Enabled,
        int Direction, int Action);

    private static List<RuleShape> OurRules(
        dynamic policy, string programPath)
    {
        var ours = new List<RuleShape>();
        foreach (dynamic existing in policy.Rules)
        {
            try
            {
                string name = existing.Name;
                string app = existing.ApplicationName ?? "";
                if (name is TcpRuleName or UdpRuleName &&
                    string.Equals(app, programPath,
                        StringComparison.OrdinalIgnoreCase))
                    ours.Add(new RuleShape(
                        name, (int)existing.Protocol,
                        (string?)existing.LocalPorts ?? "",
                        (string?)existing.RemoteAddresses ?? "",
                        (int)existing.Profiles,
                        (bool)existing.Enabled,
                        (int)existing.Direction,
                        (int)existing.Action));
            }
            finally
            {
                Marshal.FinalReleaseComObject(existing);
            }
        }
        return ours;
    }

    private static bool ExactTuple(RuleShape rule, int port) =>
        rule.Enabled && rule.Direction == 1 && rule.Action == 1 &&
        rule.Profiles == 7 &&
        rule.LocalPorts == port.ToString() &&
        string.Equals(rule.RemoteAddresses, "LocalSubnet",
            StringComparison.OrdinalIgnoreCase);

    private static void AddRule(
        dynamic policy, Type ruleType, string name,
        int protocol, string programPath, int port)
    {
        dynamic rule = Activator.CreateInstance(ruleType)!;
        try
        {
            rule.Name = name;
            rule.Description =
                "WayOut local network sharing guest proxy";
            rule.ApplicationName = programPath;
            rule.Protocol = protocol;
            rule.LocalPorts = port.ToString();
            rule.RemoteAddresses = "LocalSubnet";
            rule.Direction = 1; // NET_FW_RULE_DIR_IN
            rule.Action = 1; // NET_FW_ACTION_ALLOW
            rule.Profiles = 7; // Domain | Private | Public
            rule.Enabled = true;
            policy.Rules.Add(rule);
        }
        finally
        {
            Marshal.FinalReleaseComObject(rule);
        }
    }
}
