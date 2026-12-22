// SPDX-License-Identifier: AGPL-3.0-only
// Deep-inspection fixes: same-signer helper trust decision.
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class DeepInspectionSignerTests
{
    [Fact]
    public void SameSignerDecisionTable()
    {
        // Development shape: both unsigned passes.
        Assert.True(SignerTrust.Decide(null, null, true, true));
        // Exactly one signed refuses either way.
        Assert.False(SignerTrust.Decide("AA", null, true, true));
        Assert.False(SignerTrust.Decide(null, "AA", true, true));
        // Equal signer, both signatures verify: passes,
        // official or fork alike.
        Assert.True(SignerTrust.Decide("AA", "aa", true, true));
        // Different signer refuses.
        Assert.False(SignerTrust.Decide("AA", "BB", true, true));
        // Equal signer but a tampered file refuses.
        Assert.False(SignerTrust.Decide("AA", "AA", true, false));
        Assert.False(SignerTrust.Decide("AA", "AA", false, true));
    }
}
