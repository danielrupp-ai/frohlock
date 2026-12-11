namespace FrohLock.Core.Models;

/// <summary>
/// Eine Programm-Ausnahme aus der signierten Konfiguration (Windows, ab 0.31.0).
/// Bewusst nur Zeichenketten: ein unbekannter Wert darf die Konfiguration nie unlesbar machen –
/// er wirkt einfach nicht (<see cref="Schedule.AppExceptionPolicy"/>).
/// </summary>
public sealed class AppException
{
    /// <summary>Anzeigename, z. B. „Evoluzzer“.</summary>
    public string Name { get; set; } = "";

    /// <summary>Dateiname der Programmdatei, z. B. „Evoluzzer.exe“ (ohne Pfad, Groß/Klein egal).</summary>
    public string Exe { get; set; } = "";

    /// <summary>
    /// Erlaubte SHA-256-Prüfsummen der Programmdatei (hex). Leer = nur der Dateiname zählt.
    /// Der Installationsort liegt im Benutzerordner (vom Kind beschreibbar) – die Prüfsumme ist der Schutz
    /// gegen ein fremdes, umbenanntes Programm.
    /// </summary>
    public List<string>? Sha256 { get; set; } = new();

    /// <summary>„offen“ (wirkt nicht), „sperre“ (auch in der Sperre), „zeit“ (zählt nicht), „beides“.</summary>
    public string Mode { get; set; } = "offen";

    // ---- Ab 0.33.0: Erkennung über die Signatur statt über Prüfsummen (z. B. Roblox Studio, das sich ständig selbst
    // aktualisiert). Ältere Clients kennen diese Felder nicht; der Server schickt für solche Einträge zusätzlich eine
    // ungültige Prüfsummen-Markierung („signiert“) mit, damit ein alter Client den Eintrag als unvollständig ablehnt
    // (statt nur den Dateinamen zu prüfen).

    /// <summary>Art der Erkennung: leer/„pruefsumme“ = Dateiname + SHA-256 (wie bisher), „signiert“ = Authenticode-Signatur.</summary>
    public string? Match { get; set; }

    /// <summary>Bei „signiert“: erwarteter Signierer (Zertifikat CN oder O), z. B. „Roblox Corporation“.</summary>
    public string? Signer { get; set; }

    /// <summary>Bei „signiert“: erwarteter Originaldateiname aus den (signierten) Versionsinfos, z. B. „RobloxStudioBeta.exe“.</summary>
    public string? OriginalFilename { get; set; }

    /// <summary>Bei „signiert“ (optional): Produktname oder Dateibeschreibung muss das enthalten, z. B. „Roblox Studio“.</summary>
    public string? Product { get; set; }

    /// <summary>
    /// Optional: Hersteller-Ordner für die Suche nach der Installation mit wechselnden Versionsordnern,
    /// z. B. „Roblox“ -> %LOCALAPPDATA%\Roblox\Versions\version-…\&lt;exe&gt;.
    /// </summary>
    public string? Folder { get; set; }
}
