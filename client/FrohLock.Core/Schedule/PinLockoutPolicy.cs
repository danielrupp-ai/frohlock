namespace FrohLock.Core.Schedule;

/// <summary>Ergebnis eines PIN-Versuchs (am Sperrbildschirm, bei Einrichtung oder Deinstallation).</summary>
public enum PinAttemptResult
{
    /// <summary>Master-/Notfall-PIN – gilt immer und hebt alles auf.</summary>
    Master,
    /// <summary>Richtige Eltern-PIN.</summary>
    Correct,
    /// <summary>Falsche PIN (löst – wenn eingeschaltet – die PIN-Sperre aus).</summary>
    Wrong,
    /// <summary>Abgelehnt, weil nach einer falschen PIN gesperrt ist (auch die richtige Eltern-PIN).</summary>
    RejectedLockout,
    /// <summary>Abgelehnt, weil heute schon zu viele Fehlversuche.</summary>
    RejectedDailyLimit,
    /// <summary>FrohLock ist noch nicht eingerichtet (keine Eltern-PIN).</summary>
    NotConfigured
}

/// <summary>
/// PIN-Sperre (Windows 0.34.0, Daniel 14.12.2026): EINE falsche Eltern-PIN sperrt den Laptop sofort für
/// <see cref="Models.LockConfig.PinPenaltyMinutes"/> (Standard 120 min). Solange gesperrt, nimmt der Laptop
/// auch die richtige Eltern-PIN nicht an – nur die Eltern-App (Fern-Entsperren / Auszeit aufheben) oder die
/// Master-PIN geben früher frei. Die Wartezeit ist eine Auszeit: sie läuft nur ab, solange der Laptop sonst
/// nutzbar wäre und der Bildschirm sichtbar an ist (<see cref="PenaltyPolicy.ShouldTick"/>).
/// Reine Regeln ohne Windows-Abhängigkeit (testbar).
/// </summary>
public static class PinLockoutPolicy
{
    public const int DefaultPenaltyMinutes = 120;
    public const int MaxPenaltyMinutes = 24 * 60;

    /// <summary>Sperrgrund – beginnt bewusst mit „Auszeit“, damit der Sperrbildschirm Countdown + Auszeit-Ansicht zeigt.</summary>
    public const string ReasonPrefix = "Auszeit nach falscher PIN";

    /// <summary>Ortsangabe im Protokoll (Standard = Sperrbildschirm).</summary>
    public const string PlaceLockScreen = "Sperrbildschirm";
    public const string PlaceSetup = "Einrichtung";
    public const string PlaceUninstall = "Deinstallation";

    /// <summary>Wirksame Strafminuten (negativ/Unsinn = aus, nach oben gedeckelt).</summary>
    public static int EffectiveMinutes(int configured) => Math.Clamp(configured, 0, MaxPenaltyMinutes);

    /// <summary>Führt eine falsche PIN zur Sperre?</summary>
    public static bool LocksOnWrong(int configuredMinutes) => EffectiveMinutes(configuredMinutes) > 0;

    /// <summary>
    /// Ergebnis eines Versuchs. Reihenfolge ist Absicht: Master zuerst (Notfallschlüssel), dann „gesperrt“
    /// VOR der Prüfung der Eltern-PIN – sonst ließe sich per Ausprobieren erkennen, ob die PIN stimmt.
    /// </summary>
    public static PinAttemptResult Classify(bool isMaster, bool configured, bool pinLockout,
        int failuresToday, int maxFailures, Func<bool> verifyParentPin)
    {
        if (isMaster) return PinAttemptResult.Master;
        if (!configured) return PinAttemptResult.NotConfigured;
        if (pinLockout) return PinAttemptResult.RejectedLockout;
        if (failuresToday >= maxFailures) return PinAttemptResult.RejectedDailyLimit;
        return verifyParentPin() ? PinAttemptResult.Correct : PinAttemptResult.Wrong;
    }

    /// <summary>
    /// Sperr-Entscheidung mit PIN-Sperre. Ist das Gerät ohnehin gesperrt (Schlafenszeit, Tageslimit), bleibt
    /// diese Sperre sichtbar und die PIN-Sperre wartet (wie jede Auszeit) – das PIN-Feld bleibt trotzdem zu.
    /// </summary>
    public static LockDecision Apply(LockDecision withPenalty, bool pinLockout, long penaltySecondsRemaining)
    {
        if (!IsActive(pinLockout, penaltySecondsRemaining)) return withPenalty;
        if (withPenalty.IsLocked && !PenaltyPolicy.IsPenaltyReason(withPenalty.Reason)) return withPenalty;
        return LockDecision.Locked($"{ReasonPrefix}: noch {PenaltyPolicy.FormatCountdown(penaltySecondsRemaining)}",
            LockKind.Penalty);
    }

    /// <summary>PIN-Sperre gilt nur, solange noch Auszeit offen ist.</summary>
    public static bool IsActive(bool pinLockout, long penaltySecondsRemaining)
        => pinLockout && penaltySecondsRemaining > 0;

    /// <summary>Flag aufräumen, wenn die Auszeit abgelaufen/aufgehoben ist.</summary>
    public static bool ShouldEnd(bool pinLockout, long penaltySecondsRemaining)
        => pinLockout && penaltySecondsRemaining <= 0;

    /// <summary>
    /// Protokolltext (Kategorie PIN). NIE die eingetippten Ziffern. Der Server liest daraus das Ergebnis
    /// (server/app/pinlog.py) – Anfänge daher stabil halten: „MASTER-PIN“, „Korrekt“, „Falsch“, „Abgelehnt“.
    /// </summary>
    public static string AuditText(PinAttemptResult result, string place, int failuresToday = 0,
        int penaltyMinutes = 0, string detail = "")
    {
        string text = result switch
        {
            PinAttemptResult.Master => "MASTER-PIN akzeptiert" + (string.IsNullOrEmpty(detail) ? "" : $" – {detail}"),
            PinAttemptResult.Correct => "Korrekt" + (string.IsNullOrEmpty(detail) ? "" : $" – {detail}"),
            PinAttemptResult.Wrong => $"Falsch (#{failuresToday})" + (penaltyMinutes > 0
                ? $" – {FormatMinutes(penaltyMinutes)} gesperrt, früher nur über die Eltern-App"
                : ""),
            PinAttemptResult.RejectedLockout => "Abgelehnt: gesperrt nach falscher PIN – nur Eltern-App",
            PinAttemptResult.RejectedDailyLimit => "Abgelehnt: Tages-Fehlversuchslimit erreicht",
            _ => "Abgelehnt: noch nicht eingerichtet"
        };
        if (!string.IsNullOrWhiteSpace(place) && place != PlaceLockScreen) text += $" (Ort: {place})";
        return text;
    }

    /// <summary>Ort aus der IPC-Nachricht säubern (kommt aus einem anderen Prozess).</summary>
    public static string CleanPlace(string? place)
    {
        var p = (place ?? "").Trim();
        return p == PlaceSetup || p == PlaceUninstall ? p : PlaceLockScreen;
    }

    /// <summary>120 -> „2 Stunden“, 60 -> „1 Stunde“, 90 -> „90 Minuten“.</summary>
    public static string FormatMinutes(int minutes)
    {
        if (minutes >= 60 && minutes % 60 == 0)
            return minutes == 60 ? "1 Stunde" : $"{minutes / 60} Stunden";
        return minutes == 1 ? "1 Minute" : $"{minutes} Minuten";
    }

    /// <summary>Kindgerechter Erklärtext für den Sperrbildschirm.</summary>
    public static string ChildText(int penaltyMinutes)
        => "Die PIN war leider falsch. Darum macht der Laptop jetzt "
           + $"{FormatMinutes(penaltyMinutes > 0 ? penaltyMinutes : DefaultPenaltyMinutes)} Pause.\n"
           + "Nur Mama oder Papa können ihn über ihre App früher freigeben. 💛";
}
