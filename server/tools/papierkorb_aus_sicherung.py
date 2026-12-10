"""Einmal-Werkzeug (10.12.2026): ein VOR dem Papierkorb gelöschtes Gerät aus einer DB-Sicherung
in den Papierkorb legen – danach im Admin „Wiederherstellen".

    python tools/papierkorb_aus_sicherung.py <sicherung.db> <live.db> <geraete-id>
"""
import json
import sqlite3
import sys
import time

backup, live, device_id = sys.argv[1:4]
b = sqlite3.connect(f"file:{backup}?mode=ro", uri=True)
b.row_factory = sqlite3.Row
dev = b.execute("SELECT * FROM devices WHERE id=?", (device_id,)).fetchone()
cfg = b.execute("SELECT config_version, config_json FROM device_config WHERE device_id=?", (device_id,)).fetchone()
if not dev:
    sys.exit("Gerät nicht in der Sicherung")
L = sqlite3.connect(live)
if L.execute("SELECT 1 FROM devices WHERE id=?", (device_id,)).fetchone():
    sys.exit("Gerät ist live schon vorhanden – nichts zu tun")
L.execute(
    """INSERT OR REPLACE INTO deleted_devices(id, name, token_hash, deleted_at, device_json,
           config_json, config_version, knock_last, knock_count) VALUES (?,?,?,?,?,?,?,0,0)""",
    (device_id, dev["name"], dev["token_hash"], int(time.time()), json.dumps(dict(dev)),
     cfg["config_json"] if cfg else None, int(cfg["config_version"]) if cfg else 0),
)
L.commit()
print("im Papierkorb:", dev["name"], "child=", dev["child"], "config v", cfg["config_version"] if cfg else None)
