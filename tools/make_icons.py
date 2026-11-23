#!/usr/bin/env python3
"""Генерация значков приложения.

Логика лежит в routemon/icons.py, чтобы сервер мог создавать значки сам.
Запуск:  python3 tools/make_icons.py
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from routemon import icons  # noqa: E402

if __name__ == "__main__":
    icons.main()
