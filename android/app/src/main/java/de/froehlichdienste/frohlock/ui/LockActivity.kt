package de.froehlichdienste.frohlock.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import de.froehlichdienste.frohlock.android.DeviceOwner
import de.froehlichdienste.frohlock.android.Guard
import de.froehlichdienste.frohlock.android.GuardService
import de.froehlichdienste.frohlock.android.Tamper
import de.froehlichdienste.frohlock.android.WeakGuard
import de.froehlichdienste.frohlock.core.PenaltyPolicy
import de.froehlichdienste.frohlock.core.UsageTimeline
import java.lang.ref.WeakReference
import java.time.LocalTime

/**
 * Sperrbildschirm. Als Geräte-Verwalter läuft er im Sperr-Modus (Lock Task): Home, Übersicht und
 * Benachrichtigungen sind aus, nur Telefon/Wecker bleiben erreichbar. Aufheben nur per Eltern-PIN,
 * Fern-Entsperren, Master-PIN – oder wenn die Sperrzeit von selbst endet.
 */
class LockActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var emoji: TextView
    private lateinit var title: TextView
    private lateinit var body: TextView
    private lateinit var big: TextView
    private lateinit var timeline: TimelineView
    private lateinit var calc: TextView
    private lateinit var sweet: TextView
    private lateinit var pinPanel: LinearLayout
    private lateinit var pinMsg: TextView
    private lateinit var pinField: android.widget.EditText
    private lateinit var pinToggle: View
    private lateinit var pinRow: View
    private lateinit var pinHead: TextView
    private lateinit var lockoutMsg: TextView
    private lateinit var emergencyKey: View
    private lateinit var parentButton: android.widget.Button
    /** Während der PIN-Sperre: Eltern haben „Notfall-Schlüssel“ getippt → Feld nur für die Master-PIN. */
    private var masterMode = false
    private lateinit var rearm: View
    private var sweetIdx = -1
    private var leaving = false

    private val refresher = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Guard.init(this)
        instances.add(WeakReference(this))
        Ui.nightBackground(this)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { /* Zurück = nichts */ }
        }

        val root = FrameLayout(this)
        root.addView(StarSkyView(this), FrameLayout.LayoutParams(-1, -1))
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val col = Ui.column(this, 28).apply { gravity = Gravity.CENTER_HORIZONTAL }
        col.addView(View(this), LinearLayout.LayoutParams(1, Ui.dpi(this, 80)))
        emoji = Ui.text(this, "🌙", 64f, center = true).also { col.addView(it) }
        title = Ui.text(this, "", 28f, bold = true, center = true).also { col.addView(it) }
        body = Ui.text(this, "", 18f, 0xE6FFFFFF.toInt(), center = true).also { col.addView(it) }
        big = Ui.text(this, "", 54f, Ui.ACCENT, bold = true, center = true).also { col.addView(it) }
        timeline = TimelineView(this).also { col.addView(it) }
        calc = Ui.text(this, "", 15f, 0xCCFFFFFF.toInt(), center = true).also { col.addView(it) }
        sweet = Ui.text(this, "", 16f, 0xB3FFFFFF.toInt(), center = true).also {
            (it.layoutParams as LinearLayout.LayoutParams).topMargin = Ui.dpi(this, 18); col.addView(it)
        }

        val spacer = View(this)
        col.addView(spacer, LinearLayout.LayoutParams(1, 0, 1f))

        pinPanel = Ui.card(this).apply { visibility = View.GONE }
        val pin = Ui.pinInput(this)
        pinField = pin
        pinMsg = Ui.text(this, "Wie lange soll ${Guard.deviceWord()} frei sein?", 15f, 0xDDFFFFFF.toInt())
        pinHead = Ui.text(this, "Für Mama und Papa", 18f, bold = true)
        pinPanel.addView(pinHead)
        // PIN-Sperre nach einer falschen Eingabe: kein PIN-Feld, nur ein lieber Hinweis mit Countdown.
        lockoutMsg = Ui.text(this, "", 16f, 0xEEFFFFFF.toInt()).apply { visibility = View.GONE }
        pinPanel.addView(lockoutMsg)
        pinPanel.addView(pin)
        pinToggle = Ui.keyboardToggle(this, pin)
        pinPanel.addView(pinToggle)
        pinPanel.addView(pinMsg)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, mins) in listOf("30 Min" to 30, "1 Std" to 60, "2 Std" to 120)) {
            row.addView(Ui.button(this, label) { submit(pin.text.toString(), mins); pin.setText("") }.apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = Ui.dpi(context, 3); marginEnd = Ui.dpi(context, 3) }
            })
        }
        pinRow = row
        pinPanel.addView(row)
        emergencyKey = Ui.button(this, "🗝  Notfall-Schlüssel (Master-PIN)", primary = false) {
            masterMode = true; pinMsg.text = "Nur die Master-PIN hilft jetzt."; pinMsg.setTextColor(0xDDFFFFFF.toInt()); refreshPinPanel()
        }.apply { visibility = View.GONE }
        pinPanel.addView(emergencyKey)
        col.addView(pinPanel)

        rearm = Ui.button(this, "🛡️  Schutz wieder einschalten") { de.froehlichdienste.frohlock.android.Tamper.requestAdmin(this) }
            .apply { visibility = View.GONE }
        col.addView(rearm)
        parentButton = Ui.button(this, "🔑  Eltern-PIN", primary = false) {
            pinPanel.visibility = if (pinPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshPinPanel()
        }
        col.addView(parentButton)
        // Immer erlaubt: Telegram, Signal … (Liste kommt aus dem Admin). Im einfachen Modus nur mit
        // Nutzungsdaten-Erlaubnis – sonst könnte FrohLock sie nicht von anderen Apps unterscheiden.
        messengerRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(messengerRow)
        if (DeviceOwner.hasTelephony(this)) {
            col.addView(Ui.button(this, "📞  Anrufen (Notfall, Mama, Papa)", primary = false) { openDialer() })
        }
        scroll.addView(col)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        Ui.fitSystemBars(scroll)
        setContentView(root)
    }

    private var checking = false

    private fun submit(pin: String, minutes: Int) {
        if (pin.isBlank()) { pinMsg.text = "Bitte zuerst die PIN eingeben."; return }
        if (checking) return
        checking = true
        pinMsg.setTextColor(0xDDFFFFFF.toInt())
        pinMsg.text = "Einen Moment …"
        // PBKDF2 mit 210.000 Runden dauert auf einfachen Handys spürbar – nie im Bedien-Thread.
        Thread {
            val r = Guard.enforcer.submitPin(pin, minutes)
            ui.post { checking = false; showPinResult(r) }
        }.start()
    }

    private fun showPinResult(r: de.froehlichdienste.frohlock.core.Enforcer.PinResult) {
        if (r.ok) {
            masterMode = false
            pinMsg.setTextColor(Ui.GOOD)
            pinMsg.text = "Entsperrt ✓"
            GuardService.poke(this)
            refresh()
        } else if (r.lockout) {
            masterMode = false
            pinMsg.text = ""
            GuardService.poke(this)
            // Eltern sollen es gleich in ihrer App sehen: sofort abgleichen (Heartbeat mit pinLockout + Protokoll).
            if (r.penaltyMinutes > 0) GuardService.syncNow(this)
            refresh()
        } else {
            pinMsg.text = if (r.remaining == 0) "Zu viele falsche Versuche heute – bitte die Master-PIN oder das Admin-Web nutzen."
                          else "Das war nicht die richtige PIN. Noch ${r.remaining} Versuche heute."
            pinMsg.setTextColor(Ui.BAD)
        }
    }

    private lateinit var messengerRow: LinearLayout
    private var messengerKey = ""

    private fun refreshMessengers() {
        val canUse = DeviceOwner.isDeviceOwner(this) || de.froehlichdienste.frohlock.android.ForegroundApp.hasAccess(this)
        val apps = if (canUse) de.froehlichdienste.frohlock.android.AllowedApps.installedMessengers(this) else emptyList()
        val key = apps.joinToString { it.first }
        if (key == messengerKey) return
        messengerKey = key
        messengerRow.removeAllViews()
        for ((pkg, label) in apps) {
            messengerRow.addView(Ui.button(this, "💬  $label öffnen", primary = false) {
                de.froehlichdienste.frohlock.android.AllowedApps.launch(this, pkg)
            })
        }
    }

    private fun openDialer() {
        // Nur kurz: Wählen + Gespräch beginnen. Läuft das Gespräch, erkennt FrohLock das selbst.
        callGraceUntilUptime = SystemClock.uptimeMillis() + 60_000
        try { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        lastVisibleUptime = SystemClock.uptimeMillis()
        callGraceUntilUptime = 0
        hideSystemBars()
        refreshMessengers()
        if (!DeviceOwner.isDeviceOwner(this)) de.froehlichdienste.frohlock.android.WeakGuard.setOverlay(this, false)
        if (Guard.enforcer.decide().locked && DeviceOwner.isDeviceOwner(this) && !DeviceOwner.lockTaskActive(this)) {
            try { startLockTask() } catch (e: Exception) { Guard.audit.write("UMGEHUNG", "⚠ Sperr-Modus ließ sich nicht starten: ${e.javaClass.simpleName}") }
        }
        ui.post(refresher)
    }

    override fun onPause() {
        isResumed = false
        lastVisibleUptime = SystemClock.uptimeMillis()
        ui.removeCallbacks(refresher)
        // Einfacher Modus: sofort neu entscheiden, damit das Overlay ohne Lücke kommt.
        if (!leaving) GuardService.poke(this)
        super.onPause()
    }

    override fun onDestroy() {
        instances.removeAll { it.get() == null || it.get() === this }
        super.onDestroy()
    }

    @Deprecated("Zurück bleibt auf dem Sperrbildschirm")
    override fun onBackPressed() { /* nichts */ }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    /** PIN-Bereich je nach PIN-Sperre umschalten (Countdown läuft wie die Auszeit). */
    private fun refreshPinPanel() {
        val e = Guard.enforcer
        val lockedOut = e.pinLockedOut()
        if (!lockedOut) masterMode = false
        val showInput = !lockedOut || masterMode
        val inputVis = if (showInput) View.VISIBLE else View.GONE
        pinField.visibility = inputVis; pinToggle.visibility = inputVis; pinRow.visibility = inputVis
        pinField.isEnabled = showInput
        pinMsg.visibility = if (showInput || pinMsg.text.isNotEmpty()) View.VISIBLE else View.GONE
        emergencyKey.visibility = if (lockedOut && !masterMode) View.VISIBLE else View.GONE
        lockoutMsg.visibility = if (lockedOut) View.VISIBLE else View.GONE
        parentButton.text = if (lockedOut) "🔒  Eltern-PIN macht Pause" else "🔑  Eltern-PIN"
        if (lockedOut) {
            pinHead.text = "Die PIN macht gerade Pause 🔒"
            lockoutMsg.text = "Hier wurde eine falsche PIN eingetippt – das kann passieren. 💛\n" +
                "Darum ist die PIN jetzt eine Weile gesperrt. Mama oder Papa können sie in ihrer App wieder freigeben.\n" +
                "Sonst geht es von selbst weiter in: ${PenaltyPolicy.formatCountdown(e.penaltySeconds())}"
        } else {
            pinHead.text = "Für Mama und Papa"
            if (pinMsg.text.isEmpty()) { pinMsg.setTextColor(0xDDFFFFFF.toInt()); pinMsg.text = "Wie lange soll ${Guard.deviceWord()} frei sein?" }
        }
    }

    private fun refresh() {
        if (isResumed) lastVisibleUptime = SystemClock.uptimeMillis()
        val e = Guard.enforcer
        val d = e.decide()
        if (!d.locked) { leave(); return }
        refreshPinPanel()
        val word = Guard.deviceWord()
        val used = e.todayUsageMinutes()
        val segs = e.todaySegments()
        big.visibility = View.GONE; timeline.visibility = View.GONE; calc.visibility = View.GONE
        rearm.visibility = if (!DeviceOwner.isDeviceOwner(this) && !WeakGuard.isAdminActive(this)) View.VISIBLE else View.GONE
        when {
            d.reason.startsWith(PenaltyPolicy.PIN_REASON_PREFIX) -> {
                emoji.text = "🔒"
                title.text = "Kleine Pause"
                body.text = "Hoppla – das war nicht die richtige PIN. Das ist nicht schlimm, " +
                    "aber jetzt macht ${word} eine Pause. Mama oder Papa können sie in ihrer App aufheben. 💛"
                big.text = PenaltyPolicy.formatCountdown(e.penaltySeconds()); big.visibility = View.VISIBLE
            }
            PenaltyPolicy.isPenaltyReason(d.reason) -> {
                emoji.text = "⏳"
                title.text = "Kurze Auszeit"
                val total = e.penaltyTotalMinutes()
                body.text = "Mama oder Papa waren gerade beschäftigt, und es war zum Glück kein Notfall … " +
                    "Darum macht ${word} jetzt ${if (total > 0) "$total" else "15"} Minuten Pause. 💛"
                big.text = PenaltyPolicy.formatCountdown(e.penaltySeconds()); big.visibility = View.VISIBLE
            }
            d.reason == Tamper.MESSAGE || d.reason == Tamper.INCOMPLETE -> {
                emoji.text = "🛡️"
                title.text = "FrohLock bleibt an"
                body.text = d.reason
            }
            d.reason.startsWith("Sperrfenster") -> {
                emoji.text = "🌙"
                title.text = "Schlafenszeit"
                val end = e.lockWindowEndLabel()
                body.text = "Jetzt ruht sich ${word} aus – und du auch. " +
                    (if (end != null) "Ab $end Uhr geht's weiter. " else "") + "Schlaf schön! ✨"
            }
            d.reason.startsWith("Tageslimit") -> {
                emoji.text = "🌈"
                title.text = "Für heute ist die Bildschirmzeit um"
                body.text = "Du hattest heute ${UsageTimeline.fmtMinutes(used)}. Morgen gibt es neue Zeit. 💛"
                timeline.segments = segs
                timeline.nowMinute = LocalTime.now().let { it.hour * 60 + it.minute }
                timeline.visibility = View.VISIBLE
                calc.text = calcLine(segs, used); calc.visibility = if (calc.text.isNotEmpty()) View.VISIBLE else View.GONE
            }
            else -> {
                emoji.text = "💛"
                title.text = "Kleine Pause"
                body.text = d.reason
            }
        }
        // Nachts Gute-Nacht-Sätze, tagsüber (Limit, Auszeit, Sofortsperre) Tages-Sätze.
        val list = if (d.reason.startsWith("Sperrfenster")) SWEET_NIGHT else SWEET_DAY
        val idx = (SystemClock.uptimeMillis() / 8000 % list.size).toInt() + if (list === SWEET_NIGHT) 0 else 100
        if (idx != sweetIdx) {
            sweetIdx = idx
            sweet.text = list[idx % 100]
        }
    }

    private fun leave() {
        if (leaving) return
        leaving = true
        try { if (DeviceOwner.lockTaskActive(this)) stopLockTask() } catch (_: Exception) { }
        finish()
    }

    companion object {
        @Volatile var isResumed = false; private set
        @Volatile var lastVisibleUptime = 0L; private set
        /** Nach „Anrufen" darf die Telefon-App 60 s vorne sein, bis das Gespräch läuft (danach Audio-Modus). */
        @Volatile var callGraceUntilUptime = 0L
        private val instances = mutableListOf<WeakReference<LockActivity>>()

        fun finishAll() {
            Handler(Looper.getMainLooper()).post { instances.mapNotNull { it.get() }.forEach { it.leave() } }
        }

        private val SWEET_NIGHT = listOf(
            "Die Sterne passen heute auf dich auf. ⭐",
            "Der Mond sagt: Gute Nacht, kleiner Schatz. 🌙",
            "Morgen wartet ein neuer, schöner Tag auf dich. ☀️",
            "Auch Handys und Tablets brauchen mal eine Pause. 😴",
            "Mama und Papa haben dich ganz doll lieb. 💛",
        )
        private val SWEET_DAY = listOf(
            "Lies doch ein Buch oder spiel etwas Schönes. 📚",
            "Wie wär's mit einer Runde draußen? 🌳",
            "Mal doch ein Bild – vielleicht für Mama oder Papa? 🎨",
            "Auch Handys und Tablets brauchen mal eine Pause. 😴",
            "Mama und Papa haben dich ganz doll lieb. 💛",
        )
    }
}
