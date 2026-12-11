using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using System.Security.Cryptography.X509Certificates;
using FrohLock.Core.Schedule;

namespace FrohLock.Service.Interop;

/// <summary>
/// Prüft die Authenticode-Signatur einer Programmdatei mit WinVerifyTrust (Kette gültig, Widerruf soweit offline
/// aus dem Zwischenspeicher prüfbar – kein Netzzugriff) und liest Signierer + Versionsinfos. Die Datei wird dabei
/// so geöffnet, dass sie währenddessen weder geändert noch umbenannt/ersetzt werden kann. Jeder Fehler ergibt
/// „ungültig“ (im Zweifel keine Ausnahme).
/// </summary>
[SupportedOSPlatform("windows")]
internal sealed class AuthenticodeInspector : ISignedFileInspector
{
    public SignedFileFacts Inspect(string path)
    {
        try
        {
            // Lesen erlaubt, Schreiben/Löschen/Umbenennen gesperrt, solange wir prüfen.
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            var handle = fs.SafeFileHandle.DangerousGetHandle();

            // 1) Mit Widerrufsprüfung nur aus dem Zwischenspeicher (offline).
            uint rc = Verify(path, handle, revocation: true, out var facts);
            if (rc == 0) return WithVersionInfo(path, facts!);
            if (rc == CRYPT_E_REVOKED) return SignedFileFacts.Invalid("Zertifikat widerrufen");

            // 2) Widerruf offline nicht feststellbar -> Signatur + Kette ohne Widerruf prüfen.
            if (rc is CERT_E_REVOCATION_FAILURE or CRYPT_E_REVOCATION_OFFLINE or CRYPT_E_NO_REVOCATION_CHECK)
            {
                uint rc2 = Verify(path, handle, revocation: false, out facts);
                if (rc2 == 0) return WithVersionInfo(path, facts!);
                return SignedFileFacts.Invalid(Code(rc2));
            }
            return SignedFileFacts.Invalid(rc == TRUST_E_NOSIGNATURE ? "keine Signatur" : Code(rc));
        }
        catch (Exception ex)
        {
            return SignedFileFacts.Invalid(ex.GetType().Name);
        }
    }

    private static string Code(uint rc) => $"0x{rc:X8}";

    private static SignedFileFacts WithVersionInfo(string path, SignedFileFacts facts)
    {
        // Die Versionsinfos stecken in der (signierten) PE-Datei; die Datei ist noch gegen Austausch gesperrt.
        var vi = FileVersionInfo.GetVersionInfo(path);
        return facts with
        {
            OriginalFilename = (vi.OriginalFilename ?? "").Trim(),
            ProductName = (vi.ProductName ?? "").Trim(),
            FileDescription = (vi.FileDescription ?? "").Trim()
        };
    }

    private static uint Verify(string path, IntPtr hFile, bool revocation, out SignedFileFacts? facts)
    {
        facts = null;
        var fileInfo = new WINTRUST_FILE_INFO
        {
            cbStruct = (uint)Marshal.SizeOf<WINTRUST_FILE_INFO>(),
            pcwszFilePath = path,
            hFile = hFile,
            pgKnownSubject = IntPtr.Zero
        };
        IntPtr pFile = Marshal.AllocHGlobal(Marshal.SizeOf<WINTRUST_FILE_INFO>());
        Marshal.StructureToPtr(fileInfo, pFile, false);
        var data = new WINTRUST_DATA
        {
            cbStruct = (uint)Marshal.SizeOf<WINTRUST_DATA>(),
            dwUIChoice = WTD_UI_NONE,
            fdwRevocationChecks = revocation ? WTD_REVOKE_WHOLECHAIN : WTD_REVOKE_NONE,
            dwUnionChoice = WTD_CHOICE_FILE,
            pFile = pFile,
            dwStateAction = WTD_STATEACTION_VERIFY,
            dwProvFlags = WTD_CACHE_ONLY_URL_RETRIEVAL | (revocation ? WTD_REVOCATION_CHECK_CHAIN_EXCLUDE_ROOT : WTD_REVOCATION_CHECK_NONE)
        };
        var action = WINTRUST_ACTION_GENERIC_VERIFY_V2;
        try
        {
            uint rc = unchecked((uint)WinVerifyTrust(INVALID_HANDLE_VALUE, ref action, ref data));
            if (rc == 0) facts = SignerOf(data.hWVTStateData);
            if (rc == 0 && facts is null) return TRUST_E_NOSIGNATURE;
            return rc;
        }
        finally
        {
            data.dwStateAction = WTD_STATEACTION_CLOSE;
            try { WinVerifyTrust(INVALID_HANDLE_VALUE, ref action, ref data); } catch { }
            Marshal.DestroyStructure<WINTRUST_FILE_INFO>(pFile);
            Marshal.FreeHGlobal(pFile);
        }
    }

    /// <summary>Signierer-Zertifikat der (primären) Signatur aus dem Prüfzustand.</summary>
    private static SignedFileFacts? SignerOf(IntPtr stateData)
    {
        if (stateData == IntPtr.Zero) return null;
        IntPtr prov = WTHelperProvDataFromStateData(stateData);
        if (prov == IntPtr.Zero) return null;
        IntPtr sgnr = WTHelperGetProvSignerFromChain(prov, 0, false, 0);
        if (sgnr == IntPtr.Zero) return null;
        IntPtr provCert = WTHelperGetProvCertFromChain(sgnr, 0);
        if (provCert == IntPtr.Zero) return null;
        // CRYPT_PROVIDER_CERT { DWORD cbStruct; PCCERT_CONTEXT pCert; ... } -> pCert liegt nach Ausrichtung bei IntPtr.Size.
        IntPtr certContext = Marshal.ReadIntPtr(provCert, IntPtr.Size);
        if (certContext == IntPtr.Zero) return null;
        using var cert = new X509Certificate2(certContext);   // dupliziert den Kontext
        string cn = cert.GetNameInfo(X509NameType.SimpleName, false) ?? "";
        string org = "";
        foreach (var rdn in cert.SubjectName.EnumerateRelativeDistinguishedNames())
        {
            if (rdn.HasMultipleElements) continue;
            if (rdn.GetSingleElementType().Value == "2.5.4.10") { org = rdn.GetSingleElementValue() ?? ""; break; }
        }
        return new SignedFileFacts { SignatureValid = true, SignerCommonName = cn.Trim(), SignerOrganization = org.Trim() };
    }

    // ---- WinTrust ----
    private static readonly IntPtr INVALID_HANDLE_VALUE = new(-1);
    private static readonly Guid WINTRUST_ACTION_GENERIC_VERIFY_V2 = new("00AAC56B-CD44-11d0-8CC2-00C04FC295EE");
    private const uint WTD_UI_NONE = 2;
    private const uint WTD_REVOKE_NONE = 0;
    private const uint WTD_REVOKE_WHOLECHAIN = 1;
    private const uint WTD_CHOICE_FILE = 1;
    private const uint WTD_STATEACTION_VERIFY = 1;
    private const uint WTD_STATEACTION_CLOSE = 2;
    private const uint WTD_REVOCATION_CHECK_NONE = 0x10;
    private const uint WTD_REVOCATION_CHECK_CHAIN_EXCLUDE_ROOT = 0x80;
    private const uint WTD_CACHE_ONLY_URL_RETRIEVAL = 0x1000;

    private const uint TRUST_E_NOSIGNATURE = 0x800B0100;
    private const uint CERT_E_REVOCATION_FAILURE = 0x800B010E;
    private const uint CRYPT_E_REVOKED = 0x80092010;
    private const uint CRYPT_E_NO_REVOCATION_CHECK = 0x80092012;
    private const uint CRYPT_E_REVOCATION_OFFLINE = 0x80092013;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WINTRUST_FILE_INFO
    {
        public uint cbStruct;
        [MarshalAs(UnmanagedType.LPWStr)] public string pcwszFilePath;
        public IntPtr hFile;
        public IntPtr pgKnownSubject;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WINTRUST_DATA
    {
        public uint cbStruct;
        public IntPtr pPolicyCallbackData;
        public IntPtr pSIPClientData;
        public uint dwUIChoice;
        public uint fdwRevocationChecks;
        public uint dwUnionChoice;
        public IntPtr pFile;
        public uint dwStateAction;
        public IntPtr hWVTStateData;
        public IntPtr pwszURLReference;
        public uint dwProvFlags;
        public uint dwUIContext;
        public IntPtr pSignatureSettings;
    }

    [DllImport("wintrust.dll", ExactSpelling = true, SetLastError = false)]
    private static extern int WinVerifyTrust(IntPtr hwnd, ref Guid pgActionID, ref WINTRUST_DATA pWVTData);

    [DllImport("wintrust.dll", ExactSpelling = true)]
    private static extern IntPtr WTHelperProvDataFromStateData(IntPtr hStateData);

    [DllImport("wintrust.dll", ExactSpelling = true)]
    private static extern IntPtr WTHelperGetProvSignerFromChain(IntPtr pProvData, uint idxSigner,
        [MarshalAs(UnmanagedType.Bool)] bool fCounterSigner, uint idxCounterSigner);

    [DllImport("wintrust.dll", ExactSpelling = true)]
    private static extern IntPtr WTHelperGetProvCertFromChain(IntPtr pSgnr, uint idxCert);
}
