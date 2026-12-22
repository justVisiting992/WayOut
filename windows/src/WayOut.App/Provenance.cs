// SPDX-License-Identifier: AGPL-3.0-only
// Provenance passport, Windows half of the Android batch. It only
// states facts: upstream project, source, license, build and the
// signing identity of this exe. A different signer is neutral
// information for a legitimate fork, never a gate, never a
// punishment, and no function changes with the answer.
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace WayOut.App;

public sealed record ProvenanceInfo(
    string Upstream,
    string SourceUrl,
    string License,
    string BuildVersion,
    string SigningIdentity,
    string SigningFingerprint,
    bool OfficialSigner);

public static class Provenance
{
    public const string UpstreamName = "WayOut";
    public const string SourceUrl =
        "https://github.com/justVisiting992/WayOut";
    public const string LicenseId = "AGPL-3.0-only";

    // Donation destinations live in Donations.cs, behind the
    // About donation card. Provenance states signing facts
    // only and carries no donation road of its own.

    // Public pin from scripts/pins.env, verified after signing in
    // CI. This is the self-signed WayOut certificate, like the APK.
    public const string OfficialCertificateSha256 =
        "25D0120899E7CD76359640B28B96D318A706B7410C49B33719422AE1FC9EAADA";
    public const string OfficialCertificateThumbprint =
        "DAD78353F97A01A148D2535BC1A61E78FF3CA0B6";

    public static bool IsOfficialFingerprint(string? fingerprint) =>
        Normalize(fingerprint) == OfficialCertificateSha256;

    public static string Normalize(string? fingerprint) =>
        new((fingerprint ?? "")
            .Where(Uri.IsHexDigit)
            .Select(char.ToUpperInvariant)
            .ToArray());

    // Android About Build row: VERSION_NAME (commit12). The
    // commit rides InformationalVersion after +, stamped by
    // package-windows.ps1 like Android BUILD_COMMIT. A build
    // without a hex commit stamp shows the version alone,
    // never an invented commit.
    public static string BuildDisplay(string? informational)
    {
        var raw = (informational ?? "").Trim();
        var plus = raw.IndexOf('+');
        var version = UpdateCheck.NormalizeVersion(
            plus >= 0 ? raw[..plus] : raw);
        if (plus < 0) return version;
        var commit = raw[(plus + 1)..].Trim();
        return commit.Length >= 12 && commit.All(Uri.IsHexDigit)
            ? version + " (" + commit[..12].ToLowerInvariant() + ")"
            : version;
    }

    public static ProvenanceInfo Read()
    {
        var version = BuildDisplay(Assembly.GetExecutingAssembly()
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()
            ?.InformationalVersion);
        var fingerprint = CurrentExeCertificateSha256();
        var official = IsOfficialFingerprint(fingerprint);
        return new ProvenanceInfo(
            UpstreamName,
            SourceUrl,
            LicenseId,
            version,
            official ? "Official WayOut signing identity"
                : fingerprint.Length == 0
                    ? "Unsigned or unreadable signing identity"
                    : "Different signing identity",
            fingerprint,
            official);
    }

    private static string CurrentExeCertificateSha256()
    {
        try
        {
            var path = Environment.ProcessPath ??
                Assembly.GetExecutingAssembly().Location;
            if (string.IsNullOrWhiteSpace(path) || !File.Exists(path))
                return "";
            // Authenticode road: LoadCertificateFromFile reads a
            // plain cert file and would never recognize the
            // signed exe itself.
#pragma warning disable SYSLIB0057 // signed-file road has no loader replacement
            using var certificate = new X509Certificate2(
                X509Certificate.CreateFromSignedFile(path));
#pragma warning restore SYSLIB0057
            return Convert.ToHexString(
                certificate.GetCertHash(HashAlgorithmName.SHA256));
        }
        catch (Exception ex) when (ex is CryptographicException
            or IOException or UnauthorizedAccessException
            or PlatformNotSupportedException)
        {
            return "";
        }
    }

    public static string BuildStamp()
    {
        try
        {
            var info = FileVersionInfo.GetVersionInfo(
                Environment.ProcessPath ?? "");
            var product = info.ProductVersion?.Trim();
            return string.IsNullOrWhiteSpace(product)
                ? UpdateCheck.CurrentVersion()
                : product;
        }
        catch
        {
            return UpdateCheck.CurrentVersion();
        }
    }
}
