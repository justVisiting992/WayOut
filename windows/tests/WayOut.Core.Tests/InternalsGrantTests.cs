// SPDX-License-Identifier: AGPL-3.0-only
// Internals grant seam: this suite drives WayOut.Engine
// internals, so the grant must stand in the built Engine
// assembly, declared in its csproj and enumerated by the
// static gate. A dropped grant fails here by name instead
// of as a scatter of inaccessible-type errors.
using System.Reflection;
using System.Runtime.CompilerServices;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class InternalsGrantTests
{
    [Fact]
    public void EngineGrantsCoreTests()
    {
        var grants = typeof(AetherArguments).Assembly
            .GetCustomAttributes<InternalsVisibleToAttribute>()
            .Select(a => a.AssemblyName)
            .ToList();
        Assert.Contains("WayOut.Core.Tests", grants);
        Assert.Contains("WayOut.Windows.Tests", grants);
    }
}
