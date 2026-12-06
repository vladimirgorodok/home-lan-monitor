"""Сборщик данных: опрашивает роутер, считает скорости и ведёт историю."""
from __future__ import annotations

import threading
import time

from .router import Router, RouterError, RouterUnreachable
from .store import Store

# читаемые названия интерфейсов
IFACE_LABELS = {
    "wlan0": "Wi-Fi 2.4 ГГц",
    "wlan1": "Wi-Fi 5 ГГц",
    "nas0_1": "TR-069 (оператор)",
}

# Счётчики, которые роутер отдаёт по интерфейсу. Для проводного устройства
# интерфейс обычно отдельный LAN-порт; для Wi-Fi он общий для всех клиентов радио.
IFACE_STAT_KEYS = (
    "rxpkt", "txpkt", "rxerr", "rxdrop", "txerr", "txdrop",
    "rxpkt_rate", "txpkt_rate", "reset",
)


def iface_label(name: str) -> str:
    if name in IFACE_LABELS:
        return IFACE_LABELS[name]
    if name.startswith("LAN") and name[3:].isdigit():
        return f"LAN{name[3:]} (проводной)"
    if name.startswith("ppp0") or "ppp" in name:
        return "Интернет (PPPoE)"
    if name.startswith("nas0"):
        return "Интернет (IPoE)"
    return name


class Collector:
    """Держит актуальный снимок состояния роутера и историю по времени."""

    def __init__(self, store: Store):
        self.store = store
        self.lock = threading.RLock()
        self.router: Router | None = None
        self._router_key: tuple | None = None
        self.state: dict = {
            "connected": False,
            "error": None,
            "updated_at": None,
            "devices": [],
            "ports": [],
            "interfaces": [],
            "pon": {},
            "system": {},
        }
        self._prev_ifaces: dict[str, tuple[int, int]] = {}
        self._prev_pon: tuple[int, int] | None = None
        self._prev_ts: int | None = None
        self._known_macs: set[str] = set()

    # ------------------------------------------------------------------ router
    def _router(self) -> Router:
        settings = self.store.settings()
        key = (settings.get("router_host"), settings.get("router_user"),
               settings.get("router_password"))
        if self.router is None or self._router_key != key:
            self.router = Router(
                host=settings.get("router_host") or "192.168.0.1",
                username=settings.get("router_user") or "admin",
                password=settings.get("router_password") or "",
            )
            self._router_key = key
        return self.router

    # -------------------------------------------------------------------- poll
    def poll(self) -> dict:
        """Один полный цикл опроса. Возвращает актуальный снимок."""
        router = self._router()
        now = int(time.time())
        try:
            data = router.snapshot()
        except RouterError as exc:
            with self.lock:
                self.state["connected"] = False
                self.state["error"] = str(exc)
                self.state["updated_at"] = now
            return dict(self.state)

        interfaces = self._rate_interfaces(data["interfaces"], now)
        pon = self._rate_pon(data.get("pon_stats") or {}, now)
        devices = self._enrich_devices(data["devices"], interfaces, now,
                                       data.get("arp") or [])

        with self.lock:
            self.state = {
                "connected": True,
                "error": None,
                "updated_at": now,
                "devices": devices,
                "ports": data.get("ports") or [],
                "interfaces": interfaces,
                "pon": {"stats": data.get("pon_stats") or {},
                        "status": data.get("pon_status") or {},
                        "rates": pon},
                "system": data.get("system") or {},
                "arp": data.get("arp") or [],
            }
            self._prev_ts = now

        self._store_history(now, interfaces, data)
        self._track_devices(devices, now)
        return dict(self.state)

    # ------------------------------------------------------------- заметки
    def with_notes(self, state: dict) -> dict:
        """Подставляет свежие заметки в готовый снимок.

        Заметку можно сохранить в любой момент, а снимок обновляется раз в
        интервал опроса, поэтому имена/заметки подмешиваем при отдаче API.
        """
        notes = self.store.notes()
        devices = []
        for device in state.get("devices", []):
            note = notes.get(device["mac"]) or {}
            devices.append({
                **device,
                "note_name": note.get("name", ""),
                "note_text": note.get("note", ""),
                "has_note": bool(note.get("name") or note.get("note")),
            })
        return {**state, "devices": devices}

    # ------------------------------------------------------------- вычисления
    def _rate_interfaces(self, rows: list[dict], now: int) -> list[dict]:
        interval = (now - self._prev_ts) if self._prev_ts else 0
        out = []
        for row in rows:
            name = row["iface"]
            prev = self._prev_ifaces.get(name)
            rx_rate = tx_rate = 0.0
            if prev and interval > 0:
                rx_rate = max(0, row["rxpkt"] - prev[0]) / interval
                tx_rate = max(0, row["txpkt"] - prev[1]) / interval
            self._prev_ifaces[name] = (row["rxpkt"], row["txpkt"])
            out.append({
                **row,
                "label": iface_label(name),
                "rxpkt_rate": round(rx_rate, 2),
                "txpkt_rate": round(tx_rate, 2),
                # счётчики могли сброситься (перезагрузка роутера)
                "reset": bool(prev and row["rxpkt"] < prev[0]),
            })
        return out

    def _rate_pon(self, stats: dict, now: int) -> dict:
        tx = stats.get("Отправлено байт")
        rx = stats.get("Получено байт")
        if not isinstance(tx, int) or not isinstance(rx, int):
            return {}
        interval = (now - self._prev_ts) if self._prev_ts else 0
        rates = {"tx_bps": 0.0, "rx_bps": 0.0}
        if self._prev_pon and interval > 0:
            rates["tx_bps"] = max(0, tx - self._prev_pon[0]) / interval
            rates["rx_bps"] = max(0, rx - self._prev_pon[1]) / interval
        self._prev_pon = (tx, rx)
        rates["tx_bytes"] = tx
        rates["rx_bytes"] = rx
        return rates

    def _enrich_devices(self, devices: list[dict], interfaces: list[dict],
                        now: int, arp: list[dict] | None = None) -> list[dict]:
        notes = self.store.notes()
        states = self.store.device_states()
        by_iface = {row["iface"]: row for row in interfaces}
        arp_by_mac = {str(row.get("mac", "")).lower(): row
                      for row in (arp or []) if row.get("mac")}
        # клиенты на каждом радио — для оценки доли (радио-трафик общий)
        radio_clients: dict[str, list[dict]] = {"wlan0": [], "wlan1": []}

        for device in devices:
            if device["kind"] == "wifi":
                radio = "wlan0" if device["numport"] == 5 else "wlan1"
                device["radio"] = radio
                radio_clients.setdefault(radio, []).append(device)

        result = []
        for device in devices:
            note = notes.get(device["mac"]) or {}
            state = states.get(device["mac"]) or {}
            alive = {
                "first_seen": state.get("first_seen"),
                "last_seen": state.get("last_seen", now),
                "online_secs": state.get("online_secs", 0) + max(
                    0, now - (state.get("last_seen") or now)),
                "sessions": state.get("sessions", 1),
                # Сколько раз устройство встречалось в опросах (сохранённый счётчик).
                "seen_count": state.get("seen_count", 0),
                "online": True,
            }
            traffic = None
            if device["kind"] == "lan":
                iface = f"LAN{device['numport']}"
                row = by_iface.get(iface)
                if row:
                    traffic = {
                        "shared": False,
                        "exact": True,
                        "scope": "exact_port",
                        "iface": iface,
                        "label": row["label"],
                        "rxpkt_rate": row["rxpkt_rate"],
                        "txpkt_rate": row["txpkt_rate"],
                        "stats": {key: row.get(key) for key in IFACE_STAT_KEYS},
                    }
            elif device["kind"] == "wifi":
                row = by_iface.get(device.get("radio"))
                if row:
                    peers = radio_clients.get(device["radio"], [])
                    total_rate = sum((d.get("txrate") or 0) for d in peers) or 1
                    share = (device.get("txrate") or 0) / total_rate
                    traffic = {
                        "shared": True,
                        "exact": False,
                        "scope": "shared_radio",
                        "iface": device["radio"],
                        "label": row["label"],
                        "rxpkt_rate": row["rxpkt_rate"],
                        "txpkt_rate": row["txpkt_rate"],
                        "stats": {key: row.get(key) for key in IFACE_STAT_KEYS},
                        "radio_clients": len(peers),
                        "radio_total_txrate": round(total_rate, 2),
                        "estimate_share": round(share, 3),
                        "estimate_rxpkt_rate": round(row["rxpkt_rate"] * share, 2),
                        "estimate_txpkt_rate": round(row["txpkt_rate"] * share, 2),
                    }
            result.append({
                **device,
                "note_name": note.get("name", ""),
                "note_text": note.get("note", ""),
                "has_note": bool(note.get("name") or note.get("note")),
                "traffic": traffic,
                "arp_match": arp_by_mac.get(str(device.get("mac", "")).lower()),
                **alive,
            })

        # устройства, которые мы знаем, но сейчас не в сети
        online_macs = {d["mac"] for d in devices}
        for mac, state in states.items():
            if mac in online_macs:
                continue
            last_seen = state.get("last_seen") or 0
            if now - last_seen > 600:  # молчит больше 10 минут — оффлайн
                note = notes.get(mac) or {}
                result.append({
                    "name": state.get("last_name") or "",
                    "mac": mac,
                    "ip": state.get("last_ip") or "",
                    "numport": None,
                    "connection": state.get("last_conn") or "—",
                    "kind": "other",
                    "txrate": None,
                    "signal": None,
                    "work_time": None,
                    "expired_time": None,
                    "type_client": "",
                    "note_name": note.get("name", ""),
                    "note_text": note.get("note", ""),
                    "has_note": bool(note.get("name") or note.get("note")),
                    "traffic": None,
                    "arp_match": arp_by_mac.get(mac),
                    "raw": {
                        "name": state.get("last_name") or "",
                        "mac": mac,
                        "ip": state.get("last_ip") or "",
                        "connection": state.get("last_conn") or "",
                    },
                    "first_seen": state.get("first_seen"),
                    "last_seen": last_seen,
                    "online_secs": state.get("online_secs", 0),
                    "sessions": state.get("sessions", 0),
                    "seen_count": state.get("seen_count", 0),
                    "online": False,
                })
        return result

    # ------------------------------------------------------------- хранение
    def _store_history(self, now: int, interfaces: list[dict], data: dict) -> None:
        self.store.add_history(now, interfaces)
        pon = data.get("pon_stats") or {}
        if isinstance(pon.get("Отправлено байт"), int) and isinstance(pon.get("Получено байт"), int):
            self.store.add_pon_history(now, pon["Отправлено байт"], pon["Получено байт"])

    def _track_devices(self, devices: list[dict], now: int) -> None:
        interval = int(self.store.get_setting("poll_interval", "30") or 30)
        online = [d for d in devices if d["online"]]
        current = {d["mac"] for d in online}
        for device in online:
            self.store.touch_device(device, now, interval)
        if self._known_macs:
            for mac in current - self._known_macs:
                device = next(d for d in online if d["mac"] == mac)
                self.store.add_event("online", mac, self._label(device),
                                     "Устройство подключилось")
            for mac in self._known_macs - current:
                self.store.add_event("offline", mac, mac, "Устройство отключилось")
        self._known_macs = current

    @staticmethod
    def _label(device: dict) -> str:
        return device.get("note_name") or device.get("name") or device["mac"]
