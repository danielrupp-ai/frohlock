using FrohLock.Core.Schedule;

namespace FrohLock.Core.Ipc;

/// <summary>
/// Nachrichten über den Named Pipe zwischen Dienst (Server) und Session-Agent (Client).
/// Zeilenbasiert JSON. Der Agent fragt Status ab und meldet PIN-Versuche;
/// die PIN-Prüfung selbst passiert im Dienst (LocalSystem), nicht im Nutzerprozess.
/// </summary>
public enum IpcKind
{
    GetStatus,        // Agent -> Dienst: aktuellen Sperrzustand erfragen
    StatusReply,      // Dienst -> Agent
    SubmitPin,        // Agent -> Dienst: PIN-Versuch (nur zur Prüfung, nie gespeichert im Agent)
    PinResult,        // Dienst -> Agent
    AgentAlive,       // Agent -> Dienst: Heartbeat (Watchdog)
    RequestLock,      // Agent -> Dienst: erzwinge Sperre (z. B. Overlay ausgehebelt)
    AgentCrashReport, // Agent -> Dienst: letzter Absturz des Overlays (Reason = Fehlertext), fürs Protokoll
    BypassReport,     // Agent -> Dienst: Sperrbildschirm deckte nicht alles ab (Reason = Befund), fürs Protokoll
    CheckProgram,     // Agent -> Dienst: ist Prozess ForegroundPid das geprüfte Ausnahme-Programm (und jetzt erlaubt)?
    LaunchProgram,    // Agent -> Dienst: geprüften Pfad des Ausnahme-Programms holen (nur in passender Sperre)
    VerifyPinGate     // Setup -> Dienst (ab 0.34.0): PIN für Einrichtung/Deinstallation prüfen + protokollieren (Place)
}

public sealed class IpcMessage
{
    public IpcKind Kind { get; set; }
    public string? Pin { get; set; }
    public bool Locked { get; set; }
    public string Reason { get; set; } = "";
    public bool Success { get; set; }
    public int UnlockMinutes { get; set; }
    public long ServerTimeUnix { get; set; }
    public int PinFailuresRemaining { get; set; }
    /// <summary>Minuten bis zum nächsten Sperrbeginn (für die Schlafenszeit-Erinnerung), -1 = keine.</summary>
    public int MinutesUntilLock { get; set; } = -1;
    /// <summary>„PIN vergessen?"-Adresse (Server + /forgot), auf dem Sperrbildschirm anzeigbar.</summary>
    public string ForgotUrl { get; set; } = "";

    // Für die Benutzer-/Status-Übersicht (read-only Anzeige):
    public string ScheduleSummary { get; set; } = "";  // Sperrzeiten heute, menschenlesbar
    public int UsageMinutes { get; set; }               // heute genutzt
    public int BudgetMinutes { get; set; }              // heutiges Tageslimit (0 = keins)
    public bool Configured { get; set; }                // ist FrohLock eingerichtet (PIN gesetzt)?
    /// <summary>Von wann bis wann heute genutzt wurde (für die Zeitleiste).</summary>
    public List<UsageSegmentView> UsageSegments { get; set; } = new();
    /// <summary>Offene Auszeit in Sekunden (Countdown) und wie oft gestört wurde.</summary>
    public long PenaltySeconds { get; set; }
    public int PenaltyCount { get; set; }
    public int PenaltyTotalMinutes { get; set; }
    /// <summary>Dienst -> Agent (ab 0.34.0): PIN-Sperre nach falscher PIN – PIN-Feld zu, nur Eltern-App gibt frei.</summary>
    public bool PinLockout { get; set; }
    /// <summary>Dienst -> Agent: Minuten der PIN-Sperre laut Einstellung (für den Text „2 Stunden Pause“).</summary>
    public int PinPenaltyMinutes { get; set; }
    /// <summary>Dienst -> Agent/Setup (PinResult): Ergebnis des PIN-Versuchs (PinAttemptResult als Text).</summary>
    public string PinOutcome { get; set; } = "";
    /// <summary>Setup -> Dienst (VerifyPinGate): Ort des Versuchs („Einrichtung“ / „Deinstallation“).</summary>
    public string Place { get; set; } = "";

    // Agent -> Dienst (mit AgentAlive): Bildschirmzustand der Sitzung. Nur bei Bildschirm AN,
    // Deckel offen (oder externem Bildschirm) und entsperrter Windows-Sitzung zählt Bildschirmzeit.
    public bool DisplayOn { get; set; } = true;
    public bool LidOpen { get; set; } = true;
    /// <summary>Läuft ein externer Monitor/Fernseher? Dann zählt es auch bei zugeklapptem Deckel.</summary>
    public bool ExternalDisplay { get; set; }
    /// <summary>Eigene Aufzeichnung des Overlays: wann war der Bildschirm an (letzte 24 h)? Für das Nachzählen.</summary>
    public List<MinuteRange>? ScreenOnMinutes { get; set; }
    public bool SessionLocked { get; set; }
    /// <summary>Windows-Sitzung, in der der Sperrbildschirm läuft (Agent -> Dienst). Nur die AKTIVE Sitzung zählt als Lebenszeichen.</summary>
    public int SessionId { get; set; } = -1;
    /// <summary>Ist der Sperrbildschirm gerade eingeblendet und hat er den Vordergrund?</summary>
    public bool LockVisible { get; set; }
    public bool ForegroundOurs { get; set; }

    /// <summary>Mit BypassReport: true = Warnung für die Eltern (⚠), false = reine Diagnose.</summary>
    public bool Alert { get; set; }
    /// <summary>Mit BypassReport: Fremdfenster kommt trotz Minimieren immer wieder -> Dienst soll die Sitzung trennen.</summary>
    public bool Escalate { get; set; }

    // ---- Ausnahme-Programm (ab 0.31.0) ----
    // Agent -> Dienst (GetStatus/CheckProgram): Prozess-Kennung des Vordergrundfensters (0 = eigenes/keins).
    // Der Agent meldet NUR, welches Fenster vorn ist – Pfad und Prüfsumme prüft der Dienst selbst.
    public int ForegroundPid { get; set; }
    /// <summary>true = diese Meldung ist die Vordergrund-Meldung des Sperrbildschirms (nicht die Status-Übersicht).</summary>
    public bool ReportsForeground { get; set; }
    /// <summary>Agent -> Dienst (LaunchProgram/GetStatus): %LOCALAPPDATA% des Kindes – nur Suchort, geprüft wird die Datei.</summary>
    public string LocalAppData { get; set; } = "";

    /// <summary>Dienst -> Agent: Die Sperre erlaubt ein Ausnahme-Programm („🎮 … spielen“ zeigen).</summary>
    public bool ExceptionAllowed { get; set; }
    public string ExceptionName { get; set; } = "";
    /// <summary>Dienst -> Agent: Programm gefunden und Prüfsumme stimmt.</summary>
    public bool ExceptionInstalled { get; set; }
    /// <summary>Dienst -> Agent: geprüfte Prozess-Kennung, die JETZT im Vordergrund sein darf (0 = keine).</summary>
    public int ExceptionForegroundPid { get; set; }
    /// <summary>Dienst -> Agent: das Vordergrund-Programm zählt gerade nicht (Zeit-Anzeige „🎮 … – zählt nicht“).</summary>
    public bool ExceptionUncounted { get; set; }
    /// <summary>Dienst -> Agent (LaunchProgram): geprüfter Pfad zum Starten.</summary>
    public string ProgramPath { get; set; } = "";

    // ---- Mehrere Ausnahme-Programme (ab 0.33.0, z. B. Evoluzzer + Roblox Studio) ----
    /// <summary>Dienst -> Agent: alle in dieser Sperre anbietbaren Programme (je ein Knopf).</summary>
    public List<ExceptionProgramInfo>? ExceptionPrograms { get; set; }
    /// <summary>Dienst -> Agent (GetStatus/CheckProgram): Name des geprüften Vordergrund-Programms.</summary>
    public string ExceptionForegroundName { get; set; } = "";
    /// <summary>Agent -> Dienst (LaunchProgram): welches Programm der Knopf starten soll (leer = das erste).</summary>
    public string ProgramName { get; set; } = "";
}

/// <summary>Ein in der Sperre anbietbares Ausnahme-Programm (Anzeigename, Knopftext, installiert + geprüft?).</summary>
public sealed class ExceptionProgramInfo
{
    public string Name { get; set; } = "";
    public string Label { get; set; } = "";
    public bool Installed { get; set; }
}
