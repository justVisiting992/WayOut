// SPDX-License-Identifier: AGPL-3.0-only
// Same-signer trust between the GUI and its elevated helper.
//
// The founded road is equality, not a pinned fingerprint: the
// official build is self-signed (pins.env), a legitimate fork
// signs with its own certificate, and a development build is
// unsigned. In every shape the helper that gets elevated must
// carry exactly the GUI's signing identity, and the GUI the
// helper serves must carry exactly the helper's. A swapped
// helper in a user-writable portable folder, signed by nobody
// or by a stranger, refuses before any UAC prompt; a swapped
// GUI refuses in the helper before a byte is read.
//
// Signer extraction alone proves nothing about the file bytes,
// so a signed file also passes WinVerifyTrust: the signature
// hash must verify. Self-signed reads CERT_E_UNTRUSTEDROOT,
// which is the expected chain verdict for our certificate and
// the only non-zero verdict accepted; hash mismatch, no
// signature and every other verdict refuse.
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace WayOut.Windows;

public static class SignerTrust
{
    // CERT_E_UNTRUSTEDROOT: signature valid, chain ends at a
    // root no authority vouches for. The self-signed road.
    internal const int CertEUntrustedRoot = unchecked((int)0x800B0109);

    /// <summary>Pure decision, tests pin it: both unsigned is
    /// the development shape and passes; exactly one signed
    /// refuses; both signed pass only with equal signer
    /// fingerprints and a verifying signature on both.</summary>
    internal static bool Decide(
        string? selfSigner, string? otherSigner,
        bool selfSignatureValid, bool otherSignatureValid)
    {
        if (selfSigner is null || otherSigner is null)
            return selfSigner is null && otherSigner is null;
        return selfSignatureValid && otherSignatureValid &&
            string.Equals(selfSigner, otherSigner,
                StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>True when both files carry the same signing
    /// identity under Decide. Off Windows there is no
    /// Authenticode road and no elevation either; the path
    /// and PID legs still stand there.</summary>
    public static bool SameSigner(string selfPath, string otherPath)
    {
        if (!OperatingSystem.IsWindows())
            return true;
        var self = SignerSha256(selfPath);
        var other = SignerSha256(otherPath);
        return Decide(self, other,
            self is null || SignatureVerifies(selfPath),
            other is null || SignatureVerifies(otherPath));
    }

    private static string? SignerSha256(string path)
    {
        try
        {
            if (!File.Exists(path))
                return null;
#pragma warning disable SYSLIB0057 // signed-file road, as Provenance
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
            return null;
        }
    }

    private static bool SignatureVerifies(string path)
    {
        // WINTRUST_ACTION_GENERIC_VERIFY_V2
        var action = new Guid(
            "00AAC56B-CD44-11d0-8CC2-00C04FC295EE");
        var fileInfo = new WinTrustFileInfo
        {
            CbStruct = (uint)Marshal.SizeOf<WinTrustFileInfo>(),
            FilePath = path,
        };
        var filePtr = Marshal.AllocHGlobal(
            Marshal.SizeOf<WinTrustFileInfo>());
        try
        {
            Marshal.StructureToPtr(fileInfo, filePtr, false);
            var data = new WinTrustData
            {
                CbStruct = (uint)Marshal.SizeOf<WinTrustData>(),
                UiChoice = 2, // WTD_UI_NONE
                RevocationChecks = 0, // WTD_REVOKE_NONE
                UnionChoice = 1, // WTD_CHOICE_FILE
                File = filePtr,
                StateAction = 1, // WTD_STATEACTION_VERIFY
            };
            var dataPtr = Marshal.AllocHGlobal(
                Marshal.SizeOf<WinTrustData>());
            try
            {
                Marshal.StructureToPtr(data, dataPtr, false);
                var verdict = WinVerifyTrust(
                    IntPtr.Zero, ref action, dataPtr);
                // Close the state handle whatever the verdict.
                data = Marshal.PtrToStructure<WinTrustData>(dataPtr);
                data.StateAction = 2; // WTD_STATEACTION_CLOSE
                Marshal.StructureToPtr(data, dataPtr, false);
                WinVerifyTrust(IntPtr.Zero, ref action, dataPtr);
                return verdict == 0 ||
                    verdict == CertEUntrustedRoot;
            }
            finally
            {
                Marshal.FreeHGlobal(dataPtr);
            }
        }
        catch (Exception ex) when (ex is DllNotFoundException
            or EntryPointNotFoundException)
        {
            return false;
        }
        finally
        {
            Marshal.DestroyStructure<WinTrustFileInfo>(filePtr);
            Marshal.FreeHGlobal(filePtr);
        }
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WinTrustFileInfo
    {
        public uint CbStruct;
        [MarshalAs(UnmanagedType.LPWStr)]
        public string FilePath;
        public IntPtr FileHandle;
        public IntPtr KnownSubject;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WinTrustData
    {
        public uint CbStruct;
        public IntPtr PolicyCallbackData;
        public IntPtr SipClientData;
        public uint UiChoice;
        public uint RevocationChecks;
        public uint UnionChoice;
        public IntPtr File;
        public uint StateAction;
        public IntPtr StateData;
        public IntPtr UrlReference;
        public uint ProvFlags;
        public uint UiContext;
        public IntPtr SignatureSettings;
    }

    [DllImport("wintrust.dll", ExactSpelling = true)]
    private static extern int WinVerifyTrust(
        IntPtr hwnd, ref Guid actionId, IntPtr data);
}
