using FrohLock.Core;
using FrohLock.Core.Schedule;

namespace FrohLock.Service;

/// <summary>
/// Persistierter Laufzeitzustand des Dienstes (überlebt Neustart).
/// Enthält KEINE Klartext-Geheimnisse.
/// </summary>
public sealed class RuntimeState
{
    public long ConfigVersion { get; set; }
    public long UnlockUntilUnix { get; set; }   // aktive Entsperrung (Vertrauenszeit), 0 = keine
    public long MasterUnlockUntilUnix { get; set; }  // Master-PIN-Override (überschreibt ALLES), 0 = keine
    /// <summary>
    /// „Sofort sperren": Eltern-Sperre gilt bis zum nächsten Tageswechsel oder bis Eltern-PIN, Fern-Entsperren oder
    /// Master-PIN freigeben; eine strenge Sperre (Manipulation) nur bis zur Freigabe durch Eltern.
    /// </summary>
    public bool ForcedLock { get; set; }
    /// <summary>
    /// Tag (yyyy-MM-dd, Vertrauenszeit, lokal), an dem die Sofortsperre gesetzt wurde. Leer = keine oder aus einer
    /// älteren Version (dann wird der heutige Tag eingetragen, die Sperre läuft zum nächsten Tageswechsel ab).
    /// </summary>
    public string ForcedLockDay { get; set; } = "";
    /// <summary>
    /// Kam die Sofortsperre von den Eltern (Fernbefehl)? Nur dann darf der Sperrbildschirm ein Ausnahme-Programm
    /// anbieten. Fehlt der Wert (alter Zustand) = false = streng.
    /// </summary>
    public bool ForcedLockByParents { get; set; }
    public int PinFailuresToday { get; set; }
    public string PinFailureDay { get; set; } = ""; // yyyy-MM-dd zur Tagesrückstellung
    public long LastBootUnix { get; set; }

    // Tages-Gesamtnutzung (für optionales Tageslimit).
    public string UsageDay { get; set; } = "";       // yyyy-MM-dd (Vertrauenszeit, lokal)
    public long UsageSecondsToday { get; set; }
    public List<UsageSegment> UsageSegmentsToday { get; set; } = new(); // von wann bis wann
    /// <summary>Gemeinsames Tageskonto: was die anderen Geräte des Kindes heute verbraucht haben (vom Server).</summary>
    public SharedUsage? SharedUsage { get; set; }
    /// <summary>Zeit in Ausnahme-Programmen (zählt nicht), getrennt mitgeführt – für die Anzeige bei den Eltern.</summary>
    public ExemptUsage? ExemptUsage { get; set; }

    // Auszeit („gestört ohne Notfall"): Restsekunden, läuft nur bei sichtbarem Bildschirm ab.
    public long PenaltySecondsRemaining { get; set; }
    public int PenaltyCount { get; set; }               // wie oft (für den Text „2× gestört")
    public int PenaltyTotalMinutes { get; set; }        // verhängte Minuten insgesamt (15, 30, …)
    public List<string> ExecutedCommandIds { get; set; } = new(); // Schutz gegen doppelt zugestellte Befehle
    /// <summary>
    /// PIN-Sperre (ab 0.34.0): nach EINER falschen Eltern-PIN gesperrt (Auszeit läuft), die Eltern-PIN wird bis
    /// zur Freigabe abgelehnt. Endet mit Ablauf der Auszeit, „Auszeit aufheben“, Fern-Entsperren oder Master-PIN.
    /// </summary>
    public bool PinLockout { get; set; }

    // Letzter Takt der Hauptschleife: normale Uhr + Windows-Uhr ohne Schlafzeit (100-ns-Einheiten).
    // Damit erkennt ein neu gestarteter Dienst, ob er bei WACHEM Laptop gefehlt hat.
    public long LastTickWallUnix { get; set; }
    public long LastTickAwake100ns { get; set; }
    /// <summary>Lücken, in denen der Laptop wach war, der Dienst aber nicht zählte (warten aufs Nachzählen).</summary>
    public List<PendingGap> PendingGaps { get; set; } = new();

    /// <summary>True, wenn der Befehl neu ist (und merkt ihn sich). Verhindert doppelte Auszeiten.</summary>
    public bool MarkCommandExecuted(string commandId)
    {
        if (string.IsNullOrEmpty(commandId)) return true;
        if (ExecutedCommandIds.Contains(commandId)) return false;
        ExecutedCommandIds.Add(commandId);
        if (ExecutedCommandIds.Count > 100) ExecutedCommandIds.RemoveRange(0, ExecutedCommandIds.Count - 100);
        return true;
    }

    public static RuntimeState Load()
    {
        try
        {
            if (File.Exists(AppPaths.StatePath))
            {
                var s = Json.Deserialize<RuntimeState>(File.ReadAllText(AppPaths.StatePath));
                if (s is not null) return s;
            }
        }
        catch { }
        return new RuntimeState();
    }

    public void Save()
    {
        try
        {
            AppPaths.EnsureDataDir();
            File.WriteAllText(AppPaths.StatePath, Json.Serialize(this));
        }
        catch { }
    }

    public void RegisterPinFailure(DateTime trustedNow)
    {
        var day = trustedNow.ToString("yyyy-MM-dd");
        if (PinFailureDay != day) { PinFailureDay = day; PinFailuresToday = 0; }
        PinFailuresToday++;
    }

    /// <summary>Zählt genutzte Sekunden für den aktuellen (Vertrauens-)Tag; setzt bei Tageswechsel zurück.</summary>
    public void AddUsage(DateTime trustedLocalNow, long trustedNowUnix, int seconds)
    {
        var day = trustedLocalNow.ToString("yyyy-MM-dd");
        if (UsageDay != day) { UsageDay = day; UsageSecondsToday = 0; UsageSegmentsToday.Clear(); }
        UsageSecondsToday += seconds;
        UsageTimeline.Accrue(UsageSegmentsToday, trustedNowUnix, seconds);
    }

    /// <summary>
    /// Zählt Bildschirmzeit nach, die in einer Lücke [fromUnix, toUnix) verpasst wurde
    /// (nur der Anteil von heute). Gibt die tatsächlich gezählten Sekunden zurück.
    /// </summary>
    public long AddMissedUsage(DateTime trustedLocalNow, long fromUnix, long toUnix, long seconds)
    {
        var day = trustedLocalNow.ToString("yyyy-MM-dd");
        if (UsageDay != day) { UsageDay = day; UsageSecondsToday = 0; UsageSegmentsToday.Clear(); }
        long midnight = new DateTimeOffset(trustedLocalNow.Date).ToUnixTimeSeconds();
        if (toUnix <= midnight || seconds <= 0) return 0;
        if (fromUnix < midnight)
        {
            // Nur den Anteil von heute nachzählen.
            seconds = (long)(seconds * (double)(toUnix - midnight) / Math.Max(1, toUnix - fromUnix));
            fromUnix = midnight;
        }
        seconds = Math.Min(seconds, toUnix - fromUnix);
        if (seconds <= 0) return 0;
        UsageSecondsToday += seconds;
        UsageSegmentsToday.Add(new UsageSegment { StartUnix = fromUnix, EndUnix = toUnix, Seconds = (int)seconds });
        UsageSegmentsToday.Sort((a, b) => a.StartUnix.CompareTo(b.StartUnix));
        return seconds;
    }

    public List<UsageSegment> SegmentsToday(DateTime trustedLocalNow)
        => UsageDay == trustedLocalNow.ToString("yyyy-MM-dd") ? UsageSegmentsToday : new List<UsageSegment>();

    /// <summary>Minuten der anderen Geräte des Kindes, die heute mitzählen.</summary>
    public int OtherDevicesMinutesToday(DateTime trustedLocalNow)
        => SharedBudget.OthersToday(SharedUsage, trustedLocalNow.ToString("yyyy-MM-dd"));

    /// <summary>Fürs Tageslimit: eigene Zeit + andere Geräte (gemeinsames Tageskonto).</summary>
    public int BudgetMinutesUsedToday(DateTime trustedLocalNow)
        => UsageMinutesToday(trustedLocalNow) + OtherDevicesMinutesToday(trustedLocalNow);

    /// <summary>Takt im Ausnahme-Programm verbuchen (zählt NICHT aufs Tageslimit).</summary>
    public void AddExempt(DateTime trustedLocalNow, string program, int seconds)
    {
        ExemptUsage ??= new ExemptUsage();
        ExemptUsage.Add(trustedLocalNow.ToString("yyyy-MM-dd"), program, seconds);
    }

    public int ExemptMinutesToday(DateTime trustedLocalNow)
        => ExemptUsage?.MinutesToday(trustedLocalNow.ToString("yyyy-MM-dd")) ?? 0;

    public List<ExemptProgramView> ExemptProgramsToday(DateTime trustedLocalNow)
        => ExemptUsage?.Today(trustedLocalNow.ToString("yyyy-MM-dd")) ?? new List<ExemptProgramView>();

    public int UsageMinutesToday(DateTime trustedLocalNow)
    {
        var day = trustedLocalNow.ToString("yyyy-MM-dd");
        if (UsageDay != day) return 0;
        return (int)(UsageSecondsToday / 60);
    }
}

/// <summary>Zeitraum, in dem der Laptop wach war, der Dienst aber nicht gezählt hat.</summary>
public sealed class PendingGap
{
    public long FromUnix { get; set; }
    public long ToUnix { get; set; }
    public long AwakeSeconds { get; set; }
    /// <summary>Wann erkannt (normale Uhr) – ohne Overlay-Meldung wird nach 10 Min aufgegeben.</summary>
    public long DetectedUnix { get; set; }
    /// <summary>Wie erkannt: "hing" (Schleife stand) oder "aus" (Dienst lief gar nicht).</summary>
    public string Cause { get; set; } = "";
}
