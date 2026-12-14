package de.froehlichdienste.frohlock.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

interface TrustedClock {
    fun nowMillis(): Long
    val zone: ZoneId
}

interface Audit {
    fun write(category: String, message: String)
    fun tail(n: Int): List<String>
}

/** Gleiches Zeilenformat wie Windows (ISO-UTC \t KATEGORIE \t Text) – der Server wertet ⚠-Zeilen aus. */
class FileAudit(private val file: File, private val maxBytes: Long = 1_000_000) : Audit {
    @Synchronized
    override fun write(category: String, message: String) {
        try {
            file.parentFile?.mkdirs()
            if (file.exists() && file.length() > maxBytes) {
                val bak = File(file.path + ".1")
                bak.delete(); file.renameTo(bak)
            }
            val clean = message.replace('\n', ' ').replace('\t', ' ')
            file.appendText("${Instant.now()}\t$category\t$clean\n")
        } catch (_: Exception) { }
    }

    @Synchronized
    override fun tail(n: Int): List<String> = try {
        if (!file.exists()) emptyList() else file.readLines().takeLast(n)
    } catch (_: Exception) { emptyList() }
}

/**
 * Sperr-Gehirn – Port von EnforcementController.cs (ohne Windows-Sitzungslogik).
 * Reihenfolge: Master > nicht eingerichtet > Sofortsperre > Zeitplan/Entsperrung > Tageslimit > Auszeit.
 */
class Enforcer(
    private val clock: TrustedClock,
    private val audit: Audit,
    private val state: RuntimeState,
    private val persist: (RuntimeState) -> Unit,
    /** „das Handy" / „das Tablet" für kindgerechte Texte. */
    private val deviceWord: String = "das Handy",
    /** Master-PIN-Prüfung (für Tests austauschbar). */
    private val isMaster: (String) -> Boolean = MasterPin::isMaster,
) {
    private val lock = Any()
    private var config: LockConfig? = null
    private var engine: ScheduleEngine? = null

    fun setConfig(c: LockConfig?) = synchronized(lock) {
        config = c
        engine = c?.let { ScheduleEngine(it) }
    }

    val currentConfig: LockConfig? get() = synchronized(lock) { config }
    val isConfigured: Boolean get() = synchronized(lock) { config?.hasPin == true }

    private fun nowUnix() = clock.nowMillis() / 1000
    private fun localNow(): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.nowMillis()), clock.zone)
    private fun toLocal(unix: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochSecond(unix), clock.zone)
    private fun save() = persist(state)

    private fun masterActive() = state.masterUnlockUntilUnix > 0 && nowUnix() < state.masterUnlockUntilUnix

    /**
     * Vom Schutzdienst gesetzt (einfacher Modus): Text, wenn ein Teil des Löschschutzes fehlt (Geräteadministrator aus).
     * Dann ist gesperrt, bis der Schutz wieder an ist oder die Eltern per PIN freigeben. null = alles da.
     */
    @Volatile var guardIncomplete: String? = null

    fun decide(): Decision = synchronized(lock) {
        expireForcedLock()
        expirePinLockout()
        val d = decideBase()
        val c = config
        if (c == null || !c.hasPin || masterActive()) d
        else PenaltyPolicy.apply(d, state.penaltySecondsRemaining, pinLockout = state.pinLockout)
    }

    /** PIN-Sperre hängt an der Auszeit: ist keine Auszeit mehr offen (gleich aus welchem Grund), endet sie. */
    private fun expirePinLockout() {
        if (state.pinLockout && state.penaltySecondsRemaining <= 0) endPinLockout("Auszeit vorbei")
    }

    /** PIN-Sperre aufheben (Aufrufer hält [lock]). */
    private fun endPinLockout(reason: String) {
        if (!state.pinLockout) return
        state.pinLockout = false
        save()
        audit.write("PIN", "PIN-Sperre aufgehoben ($reason)")
    }

    private fun decideBase(): Decision {
        if (masterActive()) return Decision.unlocked("Master-Entsperrung aktiv")
        val c = config
        val e = engine
        // Vor der Einrichtung NIE sperren – sonst wäre man ohne PIN ausgesperrt.
        if (c == null || e == null || !c.hasPin) return Decision.unlocked("Noch nicht eingerichtet")
        if (state.forcedLock) return Decision.locked(state.forcedLockMessage.ifBlank { "Mama oder Papa haben $deviceWord für heute gesperrt. Morgen geht es weiter. 💛" })

        val now = localNow()
        val unlockUntil = if (state.unlockUntilUnix > 0) toLocal(state.unlockUntilUnix) else null
        // Schutz unvollständig (Geräteadministrator abgeschaltet): gesperrt, außer Eltern haben per PIN freigegeben.
        val incomplete = guardIncomplete
        if (incomplete != null && !(unlockUntil != null && now.isBefore(unlockUntil))) return Decision.locked(incomplete)
        val base = e.decide(now, 0, unlockUntil)
        val graceActive = unlockUntil != null && now.isBefore(unlockUntil)
        return BudgetPolicy.apply(base, c.effectiveDailyBudget(now.dow()), state.budgetMinutesUsed(now.toLocalDate()),
            graceActive, unlockUntil?.format(ScheduleEngine.HM), state.otherDevicesMinutes(now.toLocalDate()))
    }

    // ---------- PIN ----------

    /**
     * [lockout] = PIN ist nach einer falschen Eingabe gesperrt (nur Eltern-App/Master-PIN helfen),
     * [penaltyMinutes] = gerade dafür verhängte Auszeit (0 = keine neue).
     */
    data class PinResult(val ok: Boolean, val master: Boolean, val remaining: Int,
                         val lockout: Boolean = false, val penaltyMinutes: Int = 0)

    /**
     * PIN im Eltern-Bereich prüfen (Fehlversuche zählen, Strafe bei falscher PIN).
     * Bei Erfolg KEINE Entsperrung – das entscheidet der Aufrufer.
     */
    fun checkPin(pin: String): PinResult = synchronized(lock) { verifyPin(pin, "Eltern-Bereich geöffnet") }

    /**
     * Gemeinsame PIN-Prüfung. Protokolliert jeden Versuch als Kategorie PIN – nie die eingetippten Ziffern.
     * Reihenfolge: Master-PIN (hebt alles auf) > PIN-Sperre > Tageslimit > Prüfung.
     */
    private fun verifyPin(pin: String, okText: String?): PinResult {
        if (isMaster(pin)) {
            val hadLockout = state.pinLockout
            if (hadLockout || state.penaltySecondsRemaining > 0) {
                state.pinLockout = false
                state.clearPenalty()
                state.pinFailuresToday = 0
                save()
            }
            audit.write("PIN", "MASTER-PIN akzeptiert" + if (hadLockout) " – PIN-Sperre und Auszeit aufgehoben" else "")
            return PinResult(true, true, MAX_PIN_FAILURES)
        }
        val c = config ?: return PinResult(false, false, 0)
        if (!c.hasPin) return PinResult(false, false, 0)
        expirePinLockout()
        if (state.pinLockout) {
            // Auch die richtige PIN zählt jetzt nicht – keine neue Strafe, nur festhalten.
            audit.write("PIN", "Abgelehnt: gesperrt nach falscher PIN – nur Eltern-App")
            return PinResult(false, false, 0, lockout = true)
        }
        val today = localNow().toLocalDate()
        if (state.pinFailures(today) >= MAX_PIN_FAILURES) {
            audit.write("PIN", "Abgelehnt: Tages-Fehlversuchslimit erreicht")
            return PinResult(false, false, 0)
        }
        if (PinHasher.verify(pin, c.pinHash, c.pinSalt, c.pinIterations)) {
            if (okText != null) audit.write("PIN", "Korrekt – $okText")
            return PinResult(true, false, MAX_PIN_FAILURES - state.pinFailures(today))
        }
        state.registerPinFailure(today)
        val penalty = c.pinPenaltyMinutes
        if (penalty > 0) {
            state.penaltySecondsRemaining += penalty * 60L
            state.penaltyCount++
            state.penaltyTotalMinutes += penalty
            state.pinLockout = true
            save()
            audit.write("PIN", "Falsch – Strafe $penalty min, PIN gesperrt")
            audit.write("AUSZEIT", "+$penalty min (falsche Eltern-PIN) – offen jetzt ${PenaltyPolicy.formatCountdown(state.penaltySecondsRemaining)}")
            return PinResult(false, false, maxOf(0, MAX_PIN_FAILURES - state.pinFailuresToday), lockout = true, penaltyMinutes = penalty)
        }
        save()
        audit.write("PIN", "Falsch (#${state.pinFailuresToday})")
        return PinResult(false, false, maxOf(0, MAX_PIN_FAILURES - state.pinFailuresToday))
    }

    /** Läuft die PIN-Sperre nach einer falschen Eingabe? (Sperrbildschirm/Eltern-Bereich zeigen dann kein PIN-Feld.) */
    fun pinLockedOut(): Boolean = synchronized(lock) {
        expirePinLockout()
        state.pinLockout && config?.hasPin == true
    }

    /** PIN am Sperrbildschirm: entsperrt für [minutes] (Standard = Einstellung der Eltern). */
    fun submitPin(pin: String, minutes: Int? = null): PinResult = synchronized(lock) {
        val r = verifyPin(pin, null)
        if (!r.ok) return r
        if (r.master) {
            state.masterUnlockUntilUnix = nowUnix() + 8 * 3600
            state.unlockUntilUnix = state.masterUnlockUntilUnix
            state.forcedLock = false
            state.forcedLockMessage = ""
            state.forcedLockDay = ""
            state.pinFailuresToday = 0
            state.clearPenalty()
            save()
            audit.write("PIN", "MASTER-PIN – 8 h entsperrt")
            return r
        }
        val c = config!!
        val mins = (minutes ?: c.unlockGraceMinutes).coerceAtLeast(1)
        state.unlockUntilUnix = nowUnix() + mins * 60L
        if (state.forcedLock) audit.write("LOCK", "Sofortsperre durch Eltern-PIN aufgehoben")
        state.forcedLock = false
        state.forcedLockMessage = ""
        state.forcedLockDay = ""
        if (state.penaltySecondsRemaining > 0) audit.write("AUSZEIT", "Durch Eltern-PIN aufgehoben")
        state.clearPenalty()
        save()
        audit.write("PIN", "Korrekt – entsperrt bis ${toLocal(state.unlockUntilUnix).format(ScheduleEngine.HM)}")
        r
    }

    /** Laufende Eltern-Freigabe vorzeitig beenden („wieder sperren"). */
    fun endUnlock(reason: String) = synchronized(lock) {
        state.unlockUntilUnix = 0
        state.masterUnlockUntilUnix = 0
        save()
        audit.write("LOCK", "Freigabe beendet: $reason")
    }

    // ---------- Fernbefehle ----------

    fun markCommandExecuted(id: String): Boolean = synchronized(lock) {
        val fresh = state.markCommandExecuted(id)
        if (fresh) save()
        fresh
    }

    fun forceLock(reason: String, message: String = "") = synchronized(lock) {
        state.unlockUntilUnix = 0
        state.masterUnlockUntilUnix = 0
        // Eine strenge Sperre (Löschversuch, eigener Text) wird durch ein späteres „Sofort sperren“ der Eltern
        // nicht gelockert – sonst liefe sie mit dem Tageswechsel ab.
        val strict = message.isNotEmpty() || (state.forcedLock && state.forcedLockMessage.isNotEmpty())
        if (message.isNotEmpty() || !strict) state.forcedLockMessage = message
        state.forcedLock = true
        state.forcedLockDay = localNow().toLocalDate().toString()
        save()
        // Eltern-Sperre (ohne eigenen Text) endet mit dem Tageswechsel; eine Sperre mit eigenem Text (Löschversuch) nicht.
        val until = if (!strict) "gesperrt bis zum Tageswechsel oder bis zur Freigabe durch Eltern"
            else "gesperrt bis zur Freigabe durch Eltern"
        audit.write("LOCK", "Sofortsperre: $reason – $until")
    }

    /**
     * Eltern-Sofortsperre (ohne eigenen Text) endet mit dem nächsten Tageswechsel – dann startet auch das Tageslimit neu.
     * Eine Sperre mit eigenem Text (Löschversuch) bleibt bis zur Freigabe durch Eltern. Läuft am Anfang von [decide].
     * Eine ältere Sperre ohne Tag (aus früherer App-Version) bekommt den heutigen Tag und läuft zum nächsten Tageswechsel ab.
     * Steht die Uhr hinter dem Sperrtag (zurückgedreht), bleibt die Sperre – String-Vergleich der ISO-Daten.
     */
    private fun expireForcedLock() {
        if (!state.forcedLock || state.forcedLockMessage.isNotEmpty()) return
        val today = localNow().toLocalDate().toString()
        if (state.forcedLockDay.isEmpty()) {
            state.forcedLockDay = today
            save()
            return
        }
        if (today > state.forcedLockDay) {
            val since = state.forcedLockDay
            state.forcedLock = false
            state.forcedLockDay = ""
            save()
            audit.write("LOCK", "Sofortsperre endet mit dem neuen Tag (gesperrt am $since)")
        }
    }

    fun remoteUnlock(minutes: Int, reason: String) = synchronized(lock) {
        state.unlockUntilUnix = nowUnix() + minutes.coerceAtLeast(1) * 60L
        state.forcedLock = false
        state.forcedLockMessage = ""
        state.forcedLockDay = ""
        state.clearPenalty()
        endPinLockout(reason)
        save()
        audit.write("UNLOCK", "Entsperrt für $minutes min: $reason")
    }

    fun addPenalty(minutes: Int, reason: String) = synchronized(lock) {
        if (minutes <= 0) return
        state.penaltySecondsRemaining += minutes * 60L
        state.penaltyCount++
        state.penaltyTotalMinutes += minutes
        save()
        audit.write("AUSZEIT", "+$minutes min ($reason) – offen jetzt ${PenaltyPolicy.formatCountdown(state.penaltySecondsRemaining)}")
    }

    fun clearPenalty(reason: String) = synchronized(lock) {
        val hadLockout = state.pinLockout
        if (state.penaltySecondsRemaining <= 0 && state.penaltyCount == 0 && !hadLockout) return
        state.clearPenalty()
        save()
        audit.write("AUSZEIT", "Aufgehoben ($reason)")
        endPinLockout("Auszeit aufgehoben: $reason")
    }

    // ---------- Nachricht der Eltern ----------

    /** Neue Nachricht merken (ersetzt eine ältere, noch ungelesene). */
    fun setMessage(m: ParentMessage) = synchronized(lock) {
        state.message = m
        save()
        audit.write("NACHRICHT", "Erhalten: „${m.title.take(60)}“ – wird angezeigt, sobald der Bildschirm an ist")
    }

    val pendingMessage: ParentMessage? get() = synchronized(lock) { state.message }

    /** Kind hat die Nachricht gelesen und bestätigt. */
    fun messageRead(id: String) = synchronized(lock) {
        val m = state.message ?: return
        if (m.id != id) return
        state.message = null
        save()
        audit.write("NACHRICHT", "Gelesen und bestätigt: „${m.title.take(60)}“")
    }

    // ---------- Takt ----------

    /** Auszeit-Countdown – nur wenn sie sichtbar auf dem Bildschirm steht. */
    fun tickPenalty(seconds: Int, screenOn: Boolean) = synchronized(lock) {
        if (state.penaltySecondsRemaining <= 0) return
        if (config?.hasPin != true) return
        if (!PenaltyPolicy.shouldTick(!decideBase().locked, screenOn)) return
        state.penaltySecondsRemaining = maxOf(0, state.penaltySecondsRemaining - seconds)
        if (state.penaltySecondsRemaining == 0L) {
            state.clearPenalty()
            save()
            audit.write("AUSZEIT", "Abgelaufen – $deviceWord ist wieder frei")
            endPinLockout("Auszeit abgelaufen")
        }
    }

    fun accrueUsage(seconds: Int) = synchronized(lock) {
        if (config == null) return
        val day = localNow().toLocalDate()
        warnIfBackwards(day)
        state.addUsage(day, nowUnix(), seconds)
    }

    /** Zeit in einer Ausnahme-App („zählt nicht zur Bildschirmzeit“) – gemerkt, nicht aufs Limit. */
    fun accrueExempt(seconds: Int) = synchronized(lock) {
        if (config == null) return
        val day = localNow().toLocalDate()
        warnIfBackwards(day)
        state.addExempt(day, seconds)
    }

    /** Jede Sekunde mit Bildschirm an festhalten – gezählt oder gesperrt (Basis der Android-Gegenprobe). */
    fun accrueOn(seconds: Int, lockedInAllowedApp: Boolean) = synchronized(lock) {
        if (config == null) return
        val day = localNow().toLocalDate()
        warnIfBackwards(day)
        state.addOn(day, seconds, lockedInAllowedApp)
    }

    private fun warnIfBackwards(day: LocalDate) {
        if (!state.rollDay(day)) return
        if (state.backwardsDayWarned == state.usageDay) return
        state.backwardsDayWarned = state.usageDay
        audit.write("UMGEHUNG", "⚠ Datum des Geräts steht auf $day, FrohLock hatte schon ${state.usageDay} – " +
            "Bildschirmzeit wird NICHT zurückgesetzt, sondern weitergezählt")
    }

    /**
     * Gegenprobe mit Androids Bildschirm-Ereignissen: [androidOnSeconds] = „Bildschirm an + entsperrt" seit
     * Mitternacht laut Android. Fehlt FrohLock gegenüber dem Zuwachs von Android ≥ 5 Min, wird nachgezählt.
     * Liefert die nachgezählten Minuten (0 = nichts zu tun).
     */
    fun crossCheck(androidOnSeconds: Long): Int = synchronized(lock) {
        if (config == null || androidOnSeconds < 0) return 0
        val day = localNow().toLocalDate()
        warnIfBackwards(day)
        state.ledgerAndroidSecondsToday = androidOnSeconds
        val own = state.onSecondsToday
        val missed = ScreenLedger.missedSince(androidOnSeconds, state.ledgerBaseAndroidSeconds, own, state.ledgerBaseOwnSeconds)
        if (missed > 0) {
            state.addMissedUsage(day, missed.toInt())
            audit.write("LUECKE", "⚠ Android meldet ${UsageTimeline.fmtMinutes((androidOnSeconds / 60).toInt())} Bildschirm an, " +
                "FrohLock sah nur ${UsageTimeline.fmtMinutes((own / 60).toInt())} – " +
                "${UsageTimeline.fmtMinutes((missed / 60).toInt())} nachgezählt (Schutz lief nicht oder wurde ausgebremst)")
        }
        state.ledgerBaseAndroidSeconds = androidOnSeconds
        state.ledgerBaseOwnSeconds = state.onSecondsToday
        save()
        (missed / 60).toInt()
    }

    fun todayExemptMinutes(): Int = synchronized(lock) { state.exemptMinutes(localNow().toLocalDate()) }
    fun todayMissedMinutes(): Int = synchronized(lock) { state.missedMinutes(localNow().toLocalDate()) }
    fun todayAllowedInLockMinutes(): Int = synchronized(lock) { state.allowedInLockMinutes(localNow().toLocalDate()) }
    fun todayOnMinutes(): Int = synchronized(lock) { (state.onSeconds(localNow().toLocalDate()) / 60).toInt() }
    fun todayAndroidOnMinutes(): Int = synchronized(lock) { state.ledgerAndroidMinutes(localNow().toLocalDate()) }
    /** Mitternacht des heutigen Tages (Vertrauenszeit, feste Zone) in Millisekunden – Anfang der Gegenprobe. */
    fun todayStartMillis(): Long = synchronized(lock) {
        localNow().toLocalDate().atStartOfDay(clock.zone).toInstant().toEpochMilli()
    }
    fun nowMillis(): Long = clock.nowMillis()

    // ---------- Anzeige ----------

    /** Anzeige beim Kind: bei gemeinsamem Tageskonto die Zeit ALLER Geräte (passt zu „noch X übrig"). */
    fun todayUsageMinutes(): Int = synchronized(lock) { state.budgetMinutesUsed(localNow().toLocalDate()) }
    fun todayOtherDevicesMinutes(): Int = synchronized(lock) { state.otherDevicesMinutes(localNow().toLocalDate()) }

    /**
     * Gemeinsames Tageskonto: Minuten der anderen Geräte vom Server übernehmen (kommt bei jedem Abruf).
     * Liefert true, wenn sich etwas geändert hat – gespeichert/protokolliert wird nur dann (Protokoll einmal je Tag).
     */
    fun setSharedUsage(day: String, minutes: Int, detail: String, issuedUnix: Long): Boolean = synchronized(lock) {
        val today = localNow().toLocalDate().toString()
        val next = SharedBudget.accept(state.shared, day, minutes, detail, issuedUnix, today) ?: return false
        val prev = state.shared
        val firstToday = prev == null || prev.day != next.day
        val changed = firstToday || prev!!.minutes != next.minutes || prev.detail != next.detail
        state.shared = next
        if (!changed) return false
        save()
        if (firstToday) audit.write("KONTO", "Gemeinsames Tageskonto: andere Geräte heute ${next.minutes} min (${next.detail})")
        true
    }
    fun todayBudgetMinutes(): Int = synchronized(lock) { config?.effectiveDailyBudget(localNow().dow()) ?: 0 }
    fun todaySegments(): List<UsageSegmentView> = synchronized(lock) {
        UsageTimeline.toViews(state.segments(localNow().toLocalDate()), clock.zone)
    }
    fun todaySummary(): String = synchronized(lock) { engine?.todaySummary(localNow()) ?: "Noch nicht eingerichtet." }
    fun penaltySeconds(): Long = synchronized(lock) { state.penaltySecondsRemaining }
    fun penaltyCount(): Int = synchronized(lock) { state.penaltyCount }
    fun penaltyTotalMinutes(): Int = synchronized(lock) { state.penaltyTotalMinutes }
    fun unlockUntilLabel(): String? = synchronized(lock) {
        if (state.unlockUntilUnix > nowUnix()) toLocal(state.unlockUntilUnix).format(ScheduleEngine.HM) else null
    }
    fun pinFailuresToday(): Int = synchronized(lock) { state.pinFailures(localNow().toLocalDate()) }

    /** Wann endet die Schlafenszeit? (für „Ab 07:00 geht's weiter"). */
    fun lockWindowEndLabel(): String? = synchronized(lock) {
        engine?.currentWindowEnd(localNow())?.format(ScheduleEngine.HM)
    }

    /** Minuten bis zur nächsten Sperre (Zeitplan ODER Tageslimit), -1 = keine/gesperrt. */
    fun minutesUntilLock(): Int = synchronized(lock) {
        val c = config ?: return -1
        val e = engine ?: return -1
        if (!c.hasPin || decide().locked || masterActive()) return -1
        if (state.unlockUntilUnix > nowUnix()) return -1
        val now = localNow()
        val sched = e.minutesUntilNextLockStart(now)
        val budgetToday = c.effectiveDailyBudget(now.dow())
        val budget = if (budgetToday > 0) maxOf(0, budgetToday - state.budgetMinutesUsed(now.toLocalDate())) else -1
        when {
            sched < 0 -> budget
            budget < 0 -> sched
            else -> minOf(sched, budget)
        }
    }

    /** Heartbeat-Felder wie DeviceStatus.cs; Android ergänzt eigene Felder. */
    fun buildStatus(appVersion: String, screenActive: Boolean, agentAliveAgeSeconds: Int): JSONObject = synchronized(lock) {
        val d = decide()
        val now = localNow()
        val segs = JSONArray().also { a -> todaySegments().forEach { a.put(it.toJson()) } }
        JSONObject()
            .put("deviceId", config?.deviceId ?: "")
            .put("appVersion", appVersion)
            .put("configVersion", config?.configVersion ?: 0)
            .put("currentlyLocked", d.locked)
            .put("trustedTimeUnix", nowUnix())
            .put("trustedTimeAgeSeconds", 0)
            .put("lockReason", d.reason)
            .put("pinFailuresToday", state.pinFailures(now.toLocalDate()))
            .put("usageMinutesToday", state.usageMinutes(now.toLocalDate()))   // NUR dieses Gerät – der Server addiert
            .put("otherDevicesMinutesToday", state.otherDevicesMinutes(now.toLocalDate()))
            .put("dailyBudgetMinutes", config?.effectiveDailyBudget(now.dow()) ?: 0)
            .put("usageDay", now.toLocalDate().toString())
            .put("usageSegments", segs)
            .put("screenActive", screenActive)
            .put("penaltySecondsRemaining", state.penaltySecondsRemaining)
            .put("penaltyCount", state.penaltyCount)
            .put("pinLockout", state.pinLockout)
            .put("agentAliveAgeSeconds", agentAliveAgeSeconds)
            .put("recentAudit", audit.tail(40).joinToString("\n"))
    }

    fun localTime(unix: Long): String = toLocal(unix).format(ScheduleEngine.HM)
    fun zonedNow(): ZonedDateTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock.nowMillis()), clock.zone)

    companion object {
        const val MAX_PIN_FAILURES = 8
    }
}
