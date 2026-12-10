"""Papierkorb für Geräte (10.12.2026).

Anlass: „Laptop renat" wurde am 03.12. im Admin gelöscht. Die App am Laptop lief weiter – mit der
alten Einstellung, ohne Fernsteuerung und ohne gemeinsames Tageskonto. Die Eltern konnten ihn nicht
mehr sperren, der Server antwortete nur noch „401".

Jetzt:
- Löschen legt das Gerät samt Einstellungen in den Papierkorb (gleicher Geräteschlüssel).
- Klopft ein gelöschtes Gerät weiter an, wird das vermerkt; der Admin zeigt es groß an.
- „Wiederherstellen" setzt es zurück – das Gerät ist sofort wieder verbunden, am Gerät ist nichts zu tun.
"""
from __future__ import annotations

import json
import time

from . import db

KNOCK_WRITE_EVERY = 60      # höchstens einmal pro Minute in die DB schreiben
KNOCK_SHOW_DAYS = 14        # so lange gilt ein Anklopfen als „meldet sich noch"


def put(c, device_id: str) -> bool:
    """Gerät in den Papierkorb legen (innerhalb einer offenen tx, Verbindung c). False = gab es nicht."""
    dev = c.execute("SELECT * FROM devices WHERE id=?", (device_id,)).fetchone()
    if not dev:
        return False
    cfg = c.execute("SELECT config_version, config_json FROM device_config WHERE device_id=?",
                    (device_id,)).fetchone()
    c.execute(
        """INSERT OR REPLACE INTO deleted_devices(id, name, token_hash, deleted_at, device_json,
               config_json, config_version, knock_last, knock_count) VALUES (?,?,?,?,?,?,?,0,0)""",
        (device_id, dev["name"], dev["token_hash"], int(time.time()), json.dumps(dict(dev)),
         cfg["config_json"] if cfg else None, int(cfg["config_version"]) if cfg else 0),
    )
    return True


_last_write: dict[str, int] = {}


def note_knock(token_hash: str) -> None:
    """Unbekanntes Token: gehört es einem gelöschten Gerät, Anklopfen vermerken (gedrosselt)."""
    now = int(time.time())
    if now - _last_write.get(token_hash, 0) < KNOCK_WRITE_EVERY:
        return
    _last_write[token_hash] = now
    row = db.query_one("SELECT id FROM deleted_devices WHERE token_hash=?", (token_hash,))
    if not row:
        return
    with db.tx() as c:
        c.execute("UPDATE deleted_devices SET knock_last=?, knock_count=knock_count+1 WHERE id=?",
                  (now, row["id"]))


def knocking(now: int | None = None) -> list:
    """Gelöschte Geräte, die sich in den letzten Tagen noch gemeldet haben (neueste zuerst)."""
    now = now or int(time.time())
    return db.query(
        "SELECT * FROM deleted_devices WHERE knock_last > ? ORDER BY knock_last DESC",
        (now - KNOCK_SHOW_DAYS * 86400,),
    )


def all_deleted() -> list:
    return db.query("SELECT * FROM deleted_devices ORDER BY deleted_at DESC")


def restore(device_id: str) -> dict | None:
    """Gerät zurückholen. Config-Version springt über alles, was das Gerät kennen kann,
    damit es die aktuelle Einstellung (z. B. Kind-Limit) sicher neu lädt."""
    from . import shared
    row = db.query_one("SELECT * FROM deleted_devices WHERE id=?", (device_id,))
    if not row:
        return None
    dev = json.loads(row["device_json"])
    with db.tx() as c:
        if c.execute("SELECT 1 FROM devices WHERE id=?", (device_id,)).fetchone():
            c.execute("DELETE FROM deleted_devices WHERE id=?", (device_id,))
            return dev
        cols = {r[1] for r in c.execute("PRAGMA table_info(devices)")}
        dev = {k: v for k, v in dev.items() if k in cols}
        # Veraltete Live-Werte nicht übernehmen – das Gerät meldet sich gleich selbst neu.
        dev["parent_lock_day"] = None
        keys = list(dev)
        c.execute(f"INSERT INTO devices({','.join(keys)}) VALUES ({','.join('?' * len(keys))})",
                  tuple(dev[k] for k in keys))
        if row["config_json"]:
            version = max(int(row["config_version"] or 0), int(dev.get("reported_config_version") or 0)) + 1
            c.execute(
                """INSERT OR REPLACE INTO device_config(device_id, config_version, config_json, updated_at)
                   VALUES (?,?,?,?)""",
                (device_id, version, row["config_json"], int(time.time())),
            )
        c.execute("DELETE FROM deleted_devices WHERE id=?", (device_id,))
    if dev.get("child"):
        shared.bump_child(dev["child"])  # Geschwister-Geräte bekommen das Konto neu
    _last_write.pop(row["token_hash"], None)
    return dev


def forget(device_id: str) -> None:
    with db.tx() as c:
        c.execute("DELETE FROM deleted_devices WHERE id=?", (device_id,))
