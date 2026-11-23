#!/usr/bin/env python3
"""Значки для Android: обычные ic_launcher.* и foreground для adaptive icon.

Использует рисование из routemon/icons.py, поэтому картинки-заготовки не нужны.
Запуск:  python3 android/tools/make_android_icons.py
"""
from __future__ import annotations

import sys
from pathlib import Path

HERE = Path(__file__).resolve()
RES = HERE.parent.parent / "res"
sys.path.insert(0, str(HERE.parent.parent.parent))  # корень проекта

from routemon import icons  # noqa: E402

# плотность экрана → размер значка в пикселях (базовый 48dp)
DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}
# canvas adaptive icon — 108dp
FG_DENSITIES = {name: int(round(size / 48 * 108)) for name, size in DENSITIES.items()}


def render_logo(size: int, logo_scale: float = 0.72) -> list[bytes]:
    """Логотип (Wi-Fi + зелёная точка) на прозрачном фоне, уменьшенный в logo_scale."""
    s = float(size)
    arcs = ((0.2930 * s, 0.55), (0.1953 * s, 0.80))
    half_w = 0.0254 * s
    dot_r = 0.0586 * s
    green = (0.7656 * s, 0.2344 * s, 0.0352 * s)
    rows = []
    for y in range(size):
        row = bytearray()
        for x in range(size):
            # масштабирование координаты вокруг центра — так логотип сжимается
            u = 0.5 * s + (x + 0.5 - 0.5 * s) / logo_scale
            v = 0.5 * s + (y + 0.5 - 0.5 * s) / logo_scale
            r, g, b, a = 255.0, 255.0, 255.0, 0.0
            for arc_r, opacity in arcs:
                cov = icons._cov_band(u, v, 0.5 * s, 0.7656 * s, arc_r, half_w, -150, -30)
                if cov > 0:
                    r, g, b, a = icons._over(icons.WHITE, cov * opacity, r, g, b, a)
            cov = icons._cov_circle(u, v, 0.5 * s, 0.7656 * s, dot_r)
            if cov > 0:
                r, g, b, a = icons._over(icons.WHITE, cov, r, g, b, a)
            cov = icons._cov_circle(u, v, green[0], green[1], green[2])
            if cov > 0:
                r, g, b, a = icons._over(icons.C_OK, cov, r, g, b, a)
            row += bytes((int(r + 0.5), int(g + 0.5), int(b + 0.5), int(a + 0.5)))
        rows.append(bytes(row))
    return rows


def main() -> None:
    print(f"Пишу значки в {RES}")
    for name, size in DENSITIES.items():
        out = RES / f"mipmap-{name}"
        out.mkdir(parents=True, exist_ok=True)
        icons.write_png(out / "ic_launcher.png", size, icons.render(size, False))
        print(f"  mipmap-{name}/ic_launcher.png  {size}x{size}")
    for name, size in FG_DENSITIES.items():
        out = RES / f"mipmap-{name}"
        out.mkdir(parents=True, exist_ok=True)
        icons.write_png(out / "ic_launcher_foreground.png", size, render_logo(size))
        print(f"  mipmap-{name}/ic_launcher_foreground.png  {size}x{size}")
    print("Готово.")


if __name__ == "__main__":
    main()
