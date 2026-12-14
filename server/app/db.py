"""Schlanke SQLite-Schicht (stdlib) mit Schema-Init. Bewusst dependency-arm."""
from __future__ import annotations

import sqlite3
import threading
from contextlib import contextmanager

from .config import settings

_lock = threading.Lock()

SCHEMA = """
CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    last_seen INTEGER,
    app_version TEXT,
    reported_config_version INTEGER DEFAULT 0,
    locked INTEGER DEFAULT 0,
    lock_reason TEXT,
    trusted_time_age INTEGER,
    pin_failures INTEGER DEFAULT 0
);

CREATE TABLE IF NOT EXISTS device_config (
    device_id TEXT PRIMARY KEY,
    config_version INTEGER NOT NULL,
    config_json TEXT NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS pairing_codes (
    code TEXT PRIMARY KEY,
    device_name TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    used_device_id TEXT
);

CREATE TABLE IF NOT EXISTS commands (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    type INTEGER NOT NULL,
    payload_json TEXT NOT NULL,
    issued_at INTEGER NOT NULL,
    expires_at INTEGER DEFAULT 0,
    acked INTEGER DEFAULT 0,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts INTEGER NOT NULL,
    actor TEXT NOT NULL,
    device_id TEXT,
    action TEXT NOT NULL,
    detail TEXT
);

CREATE TABLE IF NOT EXISTS reset_tokens (
    token TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    used INTEGER DEFAULT 0
);

CREATE TABLE IF NOT EXISTS ios_enrollments (
    udid TEXT PRIMARY KEY,
    code TEXT,
    product TEXT,
    os_version TEXT,
    created_at INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS children (
    name TEXT PRIMARY KEY,
    daily_budget INTEGER NOT NULL DEFAULT 0,
    budget_by_weekday TEXT,
    updated_at INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS usage_daily (
    device_id TEXT NOT NULL,
    day TEXT NOT NULL,
    minutes INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (device_id, day)
);

-- Papierkorb (10.12.2026): gelöschte Geräte bleiben hier, damit man sie wiederherstellen kann.
-- Ein gelöschtes Gerät läuft am Kind-Gerät weiter (mit alter Einstellung, ohne Fernsteuerung) –
-- klopft es weiter an, zeigt der Admin das an (knock_*).
CREATE TABLE IF NOT EXISTS deleted_devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash TEXT NOT NULL,
    deleted_at INTEGER NOT NULL,
    device_json TEXT NOT NULL,
    config_json TEXT,
    config_version INTEGER DEFAULT 0,
    knock_last INTEGER DEFAULT 0,
    knock_count INTEGER DEFAULT 0
);

-- Anmeldeversuche (PIN-Eingaben, 14.12.2026): aus den PIN-Zeilen des Geräte-Protokolls (Heartbeat), dauerhaft.
-- result: richtig | falsch | abgelehnt | master. Nie die eingetippten Ziffern.
CREATE TABLE IF NOT EXISTS pin_attempts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    ts INTEGER NOT NULL,
    result TEXT NOT NULL,
    detail TEXT NOT NULL DEFAULT '',
    UNIQUE(device_id, ts, detail)
);
CREATE INDEX IF NOT EXISTS idx_pin_attempts_device_ts ON pin_attempts(device_id, ts);
"""

# Leichte Migrationen für bestehende DBs.
MIGRATIONS = [
    "ALTER TABLE devices ADD COLUMN reset_email TEXT",
    "ALTER TABLE devices ADD COLUMN usage_today INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN budget_minutes INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN agent_age INTEGER DEFAULT -1",
    "ALTER TABLE devices ADD COLUMN recent_audit TEXT",
    "ALTER TABLE devices ADD COLUMN usage_segments TEXT",
    "ALTER TABLE devices ADD COLUMN usage_day TEXT",
    "ALTER TABLE devices ADD COLUMN screen_active INTEGER DEFAULT 1",
    "ALTER TABLE usage_daily ADD COLUMN segments_json TEXT",
    "ALTER TABLE usage_daily ADD COLUMN budget INTEGER",
    "ALTER TABLE devices ADD COLUMN penalty_seconds INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN penalty_count INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN gap_alerts TEXT",
    "ALTER TABLE devices ADD COLUMN platform TEXT DEFAULT 'windows'",
    "ALTER TABLE devices ADD COLUMN device_owner INTEGER",
    "ALTER TABLE devices ADD COLUMN lock_task INTEGER",
    "ALTER TABLE devices ADD COLUMN device_info TEXT",
    "ALTER TABLE devices ADD COLUMN relaxed_until INTEGER DEFAULT 0",
    "ALTER TABLE pairing_codes ADD COLUMN platform TEXT DEFAULT 'windows'",
    "ALTER TABLE pairing_codes ADD COLUMN template_device_id TEXT",
    "ALTER TABLE devices ADD COLUMN lock_visible INTEGER DEFAULT -1",
    "ALTER TABLE devices ADD COLUMN lock_hidden_since INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN lock_hidden_alert_at INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN tamper_alert_at INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN silence_alert_at INTEGER DEFAULT 0",
    # Gemeinsames Tageskonto: Geräte mit gleichem Kind teilen sich EIN Tageslimit (19.11.2026).
    "ALTER TABLE devices ADD COLUMN child TEXT",
    # Nachricht ans Kind erst ab einem Zeitpunkt zustellen (z. B. Geburtstag um 0 Uhr).
    "ALTER TABLE commands ADD COLUMN not_before INTEGER DEFAULT 0",
    # Ausnahme für ein Programm (Windows 0.31.0, 21.11.2026): Minuten, die nicht zählen (z. B. Evoluzzer).
    "ALTER TABLE devices ADD COLUMN exempt_minutes INTEGER DEFAULT 0",
    "ALTER TABLE devices ADD COLUMN exempt_detail TEXT",
    "ALTER TABLE usage_daily ADD COLUMN exempt_minutes INTEGER DEFAULT 0",
    # Offene „Sofort sperren"-Sperre der Eltern: Tag (yyyy-MM-dd, Berlin), an dem sie gesetzt wurde.
    # Leer/NULL = keine offene Eltern-Sofortsperre. Der Server beendet sie mit dem nächsten Tag (alte Apps).
    "ALTER TABLE devices ADD COLUMN parent_lock_day TEXT",
    # PIN-Sperre nach falscher Eltern-PIN (Windows 0.34.0, 14.12.2026): vom Gerät gemeldet (Heartbeat „pinLockout“).
    "ALTER TABLE devices ADD COLUMN pin_lockout INTEGER DEFAULT 0",
]


def _connect() -> sqlite3.Connection:
    conn = sqlite3.connect(settings.db_path, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA foreign_keys=ON;")
    return conn


_conn = _connect()


def init_db() -> None:
    with _lock:
        _conn.executescript(SCHEMA)
        for stmt in MIGRATIONS:
            try:
                _conn.execute(stmt)
            except sqlite3.OperationalError:
                pass  # Spalte existiert bereits
        _conn.commit()


@contextmanager
def tx():
    """Kurze Transaktion, serialisiert (SQLite mag keine parallelen Writer)."""
    with _lock:
        try:
            yield _conn
            _conn.commit()
        except Exception:
            _conn.rollback()
            raise


def query(sql: str, params: tuple = ()) -> list[sqlite3.Row]:
    with _lock:
        return list(_conn.execute(sql, params).fetchall())


def query_one(sql: str, params: tuple = ()):
    with _lock:
        return _conn.execute(sql, params).fetchone()


def audit(actor: str, action: str, device_id: str | None = None, detail: str = "", c=None) -> None:
    """Protokollzeile schreiben. Innerhalb einer offenen `tx()` die Verbindung als `c` mitgeben –
    sonst würde eine zweite `tx()` an der (nicht wiedereintrittsfähigen) Sperre hängen bleiben."""
    import time
    row = (int(time.time()), actor, device_id, action, detail)
    sql = "INSERT INTO audit(ts, actor, device_id, action, detail) VALUES (?,?,?,?,?)"
    if c is not None:
        c.execute(sql, row)
        return
    with tx() as conn:
        conn.execute(sql, row)
