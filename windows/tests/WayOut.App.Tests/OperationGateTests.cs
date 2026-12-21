// SPDX-License-Identifier: AGPL-3.0-only
// Operation gate tests: the registry Disconnect uses to cancel
// gated operations, and the pure verdicts beside it in
// AppController (spare expiry, queued core death, // refusal, entry offset debounce). Static roads only: whether
// a live UAC prompt, helper or chain honours the token is
// Windows device proof, not unit proof.
using System.Runtime.InteropServices;
using WayOut.App;
using WayOut.Engine;
using Xunit;

namespace WayOut.App.Tests;

public class OperationGateTests
{
    [Fact]
    public void CancelAllCancelsEveryRegisteredOperation()
    {
        var gate = new OperationGate();
        var first = gate.Register();
        var second = gate.Register();
        Assert.Equal(2, gate.LiveCount);
        gate.CancelAll();
        Assert.True(first.IsCancellationRequested);
        Assert.True(second.IsCancellationRequested);
        gate.Unregister(first);
        gate.Unregister(second);
        Assert.Equal(0, gate.LiveCount);
    }

    [Fact]
    public void UnregisterDisposesAndSecondCallIsHarmless()
    {
        var gate = new OperationGate();
        var operation = gate.Register();
        var token = operation.Token;
        gate.Unregister(operation);
        Assert.Equal(0, gate.LiveCount);
        // Disposed source: Cancel throws, which is the
        // observable proof Dispose ran. Token.Register does not
        // throw on a disposed uncancelled source in .NET 10.
        Assert.Throws<ObjectDisposedException>(
            () => operation.Cancel());
        Assert.False(token.IsCancellationRequested);
        gate.Unregister(operation);
        gate.CancelAll();
    }

    [Fact]
    public void CancelAllAfterUnregisterDoesNotThrow()
    {
        var gate = new OperationGate();
        var done = gate.Register();
        var live = gate.Register();
        gate.Unregister(done);
        gate.CancelAll();
        Assert.True(live.IsCancellationRequested);
        gate.Unregister(live);
    }

    [Fact]
    public void SpareExpiresAfterAndroidReprobeBound()
    {
        Assert.Equal(300_000, AppController.SpareReprobeMs);
        Assert.False(AppController.SpareVerificationExpired(
            verifiedAtMs: 1_000_000, nowMs: 1_000_000));
        Assert.False(AppController.SpareVerificationExpired(
            verifiedAtMs: 1_000_000,
            nowMs: 1_000_000 + AppController.SpareReprobeMs));
        Assert.True(AppController.SpareVerificationExpired(
            verifiedAtMs: 1_000_000,
            nowMs: 1_000_000 + AppController.SpareReprobeMs + 1));
        // No stamp is no verification: never swapped in.
        Assert.True(AppController.SpareVerificationExpired(
            verifiedAtMs: 0, nowMs: 1_000_000));
    }

    [Fact]
    public void QueuedCoreDeathOnlyFatalWhenStillConnectedAndDead()
    {
        Assert.True(AppController.CoreDeathStillFatal(
            connected: true, ChainState.Stopped));
        Assert.True(AppController.CoreDeathStillFatal(
            connected: true, ChainState.Failed));
        // The operation recovered the chain: drop the event.
        Assert.False(AppController.CoreDeathStillFatal(
            connected: true, ChainState.Running));
        Assert.False(AppController.CoreDeathStillFatal(
            connected: true, ChainState.Starting));
        Assert.False(AppController.CoreDeathStillFatal(
            connected: true, ChainState.Stopping));
        // Already disconnected or torn down: no double teardown.
        Assert.False(AppController.CoreDeathStillFatal(
            connected: false, ChainState.Stopped));
    }

}
