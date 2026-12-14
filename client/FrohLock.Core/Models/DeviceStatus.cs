using FrohLock.Core.Schedule;

namespace FrohLock.Core.Models;

/// <summary>Status, den der Client im Heartbeat an den Server meldet.</summary>
public sealed class DeviceStatus
{
    public string DeviceId { get; set; } = "";
    public string AppVersion { get; set; } = "";
    public long ConfigVersion { get; set; }
    public bool CurrentlyLocked { get; set; }
    public long TrustedTimeUnix { get; set; }
    public long TrustedTimeAgeSeconds { get; set; }
    public string LockReason { get; set; } = "";
    public int PinFailuresToday { get; set; }
    public long LastBootUnix { get; set; }

    // Tages-Gesamtnutzung / Limit.
    /// <summary>NUR die Zeit dieses Geräts (der Server addiert die Geräte eines Kindes selbst).</summary>
    public int UsageMinutesToday { get; set; }
    /// <summary>Gemeinsames Tageskonto: Minuten der anderen Geräte, die hier fürs Limit mitzählen.</summary>
    public int OtherDevicesMinutesToday { get; set; }
    public int DailyBudgetMinutes { get; set; }
    public string UsageDay { get; set; } = "";
    public List<UsageSegmentView> UsageSegments { get; set; } = new();
    /// <summary>Zählt gerade Bildschirmzeit? (Bildschirm an, Deckel offen oder externer Bildschirm, Windows entsperrt.)</summary>
    public bool ScreenActive { get; set; }
    /// <summary>Offene Auszeit (Sekunden) und wie oft sie verhängt wurde.</summary>
    public long PenaltySecondsRemaining { get; set; }
    public int PenaltyCount { get; set; }
    public int PenaltyTotalMinutes { get; set; }
    /// <summary>PIN-Sperre nach falscher Eltern-PIN aktiv (ab 0.34.0) – frei nur über die Eltern-App oder Master-PIN.</summary>
    public bool PinLockout { get; set; }

    /// <summary>Sekunden seit letztem Overlay-Agent-Lebenszeichen; -1 = nie/kein Agent (Diagnose).</summary>
    public int AgentAliveAgeSeconds { get; set; } = -1;

    /// <summary>Heute in Ausnahme-Programmen verbrachte Minuten, die NICHT zählen (z. B. Evoluzzer).</summary>
    public int ExemptMinutesToday { get; set; }
    /// <summary>Aufteilung je Programm („Evoluzzer 45 Min“).</summary>
    public List<ExemptProgramView> ExemptPrograms { get; set; } = new();

    /// <summary>Letzte Ereignis-Protokollzeilen des Geräts (Diagnose, serverseitig einsehbar).</summary>
    public string RecentAudit { get; set; } = "";
}
