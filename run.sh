#!/usr/bin/env bash
# Запуск монитора домашней сети
set -e
cd "$(dirname "$0")"
exec python3 server.py "$@"
