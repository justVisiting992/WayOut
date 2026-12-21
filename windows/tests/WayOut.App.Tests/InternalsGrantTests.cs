// SPDX-License-Identifier: AGPL-3.0-only
// Internals grant seam: this suite drives WayOut.App
// internals, so the grant must stand in the built App
// assembly, declared in its csproj and enumerated by the
// static gate. App.Tests gets no Engine or Windows grant:
// it uses no internals there, and an unused grant would
// widen the internal surface for nothing.
using System.Reflection;
using System.Runtime.CompilerServices;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class InternalsGrantTests
{
    [Fact]
    public void AppGrantsAppTestsOnly()
    {
        var grants = typeof(AppController).Assembly
            .GetCustomAttributes<InternalsVisibleToAttribute>()
            .Select(a => a.AssemblyName)
            .ToList();
        Assert.Equal(new[] { "WayOut.App.Tests" }, grants);
    }
}
