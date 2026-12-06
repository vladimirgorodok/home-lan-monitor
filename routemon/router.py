"""Клиент админ-панели роутера Transservice TS-4022 (Realtek Boa / GPON).

Общается с роутером по HTTP/1.0 через «сырой» сокет: прошивка на базе Boa
отдаёт заголовки, которые не переваривает стандартный http.client, зато
ручной разбор работает стабильно.

Единственная активная админ-сессия: роутер пускает только одного
пользователя за раз, поэтому при конфликте поднимается RouterBusy.
"""
from __future__ import annotations

import hashlib
import json
import re
import socket
import urllib.parse

# numport → человеко-понятное подключение
WIFI_2G = 5
WIFI_5G = 6

DEFAULT_HOST = "192.168.0.1"
DEFAULT_USER = "admin"


class RouterError(Exception):
    """Общая ошибка обращения к роутеру."""


class RouterBusy(RouterError):
    """Роутер занят другой админ-сессией."""


class RouterAuthError(RouterError):
    """Не удалось авторизоваться (неверный пароль)."""


class RouterUnreachable(RouterError):
    """Роутер не отвечает."""


def _enc(value) -> str:
    """URL-кодирование как в admin/common.js (пробел → +)."""
    return (
        urllib.parse.quote(str(value), safe="!~*'()-._")
        .replace("!", "%21")
        .replace("'", "%27")
        .replace("(", "%28")
        .replace(")", "%29")
        .replace("~", "%7E")
        .replace("%20", "+")
    )


def _checksum(text: str) -> int:
    """postSecurityFlag из postTableEncrypt() в admin/common.js."""
    data = text.encode()
    total = 0
    for i in range(0, len(data), 4):
        word = 0
        for j, ch in enumerate(data[i:i + 4]):
            word += ch << (24 - 8 * j)
        total += word
    return (~((total & 0xFFFF) + (total >> 16))) & 0xFFFF


def _md5_crypt(password: str, salt: str = "$1$") -> str:
    """Реализация md5-crypt ($1$) на чистом Python.

    Прошивка роутера присылает пароль именно в этом виде; модуль crypt
    удалён из Python 3.13, поэтому считаем хеш сами.
    """
    pw = password.encode()
    magic = b"$1$"
    salt_b = salt.encode()
    if salt_b.startswith(magic):
        salt_b = salt_b[len(magic):]
    salt_b = salt_b[:8]

    ctx = hashlib.md5(pw + magic + salt_b)
    alt = hashlib.md5(pw + salt_b + pw).digest()

    i = len(pw)
    while i > 0:
        ctx.update(alt[:min(16, i)])
        i -= 16
    i = len(pw)
    while i:
        ctx.update(b"\x00" if (i & 1) else pw[:1])
        i >>= 1
    digest = ctx.digest()

    for i in range(1000):
        md = hashlib.md5()
        md.update(pw if (i & 1) else digest)
        if i % 3:
            md.update(salt_b)
        if i % 7:
            md.update(pw)
        md.update(digest if (i & 1) else pw)
        digest = md.digest()

    alphabet = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    def to64(value: int, count: int) -> str:
        out = ""
        for _ in range(count):
            out += alphabet[value & 0x3F]
            value >>= 6
        return out

    encoded = ""
    for a, b, c in ((0, 6, 12), (1, 7, 13), (2, 8, 14), (3, 9, 15), (4, 10, 5)):
        encoded += to64(digest[a] << 16 | digest[b] << 8 | digest[c], 4)
    encoded += to64(digest[11], 2)
    return "$1$" + salt_b.decode() + "$" + encoded


def _json_array(page: str, name: str):
    """Достаёт JS-массив `let name = [...]` со страницы."""
    match = re.search(
        r"(?:let|var)\s+" + re.escape(name) + r"\s*=\s*(\[.*?\])\s*;",
        page,
        re.S,
    )
    if not match:
        return None
    try:
        return json.loads(match.group(1))
    except json.JSONDecodeError:
        return None


def _strip_tags(value: str) -> str:
    value = re.sub(r"<br\s*/?>", ", ", value, flags=re.I)
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", value)).strip(" ,")


# содержимое одной ячейки таблицы — без «перепрыгивания» в соседние ячейки
_CELL = r"((?:(?!</?t[dh])[\s\S])*?)"


def _kv_table(page: str) -> dict:
    """Разбирает таблицы вида <th>ключ</th><td>значение</td>."""
    pairs = re.findall(
        r"<th[^>]*>" + _CELL + r"</th>\s*<td[^>]*>" + _CELL + r"</td>",
        page, re.S | re.I,
    )
    result = {}
    for key, value in pairs:
        result[_strip_tags(key).rstrip(":").strip()] = _strip_tags(value)
    return result


class Router:
    def __init__(self, host: str = DEFAULT_HOST, username: str = DEFAULT_USER,
                 password: str = "", timeout: float = 10.0):
        self.host = host
        self.username = username
        self.password = password
        self.timeout = timeout
        self.sessionid: str | None = None
        self.last_error: str | None = None

    # ------------------------------------------------------------------ HTTP
    def _request(self, method: str, path: str, body: str | None = None):
        try:
            sock = socket.create_connection((self.host, 80), timeout=self.timeout)
        except OSError as exc:
            raise RouterUnreachable(f"Роутер {self.host} недоступен: {exc}") from exc
        try:
            headers = (
                f"{method} {path} HTTP/1.0\r\n"
                f"Host: {self.host}\r\n"
                "User-Agent: home-lan-monitor/1.0\r\n"
                "Accept: */*\r\n"
            )
            if self.sessionid:
                headers += f"Cookie: sessionid={self.sessionid}\r\n"
            if body is not None:
                payload_len = len(body.encode("utf-8"))
                headers += (
                    "Content-Type: application/x-www-form-urlencoded\r\n"
                    f"Content-Length: {payload_len}\r\n"
                )
            sock.sendall((headers + "\r\n").encode() + (body.encode() if body else b""))
            chunks = []
            while True:
                try:
                    chunk = sock.recv(65536)
                except socket.timeout as exc:
                    raise RouterUnreachable("Тайм-аут связи с роутером") from exc
                if not chunk:
                    break
                chunks.append(chunk)
        finally:
            sock.close()
        raw = b"".join(chunks)
        head, _, payload = raw.partition(b"\r\n\r\n")
        return head.decode("latin1"), payload.decode("utf-8", "replace")

    def login(self) -> str:
        if not self.password:
            raise RouterAuthError("Пароль роутера не задан")
        pw_hash = _md5_crypt(self.password)
        fields = [
            ("challenge", ""),
            ("username", self.username),
            ("password", pw_hash),
            ("submit-url", "/admin/login.asp"),
            ("save", "Авторизоваться"),
        ]
        prefix = "".join(f"{n}={_enc(v)}&" for n, v in fields)
        body = prefix + f"postSecurityFlag={_checksum(prefix)}"
        head, payload = self._request("POST", "/boaform/admin/formLogin", body)
        if "другой пользователь" in payload:
            raise RouterBusy("Роутер занят другой админ-сессией")
        if "formLogin" in payload and "неверн" in payload.lower():
            raise RouterAuthError("Неверный пароль роутера")
        match = re.search(r"sessionid=([0-9a-fA-F]+)", head)
        if not match:
            match = re.search(
                r"Set-Cookie:\s*sessionid=([0-9a-fA-F]+)", head, re.I
            )
        if not match:
            raise RouterAuthError("Роутер не выдал sessionid — проверьте пароль")
        self.sessionid = match.group(1)
        self.last_error = None
        return self.sessionid

    @staticmethod
    def _is_login_page(payload: str) -> bool:
        """Страница входа вместо запрошенной — сессия не принята.

        Роутер отдаёт либо форму входа, либо короткую заглушку
        `window.open("/admin/login.asp", …)`, либо пустой ответ.
        """
        if not payload.strip():
            return True
        low = payload.lower()
        if "formlogin" in low or "авторизоваться" in low:
            return True
        if "login.asp" in low and "window.open" in low:
            return True
        return False

    def get(self, path: str) -> str:
        head, payload = self._request("GET", path)
        if self._is_login_page(payload):
            self.login()
            head, payload = self._request("GET", path)
            if self._is_login_page(payload):
                raise RouterBusy("Роутер занят другой админ-сессией")
        return payload

    def post(self, path: str, fields) -> str:
        prefix = "".join(f"{n}={_enc(v)}&" for n, v in fields)
        body = prefix + f"postSecurityFlag={_checksum(prefix)}"
        head, payload = self._request("POST", path, body)
        if self._is_login_page(payload):
            self.login()
            head, payload = self._request("POST", path, body)
            if self._is_login_page(payload):
                raise RouterBusy("Роутер занят другой админ-сессией")
        return payload

    # ----------------------------------------------------------- выгрузки
    def devices(self) -> list[dict]:
        """Список клиентов (проводные + беспроводные), без дублей по MAC."""
        pages = ["/wired-clients.asp", "/wlan-clients.asp"]
        found: dict[str, dict] = {}
        for path in pages:
            try:
                page = self.get(path)
            except RouterError:
                continue
            for client in _json_array(page, "clients") or []:
                mac = (client.get("mac") or "").lower()
                if not mac:
                    continue
                found.setdefault(mac, {}).update(client)
        return [_normalize_client(c) for c in found.values()]

    def ports(self) -> list[dict]:
        page = self.get("/wired-clients.asp")
        return _json_array(page, "ports_info") or []

    def interfaces(self) -> list[dict]:
        """Счётчики пакетов по интерфейсам со страницы статистики."""
        page = self.get("/admin/stats.asp")
        rows = []
        for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", page, re.S | re.I):
            cells = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
            if len(cells) < 7:
                continue
            name = _strip_tags(cells[0])
            if not name:
                continue
            numbers = []
            for cell in cells[1:7]:
                digits = re.sub(r"[^0-9]", "", cell)
                numbers.append(int(digits) if digits else 0)
            rows.append({
                "iface": name,
                "rxpkt": numbers[0],
                "rxerr": numbers[1],
                "rxdrop": numbers[2],
                "txpkt": numbers[3],
                "txerr": numbers[4],
                "txdrop": numbers[5],
            })
        return rows

    def pon_stats(self) -> dict:
        page = self.get("/admin/pon-stats.asp")
        data = {}
        for key, value in re.findall(
            r"<th>" + _CELL + r"</th>\s*<td>" + _CELL + r"</td>", page, re.S | re.I
        ):
            key = _strip_tags(key).rstrip(":").strip()
            value = _strip_tags(value)
            data[key] = int(value) if value.isdigit() else value
        return data

    def pon_status(self) -> dict:
        page = self.get("/admin/status_pon.asp")
        raw = _kv_table(page)
        # значения приходят с единицами измерения: "45.222656 C"
        parsed = {}
        for key, value in raw.items():
            num = re.match(r"^(-?\d+(?:\.\d+)?)\s*(.*)$", value)
            parsed[key] = (
                {"value": float(num.group(1)), "unit": num.group(2).strip()}
                if num else value
            )
        return parsed

    def system(self) -> dict:
        page = self.get("/admin/status.asp")
        info = _kv_table(page)
        # часть подписей в info-таблице лежит в <td><b>…</b></td>, а не в <th>
        for label, value in re.findall(
            r"<td[^>]*>" + _CELL + r"</td>\s*<td[^>]*>" + _CELL + r"</td>",
            page, re.S | re.I,
        ):
            if "<b>" in label.lower():
                info.setdefault(_strip_tags(label), _strip_tags(value))

        # У Boa половина строк идёт без тега <tr>, поэтому «нарезаем» таблицы
        # по всем ячейкам подряд, а не по строкам.
        cells = [_strip_tags(c) for c in
                 re.findall(r"<td[^>]*>" + _CELL + r"</td>", page, re.S | re.I)]

        def rows(starts: set, width: int) -> list[list[str]]:
            out = []
            for i, cell in enumerate(cells):
                if cell in starts and len(cells) - i >= width:
                    out.append(cells[i:i + width])
            return out

        wifi = [{"ssid": r[0], "band": r[1], "channel": r[2], "bandwidth": r[3],
                 "encryption": r[4], "standards": r[5], "clients": r[6]}
                for r in rows({f"SSID{i}" for i in range(1, 9)}, 7)]
        lan = [{"name": r[0], "status": r[1], "speed": r[2], "mode": r[3]}
               for r in rows({"LAN1", "LAN2", "LAN3", "LAN4"}, 4)]
        wan = [{"iface": r[0], "vlan": r[1], "mac": r[2], "type": r[3],
                "protocol": r[4], "ip": r[5], "gateway": r[6], "dns": r[7],
                "status": r[8]}
               for r in rows({"HSI", "nas0_1"}, 9)]
        return {
            "info": info,
            "wifi": wifi,
            "wan": wan,
            "lan": lan,
            "uptime": info.get("Время работы", ""),
            "model": info.get("Модель", ""),
            "vendor": info.get("Производитель", ""),
            "firmware": info.get("Версия ПО", ""),
            "serial": info.get("Серийный номер", ""),
        }

    def arp(self) -> list[dict]:
        page = self.get("/admin/arptable.asp")
        rows = []
        for ip, mac in re.findall(
            r"<td>\s*([0-9.]+)\s*</td>\s*<td>\s*([0-9a-fA-F:-]+)\s*</td>", page
        ):
            rows.append({"ip": ip, "mac": mac.replace("-", ":").lower()})
        return rows

    # ------------------------------------------------------- общий снимок
    def snapshot(self) -> dict:
        """Собирает всё, что нужно приложению, за один проход."""
        return {
            "devices": self.devices(),
            "ports": self.ports(),
            "interfaces": self.interfaces(),
            "pon_stats": self.pon_stats(),
            "pon_status": self.pon_status(),
            "system": self.system(),
            "arp": self.arp(),
        }


def _normalize_client(client: dict) -> dict:
    numport = client.get("numport")
    if numport in (WIFI_2G, WIFI_5G):
        connection = "2.4 ГГц" if numport == WIFI_2G else "5 ГГц"
        kind = "wifi"
    elif isinstance(numport, int) and 1 <= numport <= 4:
        connection = f"LAN{numport}"
        kind = "lan"
    else:
        connection = "—"
        kind = "other"

    signal = client.get("signal_strength")
    txrate = client.get("txrate")
    try:
        signal = int(signal) if signal not in (None, "") else None
    except (TypeError, ValueError):
        signal = None
    try:
        txrate = float(txrate) if txrate not in (None, "") else None
    except (TypeError, ValueError):
        txrate = None

    return {
        "name": (client.get("name") or "").strip(),
        "mac": (client.get("mac") or "").lower(),
        "ip": client.get("ip") or "",
        "numport": numport,
        "connection": connection,
        "kind": kind,
        "txrate": txrate,
        "signal": signal,
        "work_time": client.get("work_time"),
        "expired_time": client.get("expired_time"),
        "type_client": client.get("type_client", ""),
        # Все поля, которые прислал роутер, сохраняем без потерь: прошивка
        # может отдавать дополнительные данные, не используемые в основной таблице.
        "raw": dict(client),
    }
