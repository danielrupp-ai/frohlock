"""Baut die vollständige, signierte LockConfig aus gespeichertem Entwurf + Server-Feldern."""
from __future__ import annotations

import json
import re
import time

from . import db
from .config import settings
from .signing import make_envelope

# Android: Apps, die auch während jeder Sperre offen bleiben. Standard = Telegram + Signal (Daniel 01.11.2026).
DEFAULT_ALLOWED_APPS = ["org.telegram.messenger", "org.telegram.messenger.web", "org.thoughtcrime.securesms"]
# Für die Auswahl im Admin (Name -> Paketnamen).
# Ausnahme für einzelne Apps (Android). Art der Ausnahme ist je App wählbar – „offen" = vorgemerkt, wirkt noch nicht.
APP_EXCEPTION_MODES = {
    "offen": ("Noch nicht festgelegt",
              "Die App ist vorgemerkt, am Handy ändert sich noch nichts."),
    "sperre": ("Auch während der Sperre erlaubt",
               "Die App bleibt in Schlafenszeit, Tageslimit und Auszeit offen (Knopf auf dem Sperrbildschirm). "
               "Außerhalb der Sperre zählt sie ganz normal zur Bildschirmzeit."),
    "zeit": ("Zählt nicht zur Bildschirmzeit",
             "Außerhalb der Sperre frei nutzbar, das Tageslimit sinkt dabei nicht. In der Sperre bleibt sie gesperrt."),
    "beides": ("Immer frei – auch in der Sperre, und zählt nie",
               "Die App ist jederzeit offen und kostet nie Bildschirmzeit."),
}
PACKAGE_RE = re.compile(r"[A-Za-z][\w]*(\.[A-Za-z_][\w]*)+")


def app_exceptions(draft: dict) -> list[dict]:
    """Gespeicherte Ausnahmen bereinigt: [{package, label, mode}]."""
    out, seen = [], set()
    for e in draft.get("appExceptions") or []:
        pkg = str((e or {}).get("package", "")).strip()
        if not PACKAGE_RE.fullmatch(pkg) or pkg in seen:
            continue
        seen.add(pkg)
        mode = e.get("mode") if e.get("mode") in APP_EXCEPTION_MODES else "offen"
        out.append({"package": pkg, "label": str(e.get("label") or "")[:60], "mode": mode})
    return out


def _apply_app_exceptions(draft: dict) -> tuple[list[str], list[str]]:
    """(alwaysAllowedApps inkl. Ausnahmen „sperre/beides", uncountedApps aus „zeit/beides")."""
    allowed = list(draft.get("alwaysAllowedApps", DEFAULT_ALLOWED_APPS))
    uncounted: list[str] = []
    for e in app_exceptions(draft):
        if e["mode"] in ("sperre", "beides") and e["package"] not in allowed:
            allowed.append(e["package"])
        if e["mode"] in ("zeit", "beides"):
            uncounted.append(e["package"])
    return allowed, uncounted


# ---- Ausnahme für ein Programm (Windows, ab FrohLock 0.31.0) ----
# Daniel 21.11.2026: „Renat darf, wenn seine Zeit rum ist, nur Evoluzzer spielen – Evoluzzer so lange er will."
# Gleiche Arten wie bei Android, Texte auf den Laptop zugeschnitten. Im Entwurf unter „programExceptions"
# (getrennt von den Android-„appExceptions", damit „Einstellungen übernehmen" zwischen Handy und Laptop nichts vermischt);
# in der signierten Windows-Config heißt das Feld „appExceptions" (FrohLock.Core.Models.AppException).
PROGRAM_EXCEPTION_MIN_WINDOWS = "0.31.0"
PROGRAM_EXCEPTION_MODES = {
    "offen": ("Noch nicht festgelegt",
              "Das Programm ist vorgemerkt, am Laptop ändert sich noch nichts."),
    "sperre": ("Auch während der Sperre erlaubt",
               "Ist das Tageslimit aufgebraucht, zeigt der Sperrbildschirm einen Knopf "
               "zum Starten. Nur dieses Programm ist dann erreichbar, alles andere bleibt gesperrt. Außerhalb der Sperre zählt "
               "es ganz normal zur Bildschirmzeit."),
    "zeit": ("Zählt nicht zur Bildschirmzeit",
             "Außerhalb der Sperre frei nutzbar, das Tageslimit sinkt dabei nicht. In der Sperre bleibt es gesperrt."),
    "beides": ("Immer frei – auch in der Sperre, und zählt nie",
               "Das Programm ist jederzeit spielbar (auch wenn die Zeit rum ist) und kostet nie Bildschirmzeit."),
}
EXE_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9 _.\-]{0,78}\.exe", re.IGNORECASE)
SHA256_RE = re.compile(r"[0-9a-f]{64}")
# Knopf „Evoluzzer eintragen" (Daniels Spiel; Programmdatei = unveränderte Godot-4.7.2-Laufzeit).
EVOLUZZER_PRESET = {
    "name": "Evoluzzer",
    "exe": "Evoluzzer.exe",
    "sha256": ["d34d36f3be1a6c49c56525ae86469b92e4f417ddf0b43cf00dd80c385c4b0562"],
    "mode": "beides",
}
# Ab Windows 0.33.0: Erkennung über die Signatur (Daniel 12.12.2026: Roblox Studio zählt bei Renat und Danyil nicht,
# das Roblox-Spiel selbst bleibt gesperrt). Roblox Studio aktualisiert sich fast wöchentlich in neue Ordner
# (%LOCALAPPDATA%\Roblox\Versions\version-…) – feste Prüfsummen würden ständig brechen.
PROGRAM_MATCH_HASH = "pruefsumme"
PROGRAM_MATCH_SIGNED = "signiert"
PROGRAM_SIGNED_MIN_WINDOWS = "0.33.0"
# Ungültige Prüfsumme, die nur an den Client geht: ein alter Client (< 0.33.0) kennt „signiert“ nicht und würde sonst
# nur den Dateinamen prüfen – mit dieser Markierung lehnt er den Eintrag als unvollständig ab (keine Ausnahme).
SIGNED_HASH_MARKER = "signiert"
SIGNER_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9 .,&()'\-]{1,79}")
FOLDER_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9 _.\-]{0,59}")
PRODUCT_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9 _.\-]{2,59}")
ROBLOX_STUDIO_PRESET = {
    "name": "Roblox Studio",
    "exe": "RobloxStudioBeta.exe",
    "match": PROGRAM_MATCH_SIGNED,
    "signer": "Roblox Corporation",
    "originalFilename": "RobloxStudioBeta.exe",
    "product": "Roblox Studio",
    "folder": "Roblox",
    "mode": "beides",
}


def parse_sha_list(raw) -> tuple[list[str], list[str]]:
    """Text/Liste mit Prüfsummen -> (gültige, ungültige). Trennzeichen: Komma, Leerzeichen, Zeilenumbruch."""
    items = raw if isinstance(raw, list) else re.split(r"[\s,;]+", str(raw or ""))
    ok, bad = [], []
    for it in items:
        t = str(it or "").strip().lower()
        if not t:
            continue
        if SHA256_RE.fullmatch(t):
            if t not in ok:
                ok.append(t)
        else:
            bad.append(t)
    return ok, bad


def signed_fields(e: dict) -> dict | None:
    """Bereinigte Felder einer „signiert“-Erkennung – None, wenn unvollständig/ungültig."""
    signer = str(e.get("signer") or "").strip()
    original = str(e.get("originalFilename") or "").strip()
    product = str(e.get("product") or "").strip()
    folder = str(e.get("folder") or "").strip()
    if not SIGNER_RE.fullmatch(signer):
        return None
    if original and not EXE_RE.fullmatch(original):
        return None
    if product and not PRODUCT_RE.fullmatch(product):
        return None
    if not original and not product:
        return None
    if folder and not FOLDER_RE.fullmatch(folder):
        folder = ""
    return {"match": PROGRAM_MATCH_SIGNED, "signer": signer, "originalFilename": original,
            "product": product, "folder": folder}


def program_exceptions(draft: dict) -> list[dict]:
    """Gespeicherte Programm-Ausnahmen bereinigt: [{name, exe, sha256, mode[, match, signer, originalFilename, product, folder]}]."""
    out, seen = [], set()
    for e in draft.get("programExceptions") or []:
        if not isinstance(e, dict):
            continue
        exe = str(e.get("exe", "")).strip()
        if not EXE_RE.fullmatch(exe) or exe.lower() in seen:
            continue
        seen.add(exe.lower())
        mode = e.get("mode") if e.get("mode") in PROGRAM_EXCEPTION_MODES else "offen"
        sha, _ = parse_sha_list(e.get("sha256") or [])
        row = {"name": (str(e.get("name") or "").strip() or exe[:-4])[:60], "exe": exe,
               "sha256": sha[:10], "mode": mode}
        if str(e.get("match") or "") == PROGRAM_MATCH_SIGNED:
            signed = signed_fields(e)
            if signed is None:
                continue   # kaputter Signatur-Eintrag: lieber weglassen als nur über den Dateinamen erkennen
            row.update(signed)
            row["sha256"] = []
        out.append(row)
    return out


def program_exceptions_for_client(draft: dict) -> list[dict]:
    """Für die signierte Windows-Config: „signiert“-Einträge bekommen die Prüfsummen-Markierung für alte Clients."""
    out = []
    for e in program_exceptions(draft):
        if e.get("match") == PROGRAM_MATCH_SIGNED:
            e = dict(e, sha256=[SIGNED_HASH_MARKER])
        out.append(e)
    return out


def _platform(device_id: str) -> str:
    row = db.query_one("SELECT platform FROM devices WHERE id=?", (device_id,))
    return ((row["platform"] if row else "") or "windows").lower()


KNOWN_MESSENGERS = [
    ("Telegram", ["org.telegram.messenger", "org.telegram.messenger.web"]),
    ("Signal", ["org.thoughtcrime.securesms"]),
    ("WhatsApp", ["com.whatsapp"]),
    ("Threema", ["ch.threema.app"]),
]


def get_stored(device_id: str) -> tuple[int, dict] | None:
    row = db.query_one(
        "SELECT config_version, config_json FROM device_config WHERE device_id = ?", (device_id,)
    )
    if not row:
        return None
    return row["config_version"], json.loads(row["config_json"])


def save_draft(device_id: str, draft: dict) -> int:
    """Speichert einen neuen Config-Entwurf und erhöht die Version (Anti-Rollback am Client)."""
    existing = get_stored(device_id)
    new_version = (existing[0] + 1) if existing else 1
    with db.tx() as c:
        c.execute(
            """INSERT INTO device_config(device_id, config_version, config_json, updated_at)
               VALUES (?,?,?,?)
               ON CONFLICT(device_id) DO UPDATE SET
                   config_version=excluded.config_version,
                   config_json=excluded.config_json,
                   updated_at=excluded.updated_at""",
            (device_id, new_version, json.dumps(draft), int(time.time())),
        )
    return new_version


# PIN-Sperre (Daniel 14.12.2026): EINE falsche Eltern-PIN sperrt sofort so viele Minuten; früher frei nur über die
# Eltern-App. 0 = aus. Fehlt der Wert im Entwurf, gilt der Standard. Ältere Clients ignorieren das Feld.
DEFAULT_PIN_PENALTY_MINUTES = 120
MAX_PIN_PENALTY_MINUTES = 24 * 60


def pin_penalty_minutes(draft: dict) -> int:
    raw = draft.get("pinPenaltyMinutes", DEFAULT_PIN_PENALTY_MINUTES)
    try:
        v = int(raw)
    except (TypeError, ValueError):
        return DEFAULT_PIN_PENALTY_MINUTES
    return max(0, min(MAX_PIN_PENALTY_MINUTES, v))


def build_full_config(device_id: str) -> dict | None:
    """Setzt LockConfig zusammen (Feldnamen = FrohLock.Core.Models.LockConfig, camelCase)."""
    stored = get_stored(device_id)
    if not stored:
        return None
    version, draft = stored
    # Gemeinsames Tageskonto: gehört das Gerät zu einem Kind, gilt DESSEN Limit (für alle Geräte gleich).
    from . import shared
    child = shared.get_child(shared.child_of(device_id))
    if child:
        draft = dict(draft)
        draft["dailyBudgetMinutes"] = child["dailyBudgetMinutes"]
        draft["dailyBudgetByWeekday"] = child["dailyBudgetByWeekday"]

    allowed_apps, uncounted_apps = _apply_app_exceptions(draft)
    full = {
        "configVersion": version,
        "deviceId": device_id,
        "windows": draft.get("windows", []),
        "dailyBudgetMinutes": draft.get("dailyBudgetMinutes", 0),
        "dailyBudgetByWeekday": draft.get("dailyBudgetByWeekday", []),
        "unlockGraceMinutes": draft.get("unlockGraceMinutes", 60),
        "pinHash": draft.get("pinHash", ""),
        "pinSalt": draft.get("pinSalt", ""),
        "pinIterations": draft.get("pinIterations", 210_000),
        "pinPenaltyMinutes": pin_penalty_minutes(draft),
        "serverBaseUrl": settings.public_base_url,
        "tlsSpkiPins": settings.tls_pins,
        "serverPollSeconds": 30,
        "maxTrustedTimeStalenessMinutes": draft.get("maxTrustedTimeStalenessMinutes", 4320),
        "failSecureLocked": True,
        "alwaysAllowedApps": allowed_apps,
        # Ab Android 1.0.12: Zeit in diesen Apps zählt nicht aufs Tageslimit (ältere Versionen ignorieren das Feld).
        "uncountedApps": uncounted_apps,
    }
    # Windows: Programm-Ausnahmen (ab 0.31.0 wirksam; ältere Windows-Clients überspringen unbekannte Felder –
    # System.Text.Json ignoriert sie, die Signatur gilt über die Bytes). Android/iOS bekommen das Feld nicht.
    if _platform(device_id) == "windows":
        full["appExceptions"] = program_exceptions_for_client(draft)
    return full


def bump_version(device_id: str) -> int:
    """Gleiche Einstellungen, neue Version – damit das Gerät die Config neu holt (z. B. Kind-Limit geändert)."""
    stored = get_stored(device_id)
    if not stored:
        return 0
    return save_draft(device_id, stored[1])


def signed_config_envelope(device_id: str) -> dict | None:
    full = build_full_config(device_id)
    if full is None:
        return None
    return make_envelope(full)


def current_version(device_id: str) -> int:
    stored = get_stored(device_id)
    return stored[0] if stored else 0


# Was beim Übernehmen von einem anderen Gerät mitkommt (Zeitplan, Limits, PIN, Entsperrdauer).
_COPY_KEYS = ("windows", "dailyBudgetMinutes", "dailyBudgetByWeekday", "unlockGraceMinutes",
              "pinHash", "pinSalt", "pinIterations", "maxTrustedTimeStalenessMinutes", "alwaysAllowedApps",
              "appExceptions", "programExceptions", "pinPenaltyMinutes")


def copy_settings(source_id: str, target_id: str) -> str | None:
    """Einstellungen eines Geräts auf ein anderes übernehmen. Gibt den Namen der Quelle zurück (oder None)."""
    src = get_stored(source_id)
    if not src:
        return None
    _, draft = src
    target = get_stored(target_id)
    new = dict(target[1]) if target else {}
    for k in _COPY_KEYS:
        if k in draft:
            new[k] = json.loads(json.dumps(draft[k]))
    save_draft(target_id, new)
    row = db.query_one("SELECT name, reset_email FROM devices WHERE id=?", (source_id,))
    if row and row["reset_email"]:
        with db.tx() as c:
            c.execute("UPDATE devices SET reset_email=COALESCE(reset_email, ?) WHERE id=?", (row["reset_email"], target_id))
    return row["name"] if row else source_id
