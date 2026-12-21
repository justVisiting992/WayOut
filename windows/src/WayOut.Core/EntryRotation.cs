// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>Carrier identity, Android AetherSupervisor.Carrier type strings.</summary>
public enum Carrier
{
    H2,
    H3Stun,
}

public static class CarrierNames
{
    public static string Type(this Carrier carrier) =>
        carrier == Carrier.H2 ? "h2" : "h3-stun";

    public static Carrier Other(this Carrier carrier) =>
        carrier == Carrier.H2 ? Carrier.H3Stun : Carrier.H2;
}

/// <summary>
/// SNI and fingerprint rotation order, ported from the plan-building
/// half of Android AetherSupervisor (snIsFor, fingerprintsFor, addPlan
/// filters). The supervisor owns spawning and budgets; this decides
/// order and admissibility only.
///
/// Rules: non-MCI order is BrainConstants.SniOrder with the learned
/// winner fronted. Known MCI fronts grok.com on h2 and www.chess.com
/// on h3, even over a learned name, learned second. A prescribed name
/// the ghost evidence demoted is not re-fronted; it keeps its natural
/// place until decay or an RX-proven commit restores it. A demoted
/// winner name fronts nothing. Fingerprints rotate in Patt's five
/// order with the learned winner first; IR-MCI never chrome, and a
/// ghost-condemned name never re-enters the incident plan, deep pass
/// included. h2 and h3 test equally, no priority: ordering here is
/// per carrier, the caller alternates carriers attempt by attempt.
/// </summary>
public static class EntryRotation
{
    public static List<string> SnisFor(
        Carrier carrier,
        string? learnedSni,
        bool knownMci,
        bool winnerNameDemoted = false,
        bool prescribedSniDemoted = false)
    {
        var list = BrainConstants.SniOrder.ToList();
        if (!winnerNameDemoted && learnedSni is not null && list.Remove(learnedSni))
        {
            list.Insert(0, learnedSni);
        }
        if (knownMci)
        {
            string prescribed = carrier == Carrier.H2
                ? BrainConstants.KnownMciH2LeadSni
                : BrainConstants.KnownMciH3LeadSni;
            if (!prescribedSniDemoted)
            {
                list.Remove(prescribed);
                list.Insert(0, prescribed);
            }
        }
        return list;
    }

    public static List<string> FingerprintsFor(
        string? learnedFingerprint,
        bool winnerNameDemoted = false)
    {
        var list = BrainConstants.Fingerprints.ToList();
        if (!winnerNameDemoted && learnedFingerprint is not null &&
            list.Remove(learnedFingerprint))
        {
            list.Insert(0, learnedFingerprint);
        }
        return list;
    }

    /// <summary>Rotation with the IR-MCI chrome exclusion applied.</summary>
    public static List<string> AllowedFingerprints(
        string? learnedFingerprint,
        bool knownMci,
        bool winnerNameDemoted = false)
    {
        var list = FingerprintsFor(learnedFingerprint, winnerNameDemoted);
        if (knownMci) list.Remove(BrainConstants.IrMciNeverFingerprint);
        return list;
    }

    /// <summary>
    /// One selection probe round inside an attempt, seconds. The
    /// controller's probe timeout is this round; the quick budget
    /// below is built from it so plan and caller cannot drift.
    /// </summary>
    public const int ProbeRoundSeconds = 10;

    /// <summary>
    /// Quick-pass attempt budget, seconds: the silent-scan cut
    /// plus one probe round. A silent attempt is cut at the
    /// BrainConstants silent-scan window and retested once across
    /// it, then the rotation moves on; a flat 45 second maturation
    /// per attempt reached only about 13 of 80 combinations inside
    /// the whole-start ceiling. The deep pass below retests the
    /// leading combinations at the full no-evidence budget, so a
    /// quick refusal is a deferral, never a final verdict on a
    /// name, the Android quick and deep shape.
    /// </summary>
    public const int QuickAttemptBudgetSeconds =
        BrainConstants.SilentScanCutSeconds + ProbeRoundSeconds;

    /// <summary>
    /// One planned entry attempt in rotation order. Pass 0 is the
    /// quick pass over every combination, pass 1 the deep retest
    /// of the leading combinations. BudgetSeconds is the attempt
    /// maturation budget before the rotation moves on.
    /// </summary>
    public sealed record PlannedAttempt(
        Carrier Carrier, string Sni, string Fingerprint,
        int Pass = 0, int BudgetSeconds =
            BrainConstants.PositiveEvidenceLeadCapSeconds);

    /// <summary>
    /// The maturation budget one attempt earns. Positive evidence
    /// (traffic proved through the chain, a country rejection
    /// above all) earns the lead cap: the entry carries, so it is
    /// not rotated away on the silent window. Silence earns the
    /// planned budget, quick or deep.
    /// </summary>
    public static int AttemptBudgetSeconds(
        PlannedAttempt attempt, bool positiveEvidence) =>
        positiveEvidence
            ? Math.Max(attempt.BudgetSeconds,
                BrainConstants.PositiveEvidenceLeadCapSeconds)
            : attempt.BudgetSeconds;

    /// <summary>
    /// The full attempt plan: every SNI paired with every allowed
    /// fingerprint on each carrier, carriers alternating attempt by
    /// attempt (h2 and h3 equal, no priority). Pairing is a Latin
    /// rotation, not the old diagonal that only ever reached the
    /// first four names of each list: within the first SNI-list
    /// length of attempts on a carrier every SNI and every
    /// fingerprint has appeared, and later cycles shift the
    /// fingerprint offset so all pairs are eventually reached.
    /// First attempt per carrier is lead SNI with lead fingerprint.
    /// After the quick pass, a deep pass retests the leading two
    /// SNIs with the leading two fingerprints per carrier at the
    /// full no-evidence budget, carriers alternating, the Android
    /// deep shape. A ghost-condemned name never re-enters the
    /// plan, deep pass included, and chrome never enters a known
    /// MCI plan.
    /// </summary>
    public static List<PlannedAttempt> Plan(
        Carrier firstCarrier,
        string? learnedSni = null,
        string? learnedFingerprint = null,
        bool knownMci = false,
        GhostEntryGuard.Avoidance? avoidance = null) =>
        PlanCore(
            firstCarrier,
            carrier => (learnedSni, learnedFingerprint, false, false),
            knownMci,
            avoidance ?? GhostEntryGuard.Avoidance.Empty);

    /// <summary>
    /// One carrier's learned winner as the plan reads it: the
    /// winner SNI and fingerprint, whether ghost evidence demoted
    /// that winner name, and whether it demoted the prescribed
    /// MCI lead name. The caller reads these from the learned
    /// store; this file owns only what they do to the order.
    /// </summary>
    public sealed record LearnedCarrier(
        string? Sni,
        string? Fingerprint,
        bool WinnerDemoted = false,
        bool PrescribedDemoted = false);

    /// <summary>
    /// The plan from per-network learned memory: each carrier's
    /// own winner SNI and fingerprint lead that carrier, a
    /// ghost-demoted winner fronts nothing, and a demoted
    /// prescribed MCI lead is not re-fronted.
    /// </summary>
    public static List<PlannedAttempt> Plan(
        Carrier firstCarrier,
        Func<Carrier, LearnedCarrier?> learnedFor,
        bool knownMci,
        GhostEntryGuard.Avoidance? avoidance = null) =>
        PlanCore(
            firstCarrier,
            carrier => learnedFor(carrier) is { } learned
                ? (learned.Sni, learned.Fingerprint,
                   learned.WinnerDemoted, learned.PrescribedDemoted)
                : (null, null, false, false),
            knownMci,
            avoidance ?? GhostEntryGuard.Avoidance.Empty);

    /// <summary>
    /// Android MCI classification, copied: the registered PLMN
    /// 43211 is IR-MCI exactly; the operator name is the fallback
    /// for a road that does not report a code. Only the boolean
    /// leaves here, never the name.
    /// </summary>
    public static bool IsMciOperator(string? operatorCode, string? operatorName)
    {
        if ((operatorCode ?? "").Trim() == "43211") return true;
        var name = (operatorName ?? "").Trim();
        return name.Contains("mci", StringComparison.OrdinalIgnoreCase)
            || name.Contains("hamrah", StringComparison.OrdinalIgnoreCase)
            || name.Contains("همراه اول", StringComparison.Ordinal);
    }

    private static List<PlannedAttempt> PlanCore(
        Carrier firstCarrier,
        Func<Carrier, (string? Sni, string? Fingerprint,
            bool WinnerDemoted, bool PrescribedDemoted)> learnedFor,
        bool knownMci,
        GhostEntryGuard.Avoidance avoidance)
    {
        // Android AetherSupervisor plan, exact: lead combinations
        // alternate carrier attempt by attempt (top fingerprint
        // over top two names, second fingerprint over top name),
        // remaining combinations fingerprint-major interleaving
        // carriers per name, deep pass leading two by two at the
        // full attempt budget. Lead budget 60s, deep 120s; silent
        // attempts end far sooner on the evidence windows the
        // controller reads from Aether output (12s no candidate,
        // 45s no evidence), so a refused hello never burns 60.
        var other = firstCarrier.Other();
        var snis = new Dictionary<Carrier, List<string>>();
        var fingerprints = new Dictionary<Carrier, List<string>>();
        foreach (var carrier in new[] { Carrier.H2, Carrier.H3Stun })
        {
            var (learnedSni, learnedFingerprint, winnerDemoted,
                prescribedDemoted) = learnedFor(carrier);
            snis[carrier] = SnisFor(
                carrier, learnedSni, knownMci,
                winnerDemoted, prescribedDemoted);
            fingerprints[carrier] = AllowedFingerprints(
                learnedFingerprint, knownMci, winnerDemoted);
        }
        var plan = new List<PlannedAttempt>();
        var planned = new HashSet<(Carrier, string, string)>();
        void AddPlan(Carrier carrier, string fingerprint, string sni,
            int pass, int budgetSeconds)
        {
            if (!AttemptAllowed(
                    avoidance, carrier, sni, fingerprint, knownMci))
                return;
            if (pass == 0 && !planned.Add((carrier, fingerprint, sni)))
                return;
            plan.Add(new PlannedAttempt(
                carrier, sni, fingerprint, pass, budgetSeconds));
        }
        List<(string Fingerprint, string Sni)> LeadCombos(Carrier carrier) =>
        [
            (fingerprints[carrier][0], snis[carrier][0]),
            (fingerprints[carrier][0], snis[carrier][1]),
            (fingerprints[carrier][1], snis[carrier][0]),
        ];
        var leadA = LeadCombos(firstCarrier);
        var leadB = LeadCombos(other);
        for (var i = 0; i < leadA.Count; i++)
        {
            AddPlan(firstCarrier, leadA[i].Fingerprint, leadA[i].Sni,
                0, BrainConstants.PositiveEvidenceLeadCapSeconds);
            AddPlan(other, leadB[i].Fingerprint, leadB[i].Sni,
                0, BrainConstants.PositiveEvidenceLeadCapSeconds);
        }
        // Android grid reads the lead carrier's fingerprint order
        // for both carriers; copied exact.
        foreach (var fingerprint in fingerprints[firstCarrier])
        {
            for (var i = 0; i < snis[firstCarrier].Count; i++)
            {
                AddPlan(firstCarrier, fingerprint,
                    snis[firstCarrier][i], 0,
                    BrainConstants.PositiveEvidenceLeadCapSeconds);
                if (i < snis[other].Count)
                    AddPlan(other, fingerprint, snis[other][i], 0,
                        BrainConstants.PositiveEvidenceLeadCapSeconds);
            }
        }
        var deepA = fingerprints[firstCarrier].Take(2)
            .SelectMany(fp => snis[firstCarrier].Take(2)
                .Select(sni => (Fingerprint: fp, Sni: sni))).ToList();
        var deepB = fingerprints[other].Take(2)
            .SelectMany(fp => snis[other].Take(2)
                .Select(sni => (Fingerprint: fp, Sni: sni))).ToList();
        for (var i = 0; i < deepA.Count; i++)
        {
            AddPlan(firstCarrier, deepA[i].Fingerprint, deepA[i].Sni,
                1, BrainConstants.DeepPassSeconds);
            if (i < deepB.Count)
                AddPlan(other, deepB[i].Fingerprint, deepB[i].Sni,
                    1, BrainConstants.DeepPassSeconds);
        }
        return plan;
    }

    private static List<PlannedAttempt> Interleave(
        List<PlannedAttempt> first, List<PlannedAttempt> second)
    {
        var plan = new List<PlannedAttempt>();
        for (var i = 0; i < Math.Max(first.Count, second.Count); i++)
        {
            if (i < first.Count) plan.Add(first[i]);
            if (i < second.Count) plan.Add(second[i]);
        }
        return plan;
    }

    /// <summary>
    /// One attempt's admissibility, the two addPlan filters: a
    /// ghost-condemned name is out for this incident, and chrome is
    /// out on a known MCI road. The blocked SNI is out everywhere.
    /// </summary>
    public static bool AttemptAllowed(
        GhostEntryGuard.Avoidance avoidance,
        Carrier carrier,
        string sni,
        string fingerprint,
        bool knownMci)
    {
        if (sni == BrainConstants.BlockedSni) return false;
        if (knownMci && fingerprint == BrainConstants.IrMciNeverFingerprint) return false;
        return GhostEntryGuard.PlanAllowed(avoidance, carrier.Type(), sni, fingerprint);
    }
}
