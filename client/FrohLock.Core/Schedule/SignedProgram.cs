using FrohLock.Core.Models;

namespace FrohLock.Core.Schedule;

/// <summary>
/// Was die Prüfung einer Programmdatei über ihre Authenticode-Signatur ergeben hat (Windows: WinVerifyTrust +
/// signierte Versionsinfos). Die Versionsinfos liegen in der PE-Datei und sind von der Signatur mit abgedeckt –
/// sie zählen aber nur, wenn <see cref="SignatureValid"/> wahr ist.
/// </summary>
public sealed record SignedFileFacts
{
    /// <summary>Signatur gültig, Kette vertrauenswürdig, nicht widerrufen (soweit offline prüfbar).</summary>
    public bool SignatureValid { get; init; }
    /// <summary>Grund, wenn nicht gültig (z. B. „keine Signatur“, „0x800B0100“).</summary>
    public string Error { get; init; } = "";
    /// <summary>Zertifikat des Signierers: Common Name (CN).</summary>
    public string SignerCommonName { get; init; } = "";
    /// <summary>Zertifikat des Signierers: Organisation (O).</summary>
    public string SignerOrganization { get; init; } = "";
    public string OriginalFilename { get; init; } = "";
    public string ProductName { get; init; } = "";
    public string FileDescription { get; init; } = "";

    public static SignedFileFacts Invalid(string error) => new() { SignatureValid = false, Error = error };

    /// <summary>Kurzform fürs Protokoll (nur Angaben aus der Datei, nichts über das Kind).</summary>
    public string Describe()
        => SignatureValid
            ? $"signiert von „{(SignerCommonName.Length > 0 ? SignerCommonName : SignerOrganization)}“, Originalname „{OriginalFilename}“, Produkt „{ProductName}“, Beschreibung „{FileDescription}“"
            : $"Signatur ungültig ({(Error.Length > 0 ? Error : "unbekannt")})";
}

/// <summary>Liest Signatur + signierte Versionsinfos einer Datei. Auf Windows: WinVerifyTrust; in Tests: Fake.</summary>
public interface ISignedFileInspector
{
    /// <summary>Darf nie werfen – jeder Fehler ergibt <see cref="SignedFileFacts.Invalid"/>.</summary>
    SignedFileFacts Inspect(string path);
}

/// <summary>Ergebnis der Regelprüfung für eine signierte Datei.</summary>
public enum SignedVerdict
{
    Ok,
    /// <summary>Ausnahme nicht vollständig (Signierer fehlt, weder Originalname noch Produkt angegeben).</summary>
    InvalidRule,
    /// <summary>Keine/ungültige/widerrufene Signatur oder Prüfung nicht möglich.</summary>
    SignatureInvalid,
    /// <summary>Gültig signiert, aber von jemand anderem.</summary>
    SignerMismatch,
    /// <summary>Richtiger Signierer, aber anderes Programm (z. B. umbenannter Roblox-Player).</summary>
    VersionInfoMismatch
}

/// <summary>
/// Reine Regeln für die Erkennung „signiertes Programm“ (Windows 0.33.0, Daniel 12.12.2026: Roblox Studio soll bei
/// Renat und Danyil nicht zur Bildschirmzeit zählen – das Roblox-Spiel selbst bleibt ganz normal gesperrt).
/// Treffer NUR, wenn ALLES stimmt: gültige Signatur, Signierer (CN oder O) = Vorgabe, und die signierten
/// Versionsinfos passen (Originaldateiname gleich und/oder Produktname/Beschreibung enthält den Produkttext).
/// Zusätzlich hart: Steht irgendwo in den Versionsinfos „Player“, ist es nie ein Treffer – derselbe Hersteller
/// signiert auch das Spiel (RobloxPlayerBeta.exe), und das darf auf keinen Fall durchrutschen.
/// Im Zweifel: kein Treffer.
/// </summary>
public static class SignedProgramPolicy
{
    public const string MatchSigned = "signiert";
    public const string MatchHash = "pruefsumme";

    /// <summary>Ist der Eintrag einer mit Erkennung über die Signatur?</summary>
    public static bool IsSignedRule(AppException? rule)
        => rule is not null && string.Equals((rule.Match ?? "").Trim(), MatchSigned, StringComparison.OrdinalIgnoreCase);

    /// <summary>Ist ein „signiert“-Eintrag vollständig (Signierer + Originalname oder Produkt)?</summary>
    public static bool RuleComplete(AppException? rule)
        => IsSignedRule(rule)
           && Clean(rule!.Signer).Length >= 2
           && (ProgramVerifier.IsValidExeName(rule.OriginalFilename) || Norm(rule.Product).Length >= 3);

    private static string Clean(string? s) => (s ?? "").Trim();

    /// <summary>Vergleichsform: klein, ohne Leerzeichen/Bindestriche/Unterstriche („Roblox Studio“ = „RobloxStudio“).</summary>
    public static string Norm(string? s)
        => new string((s ?? "").Where(c => !char.IsWhiteSpace(c) && c != '-' && c != '_').ToArray()).ToLowerInvariant();

    public static SignedVerdict Evaluate(SignedFileFacts? facts, AppException? rule)
    {
        if (!RuleComplete(rule)) return SignedVerdict.InvalidRule;
        if (facts is null || !facts.SignatureValid) return SignedVerdict.SignatureInvalid;

        string signer = Clean(rule!.Signer);
        bool signerOk = Eq(facts.SignerCommonName, signer) || Eq(facts.SignerOrganization, signer);
        if (!signerOk) return SignedVerdict.SignerMismatch;

        // Harte Sperre für das Spiel: „Player“ in irgendeiner Versionsangabe -> nie.
        if (new[] { facts.OriginalFilename, facts.ProductName, facts.FileDescription }.Any(v => Norm(v).Contains("player")))
            return SignedVerdict.VersionInfoMismatch;

        bool wantOriginal = ProgramVerifier.IsValidExeName(rule.OriginalFilename);
        string wantProduct = Norm(rule.Product);
        bool originalOk = wantOriginal && Eq(facts.OriginalFilename, rule.OriginalFilename!);
        bool productOk = wantProduct.Length >= 3
                         && (Norm(facts.ProductName).Contains(wantProduct) || Norm(facts.FileDescription).Contains(wantProduct));

        // Weicht der Originalname ab (und ist in der Datei überhaupt einer gesetzt), ist es ein anderes Programm –
        // dann hilft auch ein passender Produkttext nicht.
        if (wantOriginal && !originalOk && Clean(facts.OriginalFilename).Length > 0 && !LooksLikeSameProgram(facts.OriginalFilename, rule.OriginalFilename!))
            return SignedVerdict.VersionInfoMismatch;

        return originalOk || productOk ? SignedVerdict.Ok : SignedVerdict.VersionInfoMismatch;
    }

    /// <summary>
    /// Toleranz für Hersteller, die den Originalnamen ohne „.exe“ oder ohne „Beta“ eintragen
    /// („RobloxStudioBeta“ / „RobloxStudio.exe“ für „RobloxStudioBeta.exe“). Kein „enthält“ – nur diese zwei Formen.
    /// </summary>
    private static bool LooksLikeSameProgram(string actual, string wanted)
    {
        static string Stem(string s)
        {
            var n = Norm(s);
            if (n.EndsWith(".exe", StringComparison.Ordinal)) n = n[..^4];
            if (n.EndsWith("beta", StringComparison.Ordinal)) n = n[..^4];
            return n;
        }
        var a = Stem(actual);
        return a.Length >= 3 && a == Stem(wanted);
    }

    private static bool Eq(string? a, string b) => string.Equals(Clean(a), Clean(b), StringComparison.OrdinalIgnoreCase);
}
