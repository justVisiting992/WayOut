// SPDX-License-Identifier: AGPL-3.0-only
// Internals grant seams: this suite drives WayOut.Engine
// and WayOut.Windows internals, so both grants must stand
// in the built assemblies, declared in their csprojs and
// enumerated by the static gate. The Windows grant once
// hid as an assembly attribute in WfpKillSwitch.cs; it
// lives in WayOut.Windows.csproj now, like every grant.
using System.Reflection;
using System.Runtime.CompilerServices;
using WayOut.Engine;
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class InternalsGrantTests
{
    [Fact]
    public void EngineAndWindowsGrantWindowsTests()
    {
        var engineGrants = typeof(AetherArguments).Assembly
            .GetCustomAttributes<InternalsVisibleToAttribute>()
            .Select(a => a.AssemblyName)
            .ToList();
        Assert.Contains("WayOut.Windows.Tests", engineGrants);
        var windowsGrants = typeof(WfpException).Assembly
            .GetCustomAttributes<InternalsVisibleToAttribute>()
            .Select(a => a.AssemblyName)
            .ToList();
        Assert.Equal(
            new[] { "WayOut.Windows.Tests" }, windowsGrants);
    }
}
