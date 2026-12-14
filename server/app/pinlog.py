"""Anmeldeversuche (PIN-Eingaben) dauerhaft merken (Daniel 14.12.2026).

Die Geräte schreiben jeden PIN-Versuch ins Geräte-Protokoll (Kategorie PIN) und schicken die letzten Zeilen mit
jedem Heartbeat (``recentAudit``). Zeilenformat (Windows ``AuditLog.Write``, Android gleich):

    2026-12-14T09:15:02.1234567Z<TAB>PIN<TAB>Falsch (#1) – 2 Stunden gesperrt, früher nur über die Eltern-App

Weil das Protokoll nur ein Ausschnitt ist, würden Versuche wegrollen – deshalb landen sie hier in ``pin_attempts``
(dedupliziert über UNIQUE(device_id, ts, detail)). Die eingetippten Ziffern stehen nie im Protokoll.
"""
from __future__ import annotations

import calendar
import re
import time

# Ergebnis aus dem Textanfang (stabil gehalten in FrohLock.Core.Schedule.PinLockoutPolicy.AuditText).
_RESULTS = (
    ("MASTER-PIN", "master"),
    ("Korrekt", "richtig"),
    ("Falsch", "falsch"),
    ("Abgelehnt", "abgelehnt"),
)
RESULT_LABELS = {
    "richtig": ("✓ richtig", "#69f0ae"),
    "falsch": ("✗ falsch", "#ff8a80"),
    "abgelehnt": ("⛔ abgelehnt", "#ffab40"),
    "master": ("🔑 Notfall-PIN", "#82b1ff"),
}
_PLACE_RE = re.compile(r"\s*\(Ort: ([^)]{1,40})\)")
DEFAULT_PLACE = "Sperrbildschirm"


def _ts(raw: str) -> int | None:
    try:
        return calendar.timegm(time.strptime(raw.strip()[:19], "%Y-%m-%dT%H:%M:%S"))
    except (ValueError, OverflowError):
        return None


def parse(recent_audit: str) -> list[tuple[int, str, str]]:
    """PIN-Zeilen aus dem Protokoll-Ausschnitt: [(ts, result, detail)]. Andere Zeilen/Müll werden übersprungen."""
    out = []
    for line in (recent_audit or "").splitlines():
        parts = line.split("\t", 2)
        if len(parts) != 3 or parts[1].strip() != "PIN":
            continue
        ts = _ts(parts[0])
        detail = parts[2].strip()[:300]
        result = next((r for prefix, r in _RESULTS if detail.startswith(prefix)), None)
        if ts is None or result is None:
            continue   # z. B. „PIN-Sperre beendet …“ – kein Anmeldeversuch
        out.append((ts, result, detail))
    return out


def record(c, device_id: str, recent_audit: str) -> int:
    """In der offenen Heartbeat-Transaktion neue Versuche eintragen. Gibt die Zahl neuer Zeilen zurück."""
    n = 0
    for ts, result, detail in parse(recent_audit):
        cur = c.execute("INSERT OR IGNORE INTO pin_attempts(device_id, ts, result, detail) VALUES (?,?,?,?)",
                        (device_id, ts, result, detail))
        n += cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
    return n


def place_of(detail: str) -> str:
    m = _PLACE_RE.search(detail or "")
    return m.group(1) if m else DEFAULT_PLACE


def recent(device_id: str, limit: int = 50) -> list[dict]:
    """Letzte Versuche fürs Admin (neueste zuerst), Zeit in Europe/Berlin."""
    from . import db
    import datetime
    try:
        from zoneinfo import ZoneInfo
        tz = ZoneInfo("Europe/Berlin")
    except Exception:
        tz = None
    rows = db.query("SELECT ts, result, detail FROM pin_attempts WHERE device_id=? ORDER BY ts DESC, id DESC LIMIT ?",
                    (device_id, limit))
    out = []
    for r in rows:
        d = datetime.datetime.fromtimestamp(r["ts"], tz) if tz else datetime.datetime.fromtimestamp(r["ts"])
        label, color = RESULT_LABELS.get(r["result"], (r["result"], "#cfe0ff"))
        out.append({
            "when": d.strftime("%d.%m.%Y %H:%M:%S"),
            "result": r["result"], "label": label, "color": color,
            "place": place_of(r["detail"]),
            "detail": _PLACE_RE.sub("", r["detail"] or "").strip(),
        })
    return out
