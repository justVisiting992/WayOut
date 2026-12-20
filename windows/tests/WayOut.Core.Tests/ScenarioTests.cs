// Shared scenario suite, ported names and rules from the Android tests
// (GhostEntryGuardTest, DeadMemoryGuardTest, ListSeedTest, CountriesTest).
// Brain tests before brain code: these fail until M1 ports the brain.
// The identical scenarios.json drives the Android side; drift is a red test.
using Xunit;
namespace WayOut.Core.Tests;
public class ScenarioTests
{
    [Fact] public void GhostNeedsClusterEntryDeadAndOutsideAlive() => Assert.Fail("M1: brain not ported yet");
    [Fact] public void UnknownOutsideDefersNeverGhosts() => Assert.Fail("M1: brain not ported yet");
    [Fact] public void ClusterGuardBoundaries() => Assert.Fail("M1: brain not ported yet");
    [Fact] public void MemoryCommitOnlyPast4096() => Assert.Fail("M1: brain not ported yet");
    [Fact] public void SniRotationKnownMci() => Assert.Fail("M1: brain not ported yet");
}
