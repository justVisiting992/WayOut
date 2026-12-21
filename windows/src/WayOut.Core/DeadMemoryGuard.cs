// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Port of Android DeadMemoryGuard.kt (outage cluster guard).
/// A round testing at least 5 distinct configs, proving zero, all
/// failing, brands nobody dead: that shape reads as a road outage,
/// not five dead exits. One proved chain (a country rejection still
/// proves traffic crossed) brands failures as before. Rounds under
/// the minimum behave exactly as before. Cancelled rounds brand
/// nobody. Pure and stateless; protects dead-candidate memory only,
/// it does not classify a ghost or restart an entry.
/// </summary>
public static class DeadMemoryGuard
{
    /// <summary>Bettbox cluster minimum: 5 distinct nodes.</summary>
    public const int ClusterMinDistinct = BrainConstants.ClusterGuardMinDistinct;

    /// <summary>
    /// True when this round's failures may enter dead-candidate memory.
    /// Inputs are distinct counts from one batch round; proved includes
    /// country rejections. False brands nobody from the round; it does
    /// not clear memory branded by earlier, honest rounds.
    /// </summary>
    public static bool ShouldBrandFailures(
        int distinctTested,
        int proved,
        int distinctFailed,
        bool cancelled)
    {
        if (cancelled) return false;
        if (proved > 0) return true;
        bool allFailCluster =
            distinctTested >= ClusterMinDistinct &&
            distinctFailed >= ClusterMinDistinct;
        return !allFailCluster;
    }
}
