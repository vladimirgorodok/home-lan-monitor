"""Генератор значков приложения без внешних зависимостей.

Рисует знак (скруглённый градиентный квадрат + Wi-Fi и зелёная точка
«на связи») и сохраняет его в PNG. Сервер вызывает ensure() при старте,
поэтому значки появляются автоматически, даже если их нет в репозитории.

Отдельный запуск:  python3 tools/make_icons.py
"""
from __future__ import annotations

import math
import struct
import zlib
from pathlib import Path

C_TOP = (0x38, 0xBD, 0xF8)   # #38bdf8
C_BOT = (0x63, 0x66, 0xF1)   # #6366f1
C_OK = (0x34, 0xD3, 0x99)    # #34d399
WHITE = (0xFF, 0xFF, 0xFF)

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def _clamp(v, lo, hi):
    return lo if v < lo else hi if v > hi else v


def _mix(a, b, t):
    return tuple(a[i] + (b[i] - a[i]) * t for i in range(3))


def _cov_round_rect(px, py, size, radius):
    cx = cy = size / 2
    hx = hy = size / 2
    dx = abs(px - cx) - (hx - radius)
    dy = abs(py - cy) - (hy - radius)
    ax, ay = max(dx, 0), max(dy, 0)
    sd = math.hypot(ax, ay) + min(max(dx, dy), 0) - radius
    return _clamp(0.5 - sd, 0.0, 1.0)


def _cov_circle(px, py, cx, cy, r):
    return _clamp(0.5 + (r - math.hypot(px - cx, py - cy)), 0.0, 1.0)


def _cov_band(px, py, cx, cy, radius, half_w, a0, a1):
    dx, dy = px - cx, py - cy
    dist = math.hypot(dx, dy)
    if dist <= 0:
        return 0.0
    band = _clamp(0.5 - (abs(dist - radius) - half_w), 0.0, 1.0)
    if band <= 0:
        return 0.0
    ang = math.degrees(math.atan2(dy, dx))
    feather = math.degrees(1.0 / max(dist, 1.0))
    ends = (_clamp((ang - a0) / feather, 0.0, 1.0)
            * _clamp((a1 - ang) / feather, 0.0, 1.0))
    return band * ends


def _over(color, cov, r, g, b, a):
    da = a / 255.0
    oa = cov + da * (1 - cov)
    if oa <= 0:
        return (0.0, 0.0, 0.0, 0.0)
    return (
        (color[0] * cov + r * da * (1 - cov)) / oa,
        (color[1] * cov + g * da * (1 - cov)) / oa,
        (color[2] * cov + b * da * (1 - cov)) / oa,
        oa * 255.0,
    )


def render(size: int, maskable: bool = False) -> list[bytes]:
    radius = 0.0 if maskable else 0.2266 * size
    scale = 0.80 if maskable else 1.0
    scx, scy = 0.5 * size, 0.7656 * size
    arcs = ((0.2930 * size * scale, 0.55), (0.1953 * size * scale, 0.80))
    half_w = 0.0254 * size * scale
    dot_r = 0.0586 * size * scale
    green = (0.7656 * size, 0.2344 * size, 0.0352 * size * scale)

    rows = []
    for y in range(size):
        row = bytearray()
        py = y + 0.5
        for x in range(size):
            px = x + 0.5
            bg = _cov_round_rect(px, py, size, radius)
            t = _clamp((px + py) / (2 * size), 0.0, 1.0)
            col = _mix(C_TOP, C_BOT, t)
            glow = _clamp(1 - (py / size) / 0.6, 0.0, 1.0) * 0.18
            col = _mix(col, WHITE, glow)
            r, g, b, a = col[0], col[1], col[2], bg * 255.0

            for arc_r, opacity in arcs:
                cov = _cov_band(px, py, scx, scy, arc_r, half_w, -150, -30)
                if cov > 0:
                    r, g, b, a = _over(WHITE, cov * opacity, r, g, b, a)
            cov = _cov_circle(px, py, scx, scy, dot_r)
            if cov > 0:
                r, g, b, a = _over(WHITE, cov, r, g, b, a)
            cov = _cov_circle(px, py, green[0], green[1], green[2])
            if cov > 0:
                r, g, b, a = _over(C_OK, cov, r, g, b, a)

            row += bytes((int(r + 0.5), int(g + 0.5), int(b + 0.5), int(a + 0.5)))
        rows.append(bytes(row))
    return rows


def write_png(path: Path, size: int, rows: list[bytes]) -> Path:
    raw = b"".join(b"\x00" + row for row in rows)

    def chunk(tag: bytes, data: bytes) -> bytes:
        return (struct.pack(">I", len(data)) + tag + data
                + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))

    png = PNG_SIGNATURE
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(raw, 9))
    png += chunk(b"IEND", b"")
    path.write_bytes(png)
    return path


ICONS = ((192, "icon-192.png", False), (512, "icon-512.png", False),
         (512, "maskable-512.png", True))


def _valid_png(path: Path, size: int) -> bool:
    try:
        data = path.read_bytes()
    except OSError:
        return False
    if not data.startswith(PNG_SIGNATURE) or len(data) < 100:
        return False
    # ширина/высота из IHDR
    return data[16:24] == struct.pack(">II", size, size)


def ensure(out_dir: Path, force: bool = False) -> list[str]:
    """Создаёт отсутствующие (или повреждённые) значки. Возвращает список имён."""
    out_dir.mkdir(parents=True, exist_ok=True)
    created = []
    for size, name, maskable in ICONS:
        target = out_dir / name
        if not force and _valid_png(target, size):
            continue
        write_png(target, size, render(size, maskable))
        created.append(name)
    return created


def main(out_dir: Path | None = None) -> None:
    out_dir = out_dir or Path(__file__).resolve().parent.parent / "web" / "icons"
    print(f"Генерирую значки в {out_dir}:")
    for name in ensure(out_dir, force=True):
        print(f"  {name}")
    print("Готово.")


if __name__ == "__main__":
    main()
