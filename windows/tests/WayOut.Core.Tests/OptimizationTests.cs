// SPDX-License-Identifier: AGPL-3.0-only
// Optimization batch 17 to 23 (overnight audit 2026-12-21),
// engine slice: buffered decisive log with duplicate thinning
// and redaction fast path, list parse cache, verify-once core
// cache, readiness poll. Pure shapes and loopback only.
using System.Net;
using System.Net.Sockets;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class OptimizationTests
{
    private static DirectoryInfo TempDir() => Directory.CreateDirectory(
        Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));

    [Fact]
    public void RoutineLinesBatchUntilIncidentFlushes()
    {
        var dir = TempDir();
        try
        {
            var path = Path.Combine(dir.FullName, "wayout.log");
            using var log = new DecisiveLog(path);
            // First routine line flushes (no flush yet), the next
            // distinct one inside the interval batches.
            log.Info("xray", "first routine line");
            log.Info("xray", "second routine line");
            var before = File.Exists(path) ? File.ReadAllText(path) : "";
            Assert.Contains("first routine line", before, StringComparison.Ordinal);
            Assert.DoesNotContain("second routine line", before, StringComparison.Ordinal);
            // An incident flushes the batch ahead of itself: the
            // verdict line is never in the file without its tail.
            log.Incident("xray", ("problem", "test-incident"));
            var after = File.ReadAllText(path);
            Assert.Contains("second routine line", after, StringComparison.Ordinal);
            Assert.True(
                after.IndexOf("second routine line", StringComparison.Ordinal)
                < after.IndexOf("test-incident", StringComparison.Ordinal));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public void IdenticalRoutineLinesThinToACount()
    {
        var dir = TempDir();
        try
        {
            var path = Path.Combine(dir.FullName, "wayout.log");
            using (var log = new DecisiveLog(path))
            {
                for (var i = 0; i < 5; i++)
                {
                    log.Info("aether", "retrying the same filtered road");
                }
                log.Info("aether", "a different fact");
            }
            var text = File.ReadAllText(path);
            var occurrences = text.Split("retrying the same filtered road").Length - 1;
            Assert.Equal(1, occurrences);
            Assert.Contains("repeated 4 more times", text, StringComparison.Ordinal);
            Assert.Contains("a different fact", text, StringComparison.Ordinal);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public void DisposeFlushesTheBatch()
    {
        var dir = TempDir();
        try
        {
            var path = Path.Combine(dir.FullName, "wayout.log");
            using (var log = new DecisiveLog(path))
            {
                log.Info("chain", "standing line");
                log.Info("chain", "batched tail line");
            }
            Assert.Contains("batched tail line",
                File.ReadAllText(path), StringComparison.Ordinal);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public void RedactionFastPathKeepsEveryShape()
    {
        // Plain routine line survives whole.
        Assert.Equal("xray started pid=1234 level=info",
            DecisiveLog.Redact("xray started pid=1234 level=info"));
        // Each credential shape still redacts when its trigger
        // is present, including the query-only key and id forms
        // and a non-config scheme carrying userinfo.
        var cases = new[]
        {
            "vless://uuidsecret@example.com:443#remark",
            "id 123e4567-e89b-12d3-a456-426614174000 seen",
            "ftp://user:passsecret@example.com/file",
            "Authorization: Bearer bearersecret123",
            "https://example.com/sub?id=idsecret&x=1",
            "https://example.com/sub?key=keysecret&x=1",
            """{"uuid":"uuidjsonsecret","token":"tokenjsonsecret"}""",
            "core said shortId: shortsecret",
            "token=abcdefghijklmnopqrstuvwxyz0123456789ABCD",
        };
        foreach (var text in cases)
        {
            var redacted = DecisiveLog.Redact(text);
            Assert.DoesNotContain("secret", redacted, StringComparison.Ordinal);
            Assert.DoesNotContain("123e4567", redacted, StringComparison.Ordinal);
        }
        // Escape removal joining fragments into a credential
        // shape runs the full chain, never the fast path.
        var joined = DecisiveLog.Redact("pa\u001b[31mssword=joinedsecret");
        Assert.DoesNotContain("joinedsecret", joined, StringComparison.Ordinal);
        Assert.DoesNotContain("\u001b", joined, StringComparison.Ordinal);
    }

    [Fact]
    public async Task ListParseCacheServesUnchangedFileOnce()
    {
        var dir = TempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            // 1000 distinct lines plus 500 exact duplicates: the
            // parser must see each distinct line once, not 1500.
            var lines = Enumerable.Range(0, 1000)
                .Select(i => $"vless://host{i}.example.com:443")
                .Concat(Enumerable.Range(0, 500)
                    .Select(i => $"vless://host{i}.example.com:443"));
            File.WriteAllLines(cache, lines);
            var parseCalls = 0;
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(null),
                line =>
                {
                    parseCalls++;
                    return line.StartsWith("vless://", StringComparison.Ordinal);
                });
            var first = await bootstrap.LoadAsync();
            Assert.Equal(1000, first.Lines.Count);
            Assert.Equal(1000, parseCalls);
            // Same size and mtime: served from the parse cache,
            // the parser does not run again.
            var second = await bootstrap.LoadAsync();
            Assert.Equal(1000, second.Lines.Count);
            Assert.Equal(1000, parseCalls);
            Assert.Same(first.Lines, second.Lines);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public void VerifyCoreCachesAPassBySizeAndMtime()
    {
        var dir = TempDir();
        try
        {
            var core = Path.Combine(dir.FullName, "core.bin");
            var bytes = new byte[8192];
            if (OperatingSystem.IsWindows())
            {
                bytes[0] = (byte)'M';
                bytes[1] = (byte)'Z';
                BitConverter.GetBytes(64).CopyTo(bytes, 0x3C);
                bytes[64] = (byte)'P';
                bytes[65] = (byte)'E';
                BitConverter.GetBytes((ushort)0x8664).CopyTo(bytes, 68);
            }
            else
            {
                bytes[0] = 0x7F;
                bytes[1] = (byte)'E';
                bytes[2] = (byte)'L';
                bytes[3] = (byte)'F';
            }
            File.WriteAllBytes(core, bytes);
            if (!OperatingSystem.IsWindows())
            {
                File.SetUnixFileMode(core,
                    UnixFileMode.UserRead | UnixFileMode.UserExecute);
            }
            Assert.True(EngineFolders.VerifyCore(core));
            // Same size, same mtime, ruined magic: the cached
            // pass stands, which is the named limit of the key.
            var stamp = File.GetLastWriteTimeUtc(core);
            bytes[0] = 0;
            bytes[1] = 0;
            File.WriteAllBytes(core, bytes);
            File.SetLastWriteTimeUtc(core, stamp);
            Assert.True(EngineFolders.VerifyCore(core));
            // A size move re-verifies and now refuses.
            File.AppendAllText(core, "x");
            Assert.False(EngineFolders.VerifyCore(core));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task WaitForPortSeesALateListenerAndRefusesADeadPort()
    {
        var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        var port = ((IPEndPoint)probe.LocalEndpoint).Port;
        probe.Stop();
        Assert.False(await ChainSupervisor.WaitForPortAsync(
            port, TimeSpan.FromMilliseconds(300)));
        var listener = new TcpListener(IPAddress.Loopback, port);
        var late = Task.Run(async () =>
        {
            await Task.Delay(120);
            listener.Start();
        });
        try
        {
            Assert.True(await ChainSupervisor.WaitForPortAsync(
                port, TimeSpan.FromSeconds(5)));
        }
        finally
        {
            await late;
            listener.Stop();
        }
    }
}
