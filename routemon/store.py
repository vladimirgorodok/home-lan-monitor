"""Локальное хранилище приложения: заметки, настройки, история, события.

Всё лежит в одном файле SQLite рядом с приложением — никаких внешних
сервисов и зависимостей.
"""
from __future__ import annotations

import json
import sqlite3
import threading
import time
from pathlib import Path

SCHEMA = """
CREATE TABLE IF NOT EXISTS settings (
    key   TEXT PRIMARY KEY,
    value TEXT
);

CREATE TABLE IF NOT EXISTS notes (
    mac        TEXT PRIMARY KEY,
    name       TEXT DEFAULT '',
    note       TEXT DEFAULT '',
    updated_at INTEGER
);

CREATE TABLE IF NOT EXISTS devices (
    mac          TEXT PRIMARY KEY,
    first_seen   INTEGER,
    last_seen    INTEGER,
    online_secs  INTEGER DEFAULT 0,
    sessions     INTEGER DEFAULT 0,
    last_ip      TEXT,
    last_name    TEXT,
    last_conn    TEXT,
    seen_count   INTEGER DEFAULT 0
);

CREATE TABLE IF NOT EXISTS events (
    id      INTEGER PRIMARY KEY AUTOINCREMENT,
    ts      INTEGER,
    kind    TEXT,
    mac     TEXT,
    label   TEXT,
    message TEXT
);

CREATE TABLE IF NOT EXISTS history (
    id     INTEGER PRIMARY KEY AUTOINCREMENT,
    ts     INTEGER,
    iface  TEXT,
    rxpkt  INTEGER,
    txpkt  INTEGER,
    rxpkt_rate REAL,
    txpkt_rate REAL
);

CREATE TABLE IF NOT EXISTS pon_history (
    id       INTEGER PRIMARY KEY AUTOINCREMENT,
    ts       INTEGER,
    tx_bytes INTEGER,
    rx_bytes INTEGER
);

CREATE INDEX IF NOT EXISTS idx_history_ts ON history(ts);
CREATE INDEX IF NOT EXISTS idx_pon_ts ON pon_history(ts);
CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts);
"""

DEFAULT_SETTINGS = {
    "router_host": "192.168.0.1",
    "router_user": "admin",
    "router_password": "",
    "poll_interval": "30",
    "history_days": "30",
    "paused": "0",
}


class Store:
    def __init__(self, path: str | Path):
        self.path = str(path)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(self.path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.executescript(SCHEMA)
        self._conn.commit()
        self._seed_defaults()

    # ------------------------------------------------------------ settings
    def _seed_defaults(self):
        with self._lock:
            for key, value in DEFAULT_SETTINGS.items():
                self._conn.execute(
                    "INSERT OR IGNORE INTO settings(key, value) VALUES(?, ?)",
                    (key, value),
                )
            self._conn.commit()

    def get_setting(self, key: str, default: str | None = None) -> str | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT value FROM settings WHERE key = ?", (key,)
            ).fetchone()
        return row["value"] if row else default

    def set_setting(self, key: str, value) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO settings(key, value) VALUES(?, ?) "
                "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                (key, str(value)),
            )
            self._conn.commit()

    def settings(self) -> dict:
        with self._lock:
            rows = self._conn.execute("SELECT key, value FROM settings").fetchall()
        return {r["key"]: r["value"] for r in rows}

    # --------------------------------------------------------------- notes
    def notes(self) -> dict:
        with self._lock:
            rows = self._conn.execute("SELECT * FROM notes").fetchall()
        return {r["mac"]: dict(r) for r in rows}

    def set_note(self, mac: str, name: str = "", note: str = "") -> dict:
        mac = (mac or "").lower()
        with self._lock:
            self._conn.execute(
                "INSERT INTO notes(mac, name, note, updated_at) VALUES(?, ?, ?, ?) "
                "ON CONFLICT(mac) DO UPDATE SET name = excluded.name, "
                "note = excluded.note, updated_at = excluded.updated_at",
                (mac, name, note, int(time.time())),
            )
            self._conn.commit()
        return {"mac": mac, "name": name, "note": note}

    def delete_note(self, mac: str) -> None:
        with self._lock:
            self._conn.execute("DELETE FROM notes WHERE mac = ?", (mac.lower(),))
            self._conn.commit()

    # -------------------------------------------------------------- devices
    def touch_device(self, client: dict, now: int, gap: int) -> None:
        """Отмечает устройство онлайн; ведёт учёт сессий и времени в сети."""
        mac = client["mac"]
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM devices WHERE mac = ?", (mac,)
            ).fetchone()
            if row is None:
                self._conn.execute(
                    "INSERT INTO devices(mac, first_seen, last_seen, online_secs, "
                    "sessions, last_ip, last_name, last_conn, seen_count) "
                    "VALUES(?, ?, ?, 0, 1, ?, ?, ?, 1)",
                    (mac, now, now, client.get("ip", ""), client.get("name", ""),
                     client.get("connection", "")),
                )
            else:
                last_seen = row["last_seen"] or now
                online = row["online_secs"] or 0
                sessions = row["sessions"] or 0
                # если устройство не видели дольше двух интервалов — новая сессия
                if now - last_seen > gap * 2:
                    sessions += 1
                else:
                    online += max(0, now - last_seen)
                self._conn.execute(
                    "UPDATE devices SET last_seen = ?, online_secs = ?, "
                    "sessions = ?, last_ip = ?, last_name = ?, last_conn = ?, "
                    "seen_count = seen_count + 1 WHERE mac = ?",
                    (now, online, sessions, client.get("ip", ""),
                     client.get("name", ""), client.get("connection", ""), mac),
                )
            self._conn.commit()

    def device_states(self) -> dict:
        with self._lock:
            rows = self._conn.execute("SELECT * FROM devices").fetchall()
        return {r["mac"]: dict(r) for r in rows}

    # --------------------------------------------------------------- events
    def add_event(self, kind: str, mac: str, label: str, message: str) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO events(ts, kind, mac, label, message) VALUES(?, ?, ?, ?, ?)",
                (int(time.time()), kind, mac, label, message),
            )
            self._conn.commit()

    def events(self, limit: int = 100, mac: str | None = None) -> list[dict]:
        query = "SELECT * FROM events"
        params: list = []
        if mac:
            query += " WHERE lower(mac) = ?"
            params.append(mac.lower())
        query += " ORDER BY ts DESC LIMIT ?"
        params.append(limit)
        with self._lock:
            rows = self._conn.execute(query, params).fetchall()
        return [dict(r) for r in rows]

    # -------------------------------------------------------------- history
    def add_history(self, ts: int, rows: list[dict]) -> None:
        with self._lock:
            self._conn.executemany(
                "INSERT INTO history(ts, iface, rxpkt, txpkt, rxpkt_rate, txpkt_rate) "
                "VALUES(?, ?, ?, ?, ?, ?)",
                [(ts, r["iface"], r["rxpkt"], r["txpkt"],
                  r.get("rxpkt_rate", 0), r.get("txpkt_rate", 0)) for r in rows],
            )
            self._conn.commit()

    def history(self, iface: str | None = None, minutes: int = 60) -> list[dict]:
        since = int(time.time()) - minutes * 60
        query = "SELECT ts, iface, rxpkt_rate, txpkt_rate FROM history WHERE ts >= ?"
        params: list = [since]
        if iface:
            query += " AND iface = ?"
            params.append(iface)
        query += " ORDER BY ts ASC"
        with self._lock:
            rows = self._conn.execute(query, params).fetchall()
        return [dict(r) for r in rows]

    def add_pon_history(self, ts: int, tx_bytes: int, rx_bytes: int) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO pon_history(ts, tx_bytes, rx_bytes) VALUES(?, ?, ?)",
                (ts, tx_bytes, rx_bytes),
            )
            self._conn.commit()

    def pon_history(self, minutes: int = 1440) -> list[dict]:
        since = int(time.time()) - minutes * 60
        with self._lock:
            rows = self._conn.execute(
                "SELECT ts, tx_bytes, rx_bytes FROM pon_history WHERE ts >= ? "
                "ORDER BY ts ASC", (since,),
            ).fetchall()
        return [dict(r) for r in rows]

    # --------------------------------------------------------------- upkeep
    def prune(self, days: int = 30) -> None:
        cutoff = int(time.time()) - days * 86400
        with self._lock:
            self._conn.execute("DELETE FROM history WHERE ts < ?", (cutoff,))
            self._conn.execute("DELETE FROM pon_history WHERE ts < ?", (cutoff,))
            self._conn.execute("DELETE FROM events WHERE ts < ?", (cutoff,))
            self._conn.commit()

    def export(self) -> dict:
        return {
            "notes": list(self.notes().values()),
            "settings": {k: v for k, v in self.settings().items()
                         if k != "router_password"},
            "exported_at": int(time.time()),
        }

    def import_data(self, payload: dict) -> dict:
        notes = payload.get("notes") or []
        count = 0
        for item in notes:
            if item.get("mac"):
                self.set_note(item["mac"], item.get("name", ""), item.get("note", ""))
                count += 1
        return {"notes": count}

    def close(self):
        with self._lock:
            self._conn.close()
