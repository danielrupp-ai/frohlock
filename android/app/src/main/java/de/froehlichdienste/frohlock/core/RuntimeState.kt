package de.froehlichdienste.frohlock.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Persistierter Laufzeitzustand (überlebt Neustart) – Port von RuntimeState.cs. Keine Klartext-Geheimnisse. */
class RuntimeState {
    var unlockUntilUnix = 0L
    var masterUnlockUntilUnix = 0L
    /**
     * „Sofort sperren" der Eltern: gilt bis Eltern-PIN, Fern-Entsperren, Master-PIN – oder bis zum nächsten Tageswechsel.
     * Eine Sperre mit eigenem Text (Löschversuch) endet NICHT von selbst, nur durch Eltern.
     */
    var forcedLock = false
    /** Eigener Text der Sofortsperre (z. B. nach einem Löschversuch); leer = Standardtext (Eltern-Sperre). */
    var forcedLockMessage = ""
    /** Tag (yyyy-MM-dd, Vertrauenszeit), an dem die Eltern-Sofortsperre gesetzt wurde; leer = unbekannt/keine. */
    var forcedLockDay = ""
    var pinFailuresToday = 0
    var pinFailureDay = ""
    /**
     * Nach EINER falschen Eltern-PIN: PIN gesperrt (auch die richtige), bis die Auszeit abgelaufen ist oder
     * die Eltern-App sie aufhebt (Fern-Entsperren / Auszeit aufheben) – oder per Master-PIN.
     */
    var pinLockout = false

    var usageDay = ""
    var usageSecondsToday = 0L
    val usageSegmentsToday = mutableListOf<UsageSegment>()
    /** Sekunden, in denen FrohLock heute „Bildschirm an + entsperrt" gesehen hat (gezählt ODER gesperrt). */
    var onSecondsToday = 0L
    /** Davon in der Sperre in einer erlaubten App (Telegram, Signal, Telefon) – zählt nicht aufs Limit, wird aber gezeigt. */
    var allowedInLockSecondsToday = 0L
    /** Zeit in Apps mit Ausnahme „zählt nicht zur Bildschirmzeit“ (außerhalb der Sperre) – nur Anzeige. */
    var exemptSecondsToday = 0L
    /** Aus Androids eigenen Bildschirm-Ereignissen nachgezählte Zeit (FrohLock lief nicht oder sah den Bildschirm nicht). */
    var missedSecondsToday = 0L
    /** Gegenprobe: Stand von Android („Bildschirm an + entsperrt" seit Mitternacht) und von FrohLock beim letzten Abgleich. */
    var ledgerBaseAndroidSeconds = -1L
    var ledgerBaseOwnSeconds = 0L
    /** Letzter Stand der Android-Gegenprobe (nur Anzeige im Admin). */
    var ledgerAndroidSecondsToday = 0L
    /** Gemeinsames Tageskonto: was die anderen Geräte des Kindes heute verbraucht haben (vom Server). */
    var shared: SharedBudget.Usage? = null
    /** Nachricht der Eltern, die noch angezeigt werden soll (null = keine). */
    var message: ParentMessage? = null

    /** Tag, an dem zuletzt „Uhr lief rückwärts" gemeldet wurde (nur einmal je Tag). */
    var backwardsDayWarned = ""

    var penaltySecondsRemaining = 0L
    var penaltyCount = 0
    var penaltyTotalMinutes = 0
    val executedCommandIds = mutableListOf<String>()

    /** Letzter Takt: Wanduhr + Wach-Uhr (SystemClock.uptimeMillis, steht im Tiefschlaf) + Boot-Zähler. */
    var lastTickWallUnix = 0L
    var lastTickUptimeMs = 0L
    var lastTickBootCount = -1

    /** Eltern haben die Schutz-Einstellungen vorübergehend gelockert (Entwickleroptionen, Uhrzeit …). */
    var relaxedUntilUnix = 0L
    /** Welche Apps FrohLock pausiert hat (damit genau diese wieder freigegeben werden). */
    val suspendedPackages = mutableListOf<String>()
    /** Bereits verschickte Schlafenszeit-Erinnerungen („2026-11-01 21:00 -10"). */
    var lastReminderKey = ""
    /** Einfacher Modus: wann zuletzt „Update bereit" angeboten wurde (nicht ständig nerven). */
    var lastUpdatePromptUnix = 0L
    /** Android (Play Protect / Family Link) hat eine stille Installation abgelehnt → nächstes Update mit Bestätigung. */
    var silentUpdateBlocked = false

    fun markCommandExecuted(id: String): Boolean {
        if (id.isEmpty()) return true
        if (id in executedCommandIds) return false
        executedCommandIds.add(id)
        while (executedCommandIds.size > 100) executedCommandIds.removeAt(0)
        return true
    }

    fun registerPinFailure(day: LocalDate) {
        val d = day.toString()
        if (pinFailureDay != d) { pinFailureDay = d; pinFailuresToday = 0 }
        pinFailuresToday++
    }

    fun pinFailures(day: LocalDate) = if (pinFailureDay == day.toString()) pinFailuresToday else 0

    fun addUsage(day: LocalDate, nowUnix: Long, seconds: Int) {
        rollDay(day)
        usageSecondsToday += seconds
        UsageTimeline.accrue(usageSegmentsToday, nowUnix, seconds)
    }

    /** Jede Sekunde „Bildschirm an + entsperrt" festhalten – auch in der Sperre (Basis für die Android-Gegenprobe). */
    fun addOn(day: LocalDate, seconds: Int, lockedInAllowedApp: Boolean) {
        rollDay(day)
        onSecondsToday += seconds
        if (lockedInAllowedApp) allowedInLockSecondsToday += seconds
    }

    /** Zeit in einer Ausnahme-App („zählt nicht“): wird gemerkt, aber NICHT aufs Limit gerechnet. */
    fun addExempt(day: LocalDate, seconds: Int) {
        rollDay(day)
        exemptSecondsToday += seconds
    }

    /** Verpasste Zeit nachzählen (Android sah den Bildschirm an, FrohLock nicht): zählt aufs Limit, ohne Uhrzeit-Abschnitt. */
    fun addMissedUsage(day: LocalDate, seconds: Int) {
        if (seconds <= 0) return
        rollDay(day)
        usageSecondsToday += seconds
        onSecondsToday += seconds
        missedSecondsToday += seconds
    }

    /**
     * Neuer Tag → alles auf null. Liegt der „neue" Tag VOR dem gespeicherten (Uhr/Zeitzone zurückgedreht),
     * wird NICHT zurückgesetzt – sonst gäbe es durch Zurückstellen frische Bildschirmzeit. Liefert true, wenn das passiert ist.
     */
    fun rollDay(day: LocalDate): Boolean {
        val d = day.toString()
        if (usageDay == d) return false
        if (usageDay.isNotEmpty() && usageDay > d) return true
        usageDay = d; usageSecondsToday = 0; usageSegmentsToday.clear()
        onSecondsToday = 0; allowedInLockSecondsToday = 0; missedSecondsToday = 0; exemptSecondsToday = 0
        ledgerBaseAndroidSeconds = -1; ledgerBaseOwnSeconds = 0; ledgerAndroidSecondsToday = 0
        return false
    }

    /** Gilt der gespeicherte Tag für [day]? (gleicher Tag – oder die Uhr steht hinter dem gespeicherten Tag.) */
    private fun sameDay(day: LocalDate): Boolean { val d = day.toString(); return usageDay == d || (usageDay.isNotEmpty() && usageDay > d) }

    fun usageMinutes(day: LocalDate) = if (sameDay(day)) (usageSecondsToday / 60).toInt() else 0
    /** Minuten der anderen Geräte, die heute mitzählen (gemeinsames Tageskonto). */
    fun otherDevicesMinutes(day: LocalDate) = SharedBudget.othersToday(shared, day.toString())
    /** Fürs Tageslimit: eigene Zeit + andere Geräte. */
    fun budgetMinutesUsed(day: LocalDate) = usageMinutes(day) + otherDevicesMinutes(day)
    fun segments(day: LocalDate): List<UsageSegment> = if (sameDay(day)) usageSegmentsToday else emptyList()
    fun onSeconds(day: LocalDate) = if (sameDay(day)) onSecondsToday else 0L
    fun allowedInLockMinutes(day: LocalDate) = if (sameDay(day)) (allowedInLockSecondsToday / 60).toInt() else 0
    fun exemptMinutes(day: LocalDate) = if (sameDay(day)) (exemptSecondsToday / 60).toInt() else 0
    fun missedMinutes(day: LocalDate) = if (sameDay(day)) (missedSecondsToday / 60).toInt() else 0
    fun ledgerAndroidMinutes(day: LocalDate) = if (sameDay(day)) (ledgerAndroidSecondsToday / 60).toInt() else 0

    fun clearPenalty() { penaltySecondsRemaining = 0; penaltyCount = 0; penaltyTotalMinutes = 0 }

    fun toJson(): JSONObject = JSONObject()
        .put("unlockUntilUnix", unlockUntilUnix)
        .put("masterUnlockUntilUnix", masterUnlockUntilUnix)
        .put("forcedLock", forcedLock)
        .put("forcedLockMessage", forcedLockMessage)
        .put("forcedLockDay", forcedLockDay)
        .put("pinFailuresToday", pinFailuresToday)
        .put("pinFailureDay", pinFailureDay)
        .put("pinLockout", pinLockout)
        .put("usageDay", usageDay)
        .put("usageSecondsToday", usageSecondsToday)
        .put("usageSegmentsToday", JSONArray().also { a -> usageSegmentsToday.forEach { a.put(it.toJson()) } })
        .put("onSecondsToday", onSecondsToday)
        .put("allowedInLockSecondsToday", allowedInLockSecondsToday)
        .put("missedSecondsToday", missedSecondsToday)
        .put("exemptSecondsToday", exemptSecondsToday)
        .put("ledgerBaseAndroidSeconds", ledgerBaseAndroidSeconds)
        .put("ledgerBaseOwnSeconds", ledgerBaseOwnSeconds)
        .put("ledgerAndroidSecondsToday", ledgerAndroidSecondsToday)
        .put("backwardsDayWarned", backwardsDayWarned)
        .put("penaltySecondsRemaining", penaltySecondsRemaining)
        .put("penaltyCount", penaltyCount)
        .put("penaltyTotalMinutes", penaltyTotalMinutes)
        .put("executedCommandIds", JSONArray(executedCommandIds))
        .put("lastTickWallUnix", lastTickWallUnix)
        .put("lastTickUptimeMs", lastTickUptimeMs)
        .put("lastTickBootCount", lastTickBootCount)
        .put("relaxedUntilUnix", relaxedUntilUnix)
        .put("suspendedPackages", JSONArray(suspendedPackages))
        .put("lastReminderKey", lastReminderKey)
        .put("lastUpdatePromptUnix", lastUpdatePromptUnix)
        .put("silentUpdateBlocked", silentUpdateBlocked)
        .put("message", message?.toJson())
        .put("shared", shared?.let { JSONObject().put("day", it.day).put("minutes", it.minutes).put("detail", it.detail).put("issuedUnix", it.issuedUnix) })

    companion object {
        fun fromJson(o: JSONObject): RuntimeState = RuntimeState().apply {
            unlockUntilUnix = o.optLong("unlockUntilUnix")
            masterUnlockUntilUnix = o.optLong("masterUnlockUntilUnix")
            forcedLock = o.optBoolean("forcedLock")
            forcedLockMessage = o.optString("forcedLockMessage", "")
            forcedLockDay = o.optString("forcedLockDay", "")
            pinFailuresToday = o.optInt("pinFailuresToday")
            pinFailureDay = o.optString("pinFailureDay", "")
            pinLockout = o.optBoolean("pinLockout")
            usageDay = o.optString("usageDay", "")
            usageSecondsToday = o.optLong("usageSecondsToday")
            o.optJSONArray("usageSegmentsToday")?.let { a ->
                for (i in 0 until a.length()) usageSegmentsToday.add(UsageSegment.fromJson(a.getJSONObject(i)))
            }
            // Vor 1.0.5 gab es die Felder nicht: Gesehenes = Gezähltes (kein falscher Sprung beim ersten Abgleich).
            onSecondsToday = o.optLong("onSecondsToday", usageSecondsToday)
            allowedInLockSecondsToday = o.optLong("allowedInLockSecondsToday")
            missedSecondsToday = o.optLong("missedSecondsToday")
            exemptSecondsToday = o.optLong("exemptSecondsToday")
            ledgerBaseAndroidSeconds = o.optLong("ledgerBaseAndroidSeconds", -1)
            ledgerBaseOwnSeconds = o.optLong("ledgerBaseOwnSeconds")
            ledgerAndroidSecondsToday = o.optLong("ledgerAndroidSecondsToday")
            backwardsDayWarned = o.optString("backwardsDayWarned", "")
            penaltySecondsRemaining = o.optLong("penaltySecondsRemaining")
            penaltyCount = o.optInt("penaltyCount")
            penaltyTotalMinutes = o.optInt("penaltyTotalMinutes")
            o.optJSONArray("executedCommandIds")?.let { a -> for (i in 0 until a.length()) executedCommandIds.add(a.optString(i)) }
            lastTickWallUnix = o.optLong("lastTickWallUnix")
            lastTickUptimeMs = o.optLong("lastTickUptimeMs")
            lastTickBootCount = o.optInt("lastTickBootCount", -1)
            relaxedUntilUnix = o.optLong("relaxedUntilUnix")
            o.optJSONArray("suspendedPackages")?.let { a -> for (i in 0 until a.length()) suspendedPackages.add(a.optString(i)) }
            lastReminderKey = o.optString("lastReminderKey", "")
            lastUpdatePromptUnix = o.optLong("lastUpdatePromptUnix")
            silentUpdateBlocked = o.optBoolean("silentUpdateBlocked")
            message = o.optJSONObject("message")?.let { ParentMessage.fromJson(it) }
            shared = o.optJSONObject("shared")?.let {
                SharedBudget.Usage(it.optString("day", ""), it.optInt("minutes"), it.optString("detail", ""), it.optLong("issuedUnix"))
            }
        }
    }
}

/** Nachricht der Eltern ans Kind (z. B. Geburtstagsgruß). Bleibt, bis das Kind sie mit dem Knopf bestätigt. */
data class ParentMessage(
    val id: String, val title: String, val text: String, val button: String,
    /** Optional: Video (wird vorab geladen, beim ersten Ansehen in der Galerie gespeichert). */
    val videoUrl: String = "", val videoSha256: String = "", val videoName: String = "",
    /** Erst ab diesem Zeitpunkt zeigen (Unix-Sekunden, 0 = sofort) – Video kann vorher schon geladen werden. */
    val showFromUnix: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("text", text).put("button", button)
        .put("videoUrl", videoUrl).put("videoSha256", videoSha256).put("videoName", videoName).put("showFromUnix", showFromUnix)

    val hasVideo: Boolean get() = videoUrl.isNotBlank() && videoSha256.length == 64

    companion object {
        fun fromJson(o: JSONObject) = ParentMessage(o.optString("id", ""), o.optString("title", ""),
            o.optString("text", ""), o.optString("button", "").ifBlank { "OK 💛" },
            o.optString("videoUrl", ""), o.optString("videoSha256", ""), o.optString("videoName", ""),
            o.optLong("showFromUnix", 0))
    }
}
