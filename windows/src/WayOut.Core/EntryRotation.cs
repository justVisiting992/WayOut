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
