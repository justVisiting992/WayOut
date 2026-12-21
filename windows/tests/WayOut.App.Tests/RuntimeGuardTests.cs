// SPDX-License-Identifier: AGPL-3.0-only
// Overnight runtime guard contracts: core-death recovery bound,
// terminal shell validation, settings concurrent save.
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class RuntimeGuardTests
{
    [Fact]
    public void CoreDeathRecoveryIsBoundedWithoutTraffic()
    {
        Assert.True(AppController.CoreDeathRecoveryAllowed(0));
        Assert.True(AppController.CoreDeathRecoveryAllowed(1));
        Assert.False(AppController.CoreDeathRecoveryAllowed(2));
        Assert.False(AppController.CoreDeathRecoveryAllowed(5));
    }

    [Fact]
    public void TerminalShellValidationKeepsKnownShellsOnly()
    {
        foreach (var shell in new[]
                 { "PowerShell", "Cmd", "GitBash", "Wsl" })
        {
            var settings = new Settings { TerminalShell = shell };
            settings.Validate();
            Assert.Equal(shell, settings.TerminalShell);
        }
        var broken = new Settings { TerminalShell = "fish" };
        broken.Validate();
        Assert.Equal("PowerShell", broken.TerminalShell);
    }
}
