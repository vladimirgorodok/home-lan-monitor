#!/usr/bin/env python3
"""Монитор домашней сети — веб-панель над админкой роутера TS-4022.

Поднимает локальный HTTP-сервер с REST API и статикой, в фоне опрашивает
роутер и складывает историю. Открывается в браузере, ставится как
приложение (PWA) на телефон.
"""
from __future__ import annotations

import argparse
import json
import mimetypes
import os
import sys
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs

from routemon import icons
from routemon.collector import Collector
from routemon.store import Store

BASE_DIR = Path(__file__).resolve().parent
WEB_DIR = BASE_DIR / "web"

mimetypes.add_type("application/manifest+json", ".webmanifest")
mimetypes.add_type("text/javascript", ".js")


class App:
    """Общее состояние: хранилище, сборщик, фоновый опрос."""

    def __init__(self, data_dir: Path, config: dict | None = None):
        data_dir.mkdir(parents=True, exist_ok=True)
        self.data_dir = data_dir
        self.store = Store(data_dir / "data.db")
        if config:
            for key in ("router_host", "router_user", "router_password"):
                if config.get(key) and not self.store.get_setting(key):
                    self.store.set_setting(key, config[key])
        self.collector = Collector(self.store)
        self.error: str | None = None
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def start(self):
        self._thread.start()

    def stop(self):
        self._stop.set()

    def _loop(self):
        last_prune = 0.0
        while not self._stop.is_set():
            paused = self.store.get_setting("paused", "0") == "1"
            if not paused:
                try:
                    self.collector.poll()
                    self.error = None
                except Exception as exc:  # noqa: BLE001
                    self.error = str(exc)
                    traceback.print_exc()
            try:
                interval = max(5, int(self.store.get_setting("poll_interval", "30") or 30))
            except ValueError:
                interval = 30
            # раз в сутки чистим старую историю
            if time.time() - last_prune > 86400:
                try:
                    days = int(self.store.get_setting("history_days", "30") or 30)
                    self.store.prune(days)
                except Exception:  # noqa: BLE001
                    pass
                last_prune = time.time()
            self._stop.wait(interval)


def _public_settings(store: Store) -> dict:
    settings = store.settings()
    settings.pop("router_password", None)
    settings["has_password"] = bool(store.get_setting("router_password"))
    return settings


class Handler(BaseHTTPRequestHandler):
    server_version = "HomeLanMonitor/1.0"
    app: App = None  # type: ignore

    # ------------------------------------------------------------- утилиты
    def log_message(self, fmt, *args):  # тише в консоли
        pass

    def _send(self, status: int, body: bytes, ctype: str):
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, payload, status: int = 200):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self._send(status, body, "application/json; charset=utf-8")

    def _error(self, status: int, message: str):
        self._json({"error": message}, status)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        if not length:
            return {}
        try:
            return json.loads(self.rfile.read(length).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return {}

    # ---------------------------------------------------------------- static
    def _serve_static(self, path: str):
        if path in ("/", ""):
            path = "/index.html"
        target = (WEB_DIR / path.lstrip("/")).resolve()
        try:
            target.relative_to(WEB_DIR.resolve())
        except ValueError:
            return self._error(403, "forbidden")
        if not target.is_file():
            return self._error(404, "not found")
        ctype = mimetypes.guess_type(str(target))[0] or "application/octet-stream"
        if ctype.startswith("text/") or ctype in ("application/javascript",):
            ctype += "; charset=utf-8"
        with open(target, "rb") as fh:
            body = fh.read()
        self._send(200, body, ctype)

    # ------------------------------------------------------------------- GET
    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        store = self.app.store

        if path == "/api/snapshot":
            snapshot = self.app.collector.with_notes(dict(self.app.collector.state))
            snapshot["settings"] = _public_settings(store)
            snapshot["collector_error"] = self.app.error
            snapshot["server_time"] = int(time.time())
            return self._json(snapshot)

        if path == "/api/history":
            iface = query.get("iface", [None])[0]
            minutes = int(query.get("minutes", ["60"])[0])
            return self._json({"items": store.history(iface, minutes)})

        if path == "/api/pon/history":
            minutes = int(query.get("minutes", ["1440"])[0])
            return self._json({"items": store.pon_history(minutes)})

        if path == "/api/events":
            limit = int(query.get("limit", ["100"])[0])
            mac = query.get("mac", [None])[0]
            return self._json({"items": store.events(limit, mac)})

        if path == "/api/notes":
            return self._json({"items": list(store.notes().values())})

        if path == "/api/settings":
            return self._json(_public_settings(store))

        if path == "/api/export":
            return self._json(store.export())

        if path == "/api/health":
            return self._json({"ok": True, "connected": self.app.collector.state.get("connected")})

        return self._serve_static(path)

    # ------------------------------------------------------------------ POST
    def do_POST(self):
        parsed = urlparse(self.path)
        path = parsed.path
        store = self.app.store
        payload = self._read_json()

        if path == "/api/notes":
            mac = (payload.get("mac") or "").lower()
            if not mac:
                return self._error(400, "mac обязателен")
            return self._json(store.set_note(mac, payload.get("name", ""),
                                            payload.get("note", "")))

        if path == "/api/notes/delete":
            store.delete_note(payload.get("mac", ""))
            return self._json({"ok": True})

        if path == "/api/settings":
            allowed = {"router_host", "router_user", "router_password",
                       "poll_interval", "paused", "history_days"}
            changed = {}
            for key, value in payload.items():
                if key in allowed:
                    store.set_setting(key, value)
                    changed[key] = value
            restart = any(k in changed for k in ("router_host", "router_user", "router_password"))
            return self._json({"ok": True, "changed": list(changed),
                               "will_reconnect": restart})

        if path == "/api/refresh":
            try:
                state = self.app.collector.poll()
                return self._json({"ok": True, "updated_at": state.get("updated_at"),
                                   "connected": state.get("connected"),
                                   "error": state.get("error")})
            except Exception as exc:  # noqa: BLE001
                return self._error(500, str(exc))

        if path == "/api/import":
            return self._json({"ok": True, **store.import_data(payload)})

        return self._error(404, "not found")


def main():
    parser = argparse.ArgumentParser(description="Монитор домашней сети")
    parser.add_argument("--host", default="127.0.0.1", help="адрес сервера")
    parser.add_argument("--port", type=int, default=8756, help="порт сервера")
    parser.add_argument("--data-dir", default=str(BASE_DIR / "data"),
                        help="папка для базы данных")
    parser.add_argument("--config", default=str(BASE_DIR / "config.json"),
                        help="файл с настройками роутера")
    parser.add_argument("--router-host", default=None)
    parser.add_argument("--router-password", default=None)
    args = parser.parse_args()

    config = {}
    cfg_path = Path(args.config)
    if cfg_path.is_file():
        try:
            config = json.loads(cfg_path.read_text(encoding="utf-8"))
        except (ValueError, OSError) as exc:
            print(f"Не удалось прочитать config.json: {exc}", file=sys.stderr)
    if args.router_host:
        config["router_host"] = args.router_host
    if args.router_password:
        config["router_password"] = args.router_password

    # значки приложения создаём при первом запуске, если их нет
    created = icons.ensure(WEB_DIR / "icons")
    if created:
        print(f"Создал значки: {', '.join(created)}")

    app = App(Path(args.data_dir), config)
    app.start()

    Handler.app = app
    httpd = ThreadingHTTPServer((args.host, args.port), Handler)
    url = f"http://{args.host}:{args.port}/"
    print("═" * 52)
    print("  Монитор домашней сети запущен")
    print(f"  Откройте:  {url}")
    print(f"  Роутер:    {app.store.get_setting('router_host')}")
    print("  Остановить: Ctrl+C")
    print("═" * 52)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nОстанавливаюсь…")
    finally:
        app.stop()
        httpd.server_close()


if __name__ == "__main__":
    main()
