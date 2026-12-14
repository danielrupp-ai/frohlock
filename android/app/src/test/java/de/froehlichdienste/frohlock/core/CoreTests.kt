package de.froehlichdienste.frohlock.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

private fun fixture(): JSONObject =
    JSONObject(CoreTests::class.java.getResource("/xlang.json")!!.readText())

private fun cfg(windows: List<ScheduleWindow> = emptyList(), budget: Int = 0, pin: Boolean = true) = LockConfig(
    configVersion = 1, deviceId = "t", windows = windows, dailyBudgetMinutes = budget, dailyBudgetByWeekday = emptyList(),
    unlockGraceMinutes = 60,
    pinHash = if (pin) PinHasher.hash("2468", 1000).first else "",
    pinSalt = "", pinIterations = 1000, serverBaseUrl = "", tlsSpkiPins = emptyList(), serverPollSeconds = 30,
    maxTrustedTimeStalenessMinutes = 720,
)

private class FakeClock(var t: LocalDateTime) : TrustedClock {
    override val zone: ZoneId = ZoneOffset.UTC
    override fun nowMillis() = t.toInstant(ZoneOffset.UTC).toEpochMilli()
}

private class MemAudit : Audit {
    val lines = mutableListOf<String>()
    override fun write(category: String, message: String) { lines.add("$category\t$message") }
    override fun tail(n: Int) = lines.takeLast(n)
}

class CoreTests {
    // 2026-11-02 ist ein Montag.
    private val monday2130 = LocalDateTime.of(2026, 11, 2, 21, 30)
    private val night = ScheduleWindow("n", null, listOf(1), 1260, 420)   // Mo 21:00 – Di 07:00

    @Test fun overnightWindowBelongsToStartDay() {
        val e = ScheduleEngine(cfg(listOf(night)))
        assertTrue(e.decide(monday2130, 0, null).locked)
        assertTrue(e.decide(LocalDateTime.of(2026, 11, 3, 6, 59), 0, null).locked)   // Di früh
        assertFalse(e.decide(LocalDateTime.of(2026, 11, 3, 7, 0), 0, null).locked)
        assertFalse(e.decide(LocalDateTime.of(2026, 11, 3, 21, 30), 0, null).locked) // Di abends nicht
        assertEquals("07:00", e.currentWindowEnd(monday2130)!!.format(ScheduleEngine.HM))
        assertEquals(30, e.minutesUntilNextLockStart(LocalDateTime.of(2026, 11, 2, 20, 30)))
    }

    @Test fun budgetLocksAfterLimitButGraceWins() {
        assertTrue(BudgetPolicy.apply(Decision.unlocked("x"), 60, 60, false, null).locked)
        assertFalse(BudgetPolicy.apply(Decision.unlocked("x"), 60, 59, false, null).locked)
        assertFalse(BudgetPolicy.apply(Decision.unlocked("x"), 60, 80, true, "18:00").locked)
        assertFalse(BudgetPolicy.apply(Decision.unlocked("x"), 0, 999, false, null).locked)
    }

    @Test fun notConfiguredNeverLocks() {
        val clock = FakeClock(monday2130)
        val en = Enforcer(clock, MemAudit(), RuntimeState(), {})
        en.setConfig(cfg(listOf(night), pin = false))
        assertFalse(en.decide().locked)
        en.forceLock("test")
        assertFalse("ohne PIN nie sperren", en.decide().locked)
    }

    @Test fun forcedLockPenaltyAndPinFlow() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val (h, s) = PinHasher.hash("2468", 1000)
        val c = cfg().copy(pinHash = h, pinSalt = s, pinPenaltyMinutes = 0)   // altes Verhalten: keine PIN-Strafe
        val en = Enforcer(clock, MemAudit(), RuntimeState(), {})
        en.setConfig(c)
        assertFalse(en.decide().locked)

        en.forceLock("Fern")
        assertTrue(en.decide().locked)
        assertFalse(en.submitPin("1111").ok)
        assertTrue(en.submitPin("2468").ok)
        assertFalse(en.decide().locked)

        en.endUnlock("test")
        en.addPenalty(15, "gestört")
        assertTrue(PenaltyPolicy.isPenaltyReason(en.decide().reason))
        en.tickPenalty(600, screenOn = false)          // Bildschirm aus: Countdown steht
        assertEquals(900L, en.penaltySeconds())
        en.tickPenalty(900, screenOn = true)
        assertFalse(en.decide().locked)
    }

    @Test fun tamperLockKeepsMessageUntilPin() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val (h, s) = PinHasher.hash("2468", 1000)
        val st = RuntimeState()
        val en = Enforcer(clock, MemAudit(), st, {})
        en.setConfig(cfg().copy(pinHash = h, pinSalt = s))
        en.forceLock("LÖSCHVERSUCH", "Bleibt gesperrt")
        assertEquals("Bleibt gesperrt", en.decide().reason)
        // Zustand überlebt Neustart
        val again = RuntimeState.fromJson(st.toJson())
        assertTrue(again.forcedLock); assertEquals("Bleibt gesperrt", again.forcedLockMessage)
        assertTrue(en.submitPin("2468").ok)
        assertFalse(en.decide().locked)
        assertEquals("", st.forcedLockMessage)
    }

    // ---------- Eltern-Sofortsperre endet mit dem Tageswechsel (Löschversuch-Sperre nicht) ----------

    private fun forcedEnforcer(clock: FakeClock, st: RuntimeState, audit: Audit = MemAudit(), config: LockConfig = cfg()): Enforcer {
        val (h, s) = PinHasher.hash("2468", 1000)
        return Enforcer(clock, audit, st, {}).also { it.setConfig(config.copy(pinHash = h, pinSalt = s)) }
    }

    @Test fun parentForcedLockEndsWithNewDay() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState()
        val audit = MemAudit()
        val en = forcedEnforcer(clock, st, audit)
        en.forceLock("Fern-Befehl")
        assertEquals("2026-11-02", st.forcedLockDay)
        assertTrue(audit.lines.any { it == "LOCK\tSofortsperre: Fern-Befehl – gesperrt bis zum Tageswechsel oder bis zur Freigabe durch Eltern" })
        val d = en.decide()
        assertTrue(d.locked)
        assertTrue("Text beginnt wie vom Server erwartet", d.reason.startsWith("Mama oder Papa haben"))
        assertEquals("Mama oder Papa haben das Handy für heute gesperrt. Morgen geht es weiter. 💛", d.reason)
        clock.t = LocalDateTime.of(2026, 11, 2, 23, 59)
        assertTrue("am selben Tag noch gesperrt", en.decide().locked)
        assertTrue(st.forcedLock)

        clock.t = LocalDateTime.of(2026, 11, 3, 0, 0)
        assertFalse("nach Tageswechsel frei", en.decide().locked)
        assertFalse(st.forcedLock)
        assertEquals("", st.forcedLockDay)
        assertTrue(audit.lines.any { it == "LOCK\tSofortsperre endet mit dem neuen Tag (gesperrt am 2026-11-02)" })
    }

    @Test fun afterNewDayScheduleAndBudgetApplyAgain() {
        // Zeitplan: Mo 21:00 – Di 07:00. Gesperrt Mo 15:00 → Di 00:00 gilt nur noch der Zeitplan, ab 07:00 frei.
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState()
        val en = forcedEnforcer(clock, st, config = cfg(listOf(night), budget = 60))
        en.forceLock("Fern-Befehl")
        clock.t = LocalDateTime.of(2026, 11, 3, 1, 0)
        val d = en.decide()
        assertTrue("Schlafenszeit sperrt weiter", d.locked)
        assertFalse(d.reason.startsWith("Mama oder Papa haben"))
        assertFalse(st.forcedLock)
        clock.t = LocalDateTime.of(2026, 11, 3, 7, 0)
        assertFalse(en.decide().locked)
        // Tageslimit startet neu: mit 60 Min. verbrauchter Zeit am neuen Tag gesperrt, vorher nicht.
        repeat(60) { clock.t = clock.t.plusMinutes(1); en.accrueUsage(60) }
        assertTrue(en.decide().locked)
        assertFalse(st.forcedLock)
    }

    @Test fun tamperLockSurvivesNewDay() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState()
        val en = forcedEnforcer(clock, st)
        en.forceLock("Löschversuch", "Bleibt gesperrt")
        clock.t = LocalDateTime.of(2026, 11, 3, 0, 5)
        assertTrue(en.decide().locked); assertEquals("Bleibt gesperrt", en.decide().reason)
        clock.t = LocalDateTime.of(2026, 11, 9, 12, 0)
        assertTrue(en.decide().locked); assertEquals("Bleibt gesperrt", en.decide().reason)
        assertTrue(st.forcedLock)
        assertTrue(en.submitPin("2468").ok)
        assertFalse(en.decide().locked)
        assertFalse(st.forcedLock); assertEquals("", st.forcedLockDay); assertEquals("", st.forcedLockMessage)
    }

    @Test fun parentLockDoesNotSoftenTamperLock() {
        // Löschversuch-Sperre läuft, dann drücken Eltern „Sofort sperren“: bleibt streng, läuft NICHT mit dem Tag ab.
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState()
        val en = forcedEnforcer(clock, st)
        en.forceLock("Löschversuch", "Bleibt gesperrt")
        en.forceLock("Fern-Befehl")
        assertEquals("Bleibt gesperrt", st.forcedLockMessage)
        clock.t = LocalDateTime.of(2026, 11, 4, 12, 0)
        assertTrue(en.decide().locked); assertEquals("Bleibt gesperrt", en.decide().reason)
        assertTrue(st.forcedLock)
    }

    @Test fun legacyForcedLockWithoutDayGetsStampedAndEndsNextDay() {
        // Sperre aus einer älteren App-Version: forcedLock=true, aber kein Tag gespeichert.
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState().apply { forcedLock = true }
        val en = forcedEnforcer(clock, st)
        assertEquals("", st.forcedLockDay)
        assertTrue(en.decide().locked)
        assertEquals("Tag wird gestempelt", "2026-11-02", st.forcedLockDay)
        assertTrue(st.forcedLock)
        clock.t = LocalDateTime.of(2026, 11, 2, 22, 0)
        assertTrue("am selben Tag weiter gesperrt", en.decide().locked)
        clock.t = LocalDateTime.of(2026, 11, 3, 8, 0)
        assertFalse("am nächsten Tag frei", en.decide().locked)
        assertFalse(st.forcedLock)
        assertEquals("", st.forcedLockDay)
    }

    @Test fun forcedLockStaysWhenClockSetBack() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState()
        val en = forcedEnforcer(clock, st)
        en.forceLock("Fern-Befehl")
        clock.t = LocalDateTime.of(2026, 11, 1, 15, 0)       // Uhr einen Tag zurück
        assertTrue(en.decide().locked)
        assertTrue(st.forcedLock); assertEquals("2026-11-02", st.forcedLockDay)
        clock.t = LocalDateTime.of(2026, 11, 2, 16, 0)       // wieder am Sperrtag
        assertTrue(en.decide().locked)
        clock.t = LocalDateTime.of(2026, 11, 3, 0, 1)
        assertFalse(en.decide().locked)
    }

    @Test fun forcedLockDaySurvivesJsonRoundTripAndIsClearedOnUnlock() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState()
        val en = forcedEnforcer(clock, st)
        en.forceLock("Fern-Befehl")
        val again = RuntimeState.fromJson(JSONObject(st.toJson().toString()))
        assertTrue(again.forcedLock); assertEquals("2026-11-02", again.forcedLockDay)
        // alter Zustand ohne das Feld → leer
        assertEquals("", RuntimeState.fromJson(JSONObject("""{"forcedLock":true}""")).forcedLockDay)

        en.remoteUnlock(30, "Eltern")
        assertFalse(st.forcedLock); assertEquals("", st.forcedLockDay)
        en.forceLock("Fern-Befehl")
        assertTrue(en.submitPin("2468").ok)
        assertEquals("", st.forcedLockDay)
    }

    @Test fun incompleteGuardLocksUnlessPinGrace() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val (h, s) = PinHasher.hash("2468", 1000)
        val en = Enforcer(clock, MemAudit(), RuntimeState(), {})
        en.setConfig(cfg().copy(pinHash = h, pinSalt = s))
        en.guardIncomplete = "Schutz aus"
        assertTrue(en.decide().locked); assertEquals("Schutz aus", en.decide().reason)
        assertTrue(en.submitPin("2468", 30).ok)
        assertFalse("Eltern-PIN gibt trotzdem frei", en.decide().locked)
        clock.t = clock.t.plusMinutes(31)
        assertTrue(en.decide().locked)
        en.guardIncomplete = null
        assertFalse(en.decide().locked)
    }

    @Test fun tamperRuleSettingsPages() {
        val st = "com.android.settings"
        val add = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"
        assertEquals(TamperRule.Kind.ADMIN_PAGE, TamperRule.classify(st, add, adminActive = true))
        assertEquals(TamperRule.Kind.ADMIN_PAGE, TamperRule.classify(st, "com.android.settings.DeviceAdminAdd", adminActive = true))
        assertEquals("Wieder-Einschalten erlaubt", TamperRule.Kind.NONE, TamperRule.classify(st, add, adminActive = false))
        assertEquals(TamperRule.Kind.APP_INFO, TamperRule.classify(st, "com.android.settings.applications.InstalledAppDetailsTop", true))
        assertEquals(TamperRule.Kind.NONE, TamperRule.classify(st, "com.android.settings.Settings", true))
        assertEquals(TamperRule.Kind.NONE, TamperRule.classify("com.example.game", "x.DeviceAdminAdd", true))
        assertEquals(TamperRule.Kind.NONE, TamperRule.classify(st, null, true))
    }

    @Test fun pinLockoutAfterEightFailures() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val (h, s) = PinHasher.hash("2468", 1000)
        val en = Enforcer(clock, MemAudit(), RuntimeState(), {})
        en.setConfig(cfg().copy(pinHash = h, pinSalt = s, pinPenaltyMinutes = 0))
        repeat(8) { assertFalse(en.checkPin("0000").ok) }
        assertFalse("nach 8 Fehlversuchen auch richtige PIN gesperrt", en.checkPin("2468").ok)
    }

    // ---------- Strafe bei EINER falschen Eltern-PIN (14.12.2026) ----------

    private fun pinEnforcer(clock: FakeClock, st: RuntimeState, audit: MemAudit, penalty: Int = 120,
                            windows: List<ScheduleWindow> = emptyList()): Enforcer {
        val (h, s) = PinHasher.hash("2468", 1000)
        return Enforcer(clock, audit, st, {}, isMaster = { it == "MASTER-TEST" }).also {
            it.setConfig(cfg(windows).copy(pinHash = h, pinSalt = s, pinPenaltyMinutes = penalty))
        }
    }

    @Test fun pinPenaltyDefaultsTo120AndZeroDisables() {
        val base = JSONObject().put("pinHash", "x")
        assertEquals(120, LockConfig.fromJson(base).pinPenaltyMinutes)
        assertEquals(0, LockConfig.fromJson(JSONObject().put("pinPenaltyMinutes", 0)).pinPenaltyMinutes)
        assertEquals(45, LockConfig.fromJson(JSONObject().put("pinPenaltyMinutes", 45)).pinPenaltyMinutes)
        assertEquals(120, LockConfig.fromJson(JSONObject().put("pinPenaltyMinutes", JSONObject.NULL)).pinPenaltyMinutes)
    }

    @Test fun oneWrongPinLocksWithPenaltyAndRejectsCorrectPin() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState(); val audit = MemAudit()
        val en = pinEnforcer(clock, st, audit)
        assertFalse(en.decide().locked)

        val r = en.submitPin("1111")
        assertFalse(r.ok); assertTrue(r.lockout); assertEquals(120, r.penaltyMinutes)
        assertTrue(en.pinLockedOut()); assertTrue(st.pinLockout)
        assertEquals(120 * 60L, en.penaltySeconds())
        val d = en.decide()
        assertTrue(d.locked); assertTrue(d.reason.startsWith(PenaltyPolicy.PIN_REASON_PREFIX))
        assertTrue("bleibt als Auszeit erkennbar", PenaltyPolicy.isPenaltyReason(d.reason))
        assertTrue(audit.lines.contains("PIN\tFalsch – Strafe 120 min, PIN gesperrt"))
        assertFalse("nie eingetippte Ziffern loggen", audit.lines.any { "1111" in it || "2468" in it })

        // Auch die richtige PIN wird jetzt abgelehnt – ohne neue Strafe.
        val again = en.submitPin("2468")
        assertFalse(again.ok); assertTrue(again.lockout); assertEquals(0, again.penaltyMinutes)
        assertFalse(en.checkPin("2468").ok)
        assertEquals(120 * 60L, en.penaltySeconds())
        assertTrue(en.decide().locked)
        assertEquals(2, audit.lines.count { it == "PIN\tAbgelehnt: gesperrt nach falscher PIN – nur Eltern-App" })

        // Heartbeat meldet die Sperre; Zustand überlebt Neustart.
        assertTrue(en.buildStatus("t", true, 0).getBoolean("pinLockout"))
        assertTrue(RuntimeState.fromJson(st.toJson()).pinLockout)
    }

    @Test fun pinLockoutEndsWhenPenaltyRunsOut() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState(); val audit = MemAudit()
        val en = pinEnforcer(clock, st, audit, penalty = 10)
        assertFalse(en.checkPin("0000").ok)
        en.tickPenalty(300, screenOn = false)          // Bildschirm aus: steht
        assertEquals(600L, en.penaltySeconds())
        en.tickPenalty(599, screenOn = true)
        assertTrue(en.pinLockedOut())
        en.tickPenalty(1, screenOn = true)
        assertFalse(en.pinLockedOut()); assertFalse(st.pinLockout)
        assertFalse(en.decide().locked)
        assertFalse(en.buildStatus("t", true, 0).getBoolean("pinLockout"))
        val ok = en.submitPin("2468")
        assertTrue(ok.ok)
        assertTrue(audit.lines.any { it.startsWith("PIN\tKorrekt – ") })
    }

    @Test fun pinLockoutLiftedByClearTimeoutUnlockAndMaster() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        // clearTimeout
        run {
            val st = RuntimeState(); val en = pinEnforcer(clock, st, MemAudit())
            en.checkPin("0000")
            en.clearPenalty("Eltern")
            assertFalse(en.pinLockedOut()); assertFalse(en.decide().locked)
            assertTrue(en.checkPin("2468").ok)
        }
        // unlock (Fern-Entsperren)
        run {
            val st = RuntimeState(); val en = pinEnforcer(clock, st, MemAudit())
            en.checkPin("0000")
            en.remoteUnlock(30, "Fern-Entsperrung (Admin)")
            assertFalse(en.pinLockedOut()); assertFalse(en.decide().locked)
            assertEquals(0L, en.penaltySeconds())
        }
        // Master-PIN hebt alles auf (auch am Sperrbildschirm)
        run {
            val st = RuntimeState(); val audit = MemAudit(); val en = pinEnforcer(clock, st, audit)
            en.submitPin("0000")
            val m = en.submitPin("MASTER-TEST")
            assertTrue(m.ok); assertTrue(m.master)
            assertFalse(en.pinLockedOut()); assertFalse(en.decide().locked)
            assertTrue(audit.lines.any { it.startsWith("PIN\tMASTER-PIN akzeptiert") })
        }
    }

    @Test fun pinLockoutStaysLockedDuringScheduleWindow() {
        val clock = FakeClock(monday2130)
        val st = RuntimeState(); val en = pinEnforcer(clock, st, MemAudit(), windows = listOf(night))
        en.submitPin("0000")
        assertTrue(en.decide().locked)
        assertTrue(en.pinLockedOut())
        en.tickPenalty(7200, screenOn = true)            // Zeitplan sperrt ohnehin → Auszeit tickt nicht (wie bisher)
        assertEquals(7200L, en.penaltySeconds())
        assertTrue(en.pinLockedOut())
        assertFalse("richtige PIN hilft auch nachts nicht", en.submitPin("2468").ok)
        assertTrue(en.decide().locked)
    }

    @Test fun pinPenaltyZeroKeepsOldBehavior() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val st = RuntimeState(); val en = pinEnforcer(clock, st, MemAudit(), penalty = 0)
        val r = en.submitPin("0000")
        assertFalse(r.ok); assertFalse(r.lockout)
        assertFalse(en.pinLockedOut()); assertFalse(en.decide().locked)
        assertTrue(en.submitPin("2468").ok)
    }

    @Test fun usageCountsTowardBudget() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 2, 15, 0))
        val (h, s) = PinHasher.hash("2468", 1000)
        val en = Enforcer(clock, MemAudit(), RuntimeState(), {})
        en.setConfig(cfg(budget = 2).copy(pinHash = h, pinSalt = s))
        repeat(24) { clock.t = clock.t.plusSeconds(5); en.accrueUsage(5) }
        assertTrue(en.decide().locked)
        assertEquals(1, en.todaySegments().size)
        assertEquals("15:00", en.todaySegments()[0].start)
    }

    @Test fun pbkdf2MatchesPython() {
        val f = fixture()
        val c = LockConfig.fromJson(SignatureVerifier(f.getString("publicKeyPem")).openJson(SignedEnvelope.fromJson(f.getJSONObject("config")))!!)
        assertTrue(PinHasher.verify(f.getString("pin"), c.pinHash, c.pinSalt, c.pinIterations))
        assertFalse(PinHasher.verify("2469", c.pinHash, c.pinSalt, c.pinIterations))
    }

    @Test fun serverSignaturesVerify() {
        val f = fixture()
        val v = SignatureVerifier(f.getString("publicKeyPem"))
        val c = LockConfig.fromJson(v.openJson(SignedEnvelope.fromJson(f.getJSONObject("config")))!!)
        assertEquals(7L, c.configVersion)
        assertEquals(1260, c.windows[0].startMinute)
        assertEquals(180, c.effectiveDailyBudget(6))
        assertEquals(90, c.effectiveDailyBudget(3))

        val cmd = DeviceCommand.fromJson(v.openJson(SignedEnvelope.fromJson(f.getJSONObject("command")))!!)
        assertEquals(CommandType.TIMEOUT, cmd.type)
        assertEquals(15, cmd.unlockMinutes)

        assertNull("manipulierte Nutzlast", v.openJson(SignedEnvelope.fromJson(f.getJSONObject("tampered"))))
        assertTrue(v.verify("android|1.2.3|abc".toByteArray(), java.util.Base64.getDecoder().decode(f.getString("manifestSignature"))))
        assertFalse(v.verify("android|1.2.4|abc".toByteArray(), java.util.Base64.getDecoder().decode(f.getString("manifestSignature"))))
    }

    @Test fun productionKeyParses() {
        assertNotNull(SignatureVerifier())
    }

    @Test fun windowDaysAcceptNamesAndNumbers() {
        val w = ScheduleWindow.fromJson(JSONObject("""{"days":["monday",3,"6"],"startMinute":1,"endMinute":2}"""))
        assertEquals(listOf(1, 3, 6), w.days)
    }

    @Test fun stateRoundTrip() {
        val s = RuntimeState().apply { forcedLock = true; forcedLockDay = "2026-11-02"; penaltySecondsRemaining = 42; suspendedPackages.add("a.b") }
        s.addUsage(java.time.LocalDate.of(2026, 11, 2), 1000, 30)
        val r = RuntimeState.fromJson(JSONObject(s.toJson().toString()))
        assertTrue(r.forcedLock); assertEquals("2026-11-02", r.forcedLockDay); assertEquals(42L, r.penaltySecondsRemaining)
        assertEquals(listOf("a.b"), r.suspendedPackages); assertEquals(1, r.usageSegmentsToday.size)
    }

    // ---------- 1.0.5: Gegenprobe mit Android, Tag rückwärts, Messenger-Zeit ----------

    @Test fun screenLedgerCountsOnlyInteractiveAndUnlocked() {
        val L = ScreenLedger
        fun ev(t: Long, type: Int) = ScreenLedger.Ev(t, type)
        val ev = listOf(
            ev(1_000, L.SCREEN_ON), ev(1_000, L.KEYGUARD_SHOWN),   // an, aber Sperrbildschirm
            ev(11_000, L.KEYGUARD_HIDDEN),                          // ab 11 s wirklich benutzbar
            ev(71_000, L.SCREEN_OFF),                               // 60 s benutzt
            ev(200_000, L.SCREEN_ON), ev(200_000, L.KEYGUARD_SHOWN), // nur Uhrzeit geguckt
            ev(205_000, L.SCREEN_OFF),
        )
        assertEquals(60L, L.interactiveUnlockedSeconds(ev, 0, 300_000))
        // Zustand vor dem Fenster zählt: ab 11 s offen, Fenster beginnt bei 31 s → 40 s
        assertEquals(40L, L.interactiveUnlockedSeconds(ev, 31_000, 300_000))
        // Ohne jedes Sperrbildschirm-Ereignis (Gerät ohne Sperre): „an" allein zählt
        val noKg = listOf(ev(0, L.SCREEN_ON), ev(30_000, L.SCREEN_OFF))
        assertEquals(30L, L.interactiveUnlockedSeconds(noKg, 0, 100_000))
        // Unbekannter Anfangszustand = aus
        assertEquals(0L, L.interactiveUnlockedSeconds(emptyList(), 0, 100_000))
    }

    @Test fun crossCheckAddsOnlyGrowthSinceLastCheckAndOnlyAboveThreshold() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 4, 12, 0))
        val audit = MemAudit()
        val st = RuntimeState()
        val en = Enforcer(clock, audit, st, {})
        en.setConfig(cfg(budget = 60))
        en.accrueUsage(600); en.accrueOn(600, false)   // FrohLock zählte 10 Min (Dienst ruft beides je Takt)
        assertEquals(10, en.todayUsageMinutes())
        // Erster Abgleich mitten am Tag: nur Basis setzen, nie nachzählen (Update mitten am Tag).
        assertEquals(0, en.crossCheck(3_600))
        // Android wächst um 20 Min, FrohLock sah nur 2 Min → 18 Min nachgezählt
        en.accrueUsage(120); en.accrueOn(120, false)
        assertEquals(18, en.crossCheck(3_600 + 1_200))
        assertEquals(10 + 2 + 18, en.todayUsageMinutes())
        assertEquals(18, en.todayMissedMinutes())
        assertTrue(audit.lines.any { it.startsWith("LUECKE\t⚠") && it.contains("nachgezählt") })
        // Kleine Takt-Abweichung (< 5 Min) wird ignoriert
        en.accrueUsage(100); en.accrueOn(100, false)
        assertEquals(0, en.crossCheck(3_600 + 1_200 + 100 + 200))
        assertEquals(31, en.todayUsageMinutes())
        // Nachgezählte Zeit zählt aufs Limit
        en.accrueUsage(30 * 60)
        assertTrue(en.decide().locked)
    }

    @Test fun backwardsDayDoesNotResetUsage() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 4, 20, 0))
        val audit = MemAudit()
        val st = RuntimeState()
        val en = Enforcer(clock, audit, st, {})
        en.setConfig(cfg(budget = 60))
        en.accrueUsage(50 * 60)
        assertEquals(50, en.todayUsageMinutes())
        // Uhr/Zeitzone zurückgedreht: „gestern"
        clock.t = LocalDateTime.of(2026, 11, 3, 23, 0)
        assertEquals(50, en.todayUsageMinutes())
        en.accrueUsage(10 * 60)
        assertEquals(60, en.todayUsageMinutes())
        assertTrue(en.decide().locked)
        assertEquals(1, audit.lines.count { it.contains("NICHT zurückgesetzt") })
        // Echter neuer Tag setzt zurück
        clock.t = LocalDateTime.of(2026, 11, 5, 8, 0)
        assertEquals(0, en.todayUsageMinutes())
        assertFalse(en.decide().locked)
    }

    @Test fun allowedAppTimeInLockIsReportedButNotCounted() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 4, 12, 0))
        val st = RuntimeState()
        val en = Enforcer(clock, MemAudit(), st, {})
        en.setConfig(cfg(budget = 60))
        en.accrueOn(300, lockedInAllowedApp = true)
        en.accrueOn(120, lockedInAllowedApp = false)
        assertEquals(5, en.todayAllowedInLockMinutes())
        assertEquals(7, en.todayOnMinutes())
        assertEquals(0, en.todayUsageMinutes())
    }

    @Test fun stateKeepsNewCountersAndDefaultsOnSecondsForOldState() {
        val s = RuntimeState()
        s.addUsage(java.time.LocalDate.of(2026, 11, 4), 1000, 600)
        s.addOn(java.time.LocalDate.of(2026, 11, 4), 700, true)
        s.addMissedUsage(java.time.LocalDate.of(2026, 11, 4), 300)
        val r = RuntimeState.fromJson(JSONObject(s.toJson().toString()))
        assertEquals(900L, r.usageSecondsToday); assertEquals(1000L, r.onSecondsToday)
        assertEquals(700L, r.allowedInLockSecondsToday); assertEquals(300L, r.missedSecondsToday)
        // Zustand aus 1.0.4 (ohne die Felder): Gesehenes = Gezähltes
        val old = RuntimeState.fromJson(JSONObject("""{"usageDay":"2026-11-04","usageSecondsToday":1234}"""))
        assertEquals(1234L, old.onSecondsToday); assertEquals(-1L, old.ledgerBaseAndroidSeconds)
    }
}

class ForegroundRuleTests {
    private val system = setOf("com.android.permissioncontroller", "com.google.android.photopicker", "android")

    @Test fun `System-Dialog erbt die echte App darunter`() {
        // Spiel + Berechtigungsdialog → weiterhin das Spiel (nicht erlaubt → Overlay bleibt).
        assertEquals("com.game", ForegroundRule.effective("com.android.permissioncontroller", "com.game", system))
        // Telegram + Fotoauswahl → weiterhin Telegram (erlaubt, wenn Telegram erlaubt ist).
        assertEquals("org.telegram.messenger", ForegroundRule.effective("com.google.android.photopicker", "org.telegram.messenger", system))
    }

    @Test fun `echte App bleibt sie selbst`() {
        assertEquals("com.game", ForegroundRule.effective("com.game", "org.telegram.messenger", system))
        assertEquals("org.telegram.messenger", ForegroundRule.effective("org.telegram.messenger", "com.game", system))
    }

    @Test fun `unbekannt bleibt unbekannt`() {
        assertNull(ForegroundRule.effective(null, "com.game", system))
        // Dialog ohne bekannte App darunter → unbekannt → nicht erlaubt.
        assertNull(ForegroundRule.effective("android", null, system))
    }

    @Test
    fun sharedDailyAccountLocksOnCombinedTime() {
        // Daniel 19.11.2026: 2 Std am Tag – egal ob Laptop oder Handy.
        val clock = FakeClock(LocalDateTime.of(2026, 11, 19, 15, 0))
        val st = RuntimeState()
        val en = Enforcer(clock, MemAudit(), st, {})
        en.setConfig(cfg(budget = 120))
        en.accrueUsage(80 * 60)                                       // Handy selbst: 80 Min
        assertFalse(en.decide().locked)
        assertEquals(40, en.minutesUntilLock())

        assertTrue(en.setSharedUsage("2026-11-19", 30, "Laptop renat 30 Min", 100))
        assertFalse(en.decide().locked)                               // 110 von 120
        assertEquals(110, en.todayUsageMinutes())
        assertEquals(10, en.minutesUntilLock())
        assertFalse("gleicher Stand -> nichts zu tun", en.setSharedUsage("2026-11-19", 30, "Laptop renat 30 Min", 110))

        assertTrue(en.setSharedUsage("2026-11-19", 40, "Laptop renat 40 Min", 120))
        val d = en.decide()
        assertTrue(d.locked)
        assertTrue(d.reason, d.reason.contains("120/120") && d.reason.contains("40 min am anderen Gerät"))

        // Älterer (wieder eingespielter) Stand und anderer Tag werden verworfen.
        assertFalse(en.setSharedUsage("2026-11-19", 0, "", 50))
        assertFalse(en.setSharedUsage("2026-11-18", 0, "", 500))
        assertTrue(en.decide().locked)

        // Heartbeat meldet nur die eigene Zeit (Server addiert selbst), Zustand überlebt Neustart.
        assertEquals(80, en.buildStatus("1.0.8", true, 0).getInt("usageMinutesToday"))
        assertEquals(40, RuntimeState.fromJson(st.toJson()).otherDevicesMinutes(java.time.LocalDate.of(2026, 11, 19)))

        // Neuer Tag: fremde Minuten zählen nicht mehr.
        clock.t = LocalDateTime.of(2026, 11, 20, 9, 0)
        assertFalse(en.decide().locked)
        assertEquals(0, en.todayOtherDevicesMinutes())
    }

    @Test
    fun sharedUsageCommandParses() {
        val o = JSONObject("""{"commandId":"x","deviceId":"d","type":9,"issuedAtUnix":5,"expiresAtUnix":605,
            "payload":{"day":"2026-11-19","minutes":"30","detail":"renat handy 30 Min"}}""")
        val c = DeviceCommand.fromJson(o)
        assertEquals(CommandType.SHARED_USAGE, c.type)
        assertEquals("30", c.payload!!.getString("minutes"))
    }

    @Test
    fun parentMessageStaysUntilRead() {
        val clock = FakeClock(LocalDateTime.of(2026, 11, 20, 8, 0))
        val st = RuntimeState()
        val en = Enforcer(clock, MemAudit(), st, {})
        en.setMessage(ParentMessage("m1", "З днем народження, Ренате!", "Текст", "Дякую! 💛"))
        val again = RuntimeState.fromJson(st.toJson())          // überlebt Neustart
        assertEquals("Дякую! 💛", again.message!!.button)
        en.messageRead("andere-id")
        assertNotNull(en.pendingMessage)
        en.messageRead("m1")
        assertNull(en.pendingMessage)
    }

    @Test fun uncountedOnlyForRealExceptionApp() {
        val system = setOf("com.android.permissioncontroller", "com.google.android.photopicker")
        val un = listOf("com.duolingo")
        assertTrue(ForegroundRule.isUncounted("com.duolingo", null, system, un, "de.froehlichdienste.frohlock"))
        // Dialog über der Ausnahme-App erbt „zählt nicht“, Dialog über einem Spiel zählt.
        assertTrue(ForegroundRule.isUncounted("com.google.android.photopicker", "com.duolingo", system, un, "x"))
        assertFalse(ForegroundRule.isUncounted("com.android.permissioncontroller", "com.game", system, un, "x"))
        // Unbekannt / andere App / keine Ausnahmen → zählt.
        assertFalse(ForegroundRule.isUncounted(null, "com.duolingo", system, un, "x"))
        assertFalse(ForegroundRule.isUncounted("com.game", "com.duolingo", system, un, "x"))
        assertFalse(ForegroundRule.isUncounted("com.duolingo", null, system, emptyList(), "x"))
        assertFalse(ForegroundRule.isUncounted("own.app", null, system, listOf("own.app"), "own.app"))
    }

    @Test fun configReadsUncountedApps() {
        val c = LockConfig.fromJson(org.json.JSONObject().put("uncountedApps", org.json.JSONArray(listOf("com.duolingo", " "))))
        assertEquals(listOf("com.duolingo"), c.uncountedApps)
        assertEquals(emptyList<String>(), LockConfig.fromJson(org.json.JSONObject()).uncountedApps)
    }

    @Test fun exemptTimeDoesNotCountAndResetsNextDay() {
        val st = RuntimeState()
        val d = java.time.LocalDate.of(2026, 11, 21)
        st.addUsage(d, 1_000, 120)
        st.addExempt(d, 600)
        assertEquals(2, st.usageMinutes(d))
        assertEquals(10, st.exemptMinutes(d))
        val back = RuntimeState.fromJson(st.toJson())
        assertEquals(10, back.exemptMinutes(d))
        st.rollDay(d.plusDays(1))
        assertEquals(0, st.exemptMinutes(d.plusDays(1)))
    }
}
