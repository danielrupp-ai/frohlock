using System.Text;
using System.Text.Json;
using FrohLock.Core;
using FrohLock.Core.Models;
using FrohLock.Core.Schedule;
using Xunit;

namespace FrohLock.Tests;

/// <summary>
/// Erkennung „signiertes Programm“ (Windows 0.33.0, Roblox Studio). WinVerifyTrust läuft nur auf Windows –
/// hier wird die Signaturprüfung durch einen Fake ersetzt; geprüft werden die Regeln und der Ablauf.
/// </summary>
public sealed class SignedProgramTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "frohlock_signed_" + Guid.NewGuid().ToString("N"));

    public SignedProgramTests() => Directory.CreateDirectory(_root);
    public void Dispose() { try { Directory.Delete(_root, true); } catch { } }

    private static AppException Studio(string mode = "beides") => new()
    {
        Name = "Roblox Studio", Exe = "RobloxStudioBeta.exe", Mode = mode, Match = "signiert",
        Signer = "Roblox Corporation", OriginalFilename = "RobloxStudioBeta.exe", Product = "Roblox Studio",
        Folder = "Roblox", Sha256 = new List<string> { "signiert" }
    };

    private static SignedFileFacts StudioFacts => new()
    {
        SignatureValid = true, SignerCommonName = "Roblox Corporation", SignerOrganization = "Roblox Corporation",
        OriginalFilename = "RobloxStudioBeta.exe", ProductName = "Roblox Studio", FileDescription = "Roblox Studio"
    };

    private static SignedFileFacts PlayerFacts => new()
    {
        SignatureValid = true, SignerCommonName = "Roblox Corporation", SignerOrganization = "Roblox Corporation",
        OriginalFilename = "RobloxPlayerBeta.exe", ProductName = "Roblox", FileDescription = "Roblox"
    };

    private sealed class FakeInspector : ISignedFileInspector
    {
        public Func<string, SignedFileFacts> Answer = _ => SignedFileFacts.Invalid("keine Signatur");
        public int Calls;
        public SignedFileFacts Inspect(string path) { Calls++; return Answer(path); }
    }

    private string Put(string relative, string content = "exe")
    {
        var p = Path.Combine(_root, relative);
        Directory.CreateDirectory(Path.GetDirectoryName(p)!);
        File.WriteAllBytes(p, Encoding.UTF8.GetBytes(content));
        return p;
    }

    // ---------- reine Regeln ----------

    [Fact]
    public void Genuine_studio_matches()
        => Assert.Equal(SignedVerdict.Ok, SignedProgramPolicy.Evaluate(StudioFacts, Studio()));

    [Fact]
    public void Wrong_signer_is_rejected()
    {
        var f = StudioFacts with { SignerCommonName = "Evil Corp", SignerOrganization = "Evil Corp" };
        Assert.Equal(SignedVerdict.SignerMismatch, SignedProgramPolicy.Evaluate(f, Studio()));
        // Nur ähnlich klingend reicht nicht.
        f = StudioFacts with { SignerCommonName = "Roblox Corporation Fan Club", SignerOrganization = "" };
        Assert.Equal(SignedVerdict.SignerMismatch, SignedProgramPolicy.Evaluate(f, Studio()));
    }

    [Fact]
    public void Signer_matches_by_organization_and_ignores_case()
    {
        var f = StudioFacts with { SignerCommonName = "Roblox Code Signing", SignerOrganization = "ROBLOX CORPORATION" };
        Assert.Equal(SignedVerdict.Ok, SignedProgramPolicy.Evaluate(f, Studio()));
    }

    [Fact]
    public void Renamed_player_with_same_signer_is_rejected()
    {
        // RobloxPlayerBeta.exe in RobloxStudioBeta.exe umbenannt: Signatur + Hersteller echt, Originalname verrät es.
        Assert.Equal(SignedVerdict.VersionInfoMismatch, SignedProgramPolicy.Evaluate(PlayerFacts, Studio()));
        // Auch wenn nur der Produkttext geprüft würde.
        var productOnly = Studio(); productOnly.OriginalFilename = "";
        Assert.Equal(SignedVerdict.VersionInfoMismatch, SignedProgramPolicy.Evaluate(PlayerFacts, productOnly));
        // Und selbst ein Player mit „Studio“ irgendwo, aber „Player“ in den Versionsinfos: nie.
        var odd = PlayerFacts with { ProductName = "Roblox Studio Player" };
        Assert.Equal(SignedVerdict.VersionInfoMismatch, SignedProgramPolicy.Evaluate(odd, Studio()));
    }

    [Fact]
    public void Other_roblox_program_is_rejected()
    {
        var launcher = StudioFacts with { OriginalFilename = "RobloxStudioLauncherBeta.exe", ProductName = "Roblox Studio", FileDescription = "Roblox Studio Launcher" };
        Assert.Equal(SignedVerdict.VersionInfoMismatch, SignedProgramPolicy.Evaluate(launcher, Studio()));
    }

    [Fact]
    public void Invalid_or_missing_signature_is_rejected()
    {
        Assert.Equal(SignedVerdict.SignatureInvalid, SignedProgramPolicy.Evaluate(SignedFileFacts.Invalid("0x800B0100"), Studio()));
        Assert.Equal(SignedVerdict.SignatureInvalid, SignedProgramPolicy.Evaluate(StudioFacts with { SignatureValid = false }, Studio()));
        Assert.Equal(SignedVerdict.SignatureInvalid, SignedProgramPolicy.Evaluate(null, Studio()));
    }

    [Fact]
    public void Product_text_alone_matches_when_original_name_is_missing_in_file()
    {
        // Manche Hersteller lassen den Originalnamen leer – dann trägt der Produkttext (Leerzeichen egal).
        var f = StudioFacts with { OriginalFilename = "", ProductName = "RobloxStudio", FileDescription = "RobloxStudio" };
        Assert.Equal(SignedVerdict.Ok, SignedProgramPolicy.Evaluate(f, Studio()));
        // Ohne Produkt in der Regel und ohne Originalname in der Datei -> nein.
        var r = Studio(); r.Product = "";
        Assert.Equal(SignedVerdict.VersionInfoMismatch, SignedProgramPolicy.Evaluate(f, r));
    }

    [Fact]
    public void Incomplete_rule_never_matches()
    {
        var r = Studio(); r.Signer = "";
        Assert.Equal(SignedVerdict.InvalidRule, SignedProgramPolicy.Evaluate(StudioFacts, r));
        r = Studio(); r.OriginalFilename = ""; r.Product = "";
        Assert.Equal(SignedVerdict.InvalidRule, SignedProgramPolicy.Evaluate(StudioFacts, r));
        Assert.False(AppExceptionPolicy.IsEffective(r));
        Assert.True(AppExceptionPolicy.IsEffective(Studio()));
        // Unbekannte künftige Erkennungsart wirkt nicht; alte Einträge ohne Art (Evoluzzer) weiter.
        var future = Studio(); future.Match = "zauberei";
        Assert.False(AppExceptionPolicy.IsEffective(future));
        Assert.True(AppExceptionPolicy.IsEffective(new AppException { Name = "Evoluzzer", Exe = "Evoluzzer.exe", Mode = "beides" }));
    }

    // ---------- Ablauf im ProgramVerifier ----------

    [Fact]
    public void Verifier_accepts_genuine_studio_and_caches_per_file()
    {
        var p = Put(@"Roblox/Versions/version-abc/RobloxStudioBeta.exe");
        var fake = new FakeInspector { Answer = _ => StudioFacts };
        var v = new ProgramVerifier(null, fake);
        Assert.Equal(ProgramVerdict.Ok, v.Verify(p, Studio()).Verdict);
        Assert.True(v.Verify(p, Studio()).Ok);
        Assert.Equal(1, fake.Calls);   // zweite Prüfung aus dem Zwischenspeicher
        // Datei geändert (neue Zeit/Größe) -> neu prüfen.
        File.WriteAllText(p, "neue Version mit anderer Länge");
        File.SetLastWriteTimeUtc(p, DateTime.UtcNow.AddMinutes(1));
        v.Verify(p, Studio());
        Assert.Equal(2, fake.Calls);
    }

    [Fact]
    public void Verifier_rejects_renamed_player_and_bad_signature()
    {
        var p = Put(@"Roblox/Versions/version-abc/RobloxStudioBeta.exe");
        Assert.Equal(ProgramVerdict.VersionInfoMismatch,
            new ProgramVerifier(null, new FakeInspector { Answer = _ => PlayerFacts }).Verify(p, Studio()).Verdict);
        Assert.Equal(ProgramVerdict.SignatureInvalid,
            new ProgramVerifier(null, new FakeInspector()).Verify(p, Studio()).Verdict);
        Assert.Equal(ProgramVerdict.SignerMismatch,
            new ProgramVerifier(null, new FakeInspector { Answer = _ => StudioFacts with { SignerCommonName = "X", SignerOrganization = "Y" } })
                .Verify(p, Studio()).Verdict);
        // Inspektor wirft -> ungültig (im Zweifel nein).
        Assert.Equal(ProgramVerdict.SignatureInvalid,
            new ProgramVerifier(null, new FakeInspector { Answer = _ => throw new IOException("x") }).Verify(p, Studio()).Verdict);
    }

    [Fact]
    public void Transient_failure_is_not_cached()
    {
        var p = Put(@"Roblox/Versions/version-abc/RobloxStudioBeta.exe");
        int n = 0;
        var fake = new FakeInspector { Answer = _ => ++n == 1 ? SignedFileFacts.Invalid("IOException") : StudioFacts };
        var v = new ProgramVerifier(null, fake);
        Assert.False(v.Verify(p, Studio()).Ok);   // Datei gerade gesperrt -> diesmal keine Ausnahme
        Assert.True(v.Verify(p, Studio()).Ok);    // nächste Prüfung neu, nicht aus dem Zwischenspeicher
        // Fester Befund (ungültige Signatur) wird gemerkt.
        var bad = new FakeInspector { Answer = _ => SignedFileFacts.Invalid("0x800B0100") };
        var v2 = new ProgramVerifier(null, bad);
        v2.Verify(p, Studio()); v2.Verify(p, Studio());
        Assert.Equal(1, bad.Calls);
    }

    [Fact]
    public void Verifier_without_signature_check_never_accepts_signed_rule()
    {
        // Ohne Windows-Signaturprüfung (z. B. Fehlkonfiguration) gibt es KEINE Ausnahme – nie nur über den Dateinamen.
        var p = Put(@"Roblox/Versions/version-abc/RobloxStudioBeta.exe");
        Assert.Equal(ProgramVerdict.SignatureInvalid, new ProgramVerifier().Verify(p, Studio()).Verdict);
    }

    [Fact]
    public void File_name_must_still_match()
    {
        // Echte, signierte Studio-Datei unter anderem Namen -> nicht diese Ausnahme (Dateiname ist zusätzliche Bedingung).
        var p = Put(@"x/Spiel.exe");
        var v = new ProgramVerifier(null, new FakeInspector { Answer = _ => StudioFacts });
        Assert.Equal(ProgramVerdict.NameMismatch, v.Verify(p, Studio()).Verdict);
    }

    [Fact]
    public void Old_client_rejects_signed_rule_because_of_hash_marker()
    {
        // So sieht ein 0.32.0-Client den Eintrag: ohne die neuen Felder, nur mit der ungültigen Prüfsummen-Markierung.
        var old = new AppException { Name = "Roblox Studio", Exe = "RobloxStudioBeta.exe", Mode = "beides", Sha256 = new List<string> { "signiert" } };
        var p = Put(@"Roblox/Versions/version-abc/RobloxStudioBeta.exe");
        Assert.Equal(ProgramVerdict.InvalidRule, new ProgramVerifier().Verify(p, old).Verdict);
    }

    [Fact]
    public void Candidate_paths_find_newest_versions_folder()
    {
        var lad = Path.Combine(_root, "lad");
        var older = Path.Combine(lad, "Roblox", "Versions", "version-old", "RobloxStudioBeta.exe");
        var newer = Path.Combine(lad, "Roblox", "Versions", "version-new", "RobloxStudioBeta.exe");
        Directory.CreateDirectory(Path.GetDirectoryName(older)!);
        Directory.CreateDirectory(Path.GetDirectoryName(newer)!);
        File.WriteAllText(older, "a");
        File.WriteAllText(newer, "b");
        File.SetLastWriteTimeUtc(older, DateTime.UtcNow.AddDays(-7));
        File.SetLastWriteTimeUtc(newer, DateTime.UtcNow);
        // Player im selben Versionsordner wird nie Kandidat (anderer Dateiname).
        File.WriteAllText(Path.Combine(lad, "Roblox", "Versions", "version-new", "RobloxPlayerBeta.exe"), "p");

        var list = ProgramVerifier.CandidatePaths(Studio(), lad, null, null);
        Assert.Equal(newer, list[0]);
        Assert.Contains(older, list);
        Assert.DoesNotContain(list, x => x.EndsWith("RobloxPlayerBeta.exe", StringComparison.OrdinalIgnoreCase));

        var found = new ProgramVerifier(null, new FakeInspector { Answer = _ => StudioFacts }).FindInstalled(Studio(), list);
        Assert.True(found.Ok);
        Assert.Equal(newer, found.Path);
    }

    [Fact]
    public void Config_json_round_trip_keeps_new_fields_and_old_shape_still_reads()
    {
        const string json = """
            {"appExceptions":[
              {"name":"Evoluzzer","exe":"Evoluzzer.exe","sha256":["d34d36f3be1a6c49c56525ae86469b92e4f417ddf0b43cf00dd80c385c4b0562"],"mode":"beides"},
              {"name":"Roblox Studio","exe":"RobloxStudioBeta.exe","sha256":["signiert"],"mode":"beides","match":"signiert",
               "signer":"Roblox Corporation","originalFilename":"RobloxStudioBeta.exe","product":"Roblox Studio","folder":"Roblox"}
            ]}
            """;
        var cfg = Json.Deserialize<LockConfig>(json)!;
        var eff = AppExceptionPolicy.Effective(cfg);
        Assert.Equal(2, eff.Count);
        Assert.False(SignedProgramPolicy.IsSignedRule(eff[0]));
        Assert.True(SignedProgramPolicy.IsSignedRule(eff[1]));
        Assert.Equal("Roblox Corporation", eff[1].Signer);
        Assert.Equal("Roblox", eff[1].Folder);
    }
}
