#!/bin/bash
# Прогон tools/cafe_gate_eval.py (results/2026-11-07-cafe-gate.md) так, как здесь положено тяжёлым замерам на ПК:
# под общим замком стенда (flock -o $STAND/heavy.lock — ждёт чужую очередь), один процесс на одном ядре (taskset -c 0,
# один поток), под сторожем температуры 85/70 (ПК с андервольтом сбрасывается от долгой нагрузки), с пульсом в
# $STAND/heartbeat.log. Вывод — $STAND/cafe-gate-<метка>.log.
#   tools/cafe_gate.sh <метка> trace|eval <записи…> [--arms …]
#   tools/cafe_gate.sh <метка> tools/<другой>.py <аргументы…>   — другой инструмент той же проверки под тем же замком
cd "$(dirname "$0")/.." || exit 1
. bench/stand.sh
TAG=$1; shift
case "$1" in *.py) PY=$1; shift ;; *) PY=tools/cafe_gate_eval.py ;; esac
exec flock -o "$STAND/heavy.lock" bash -c '
  S=$1; TAG=$2; PY=$3; shift 3
  echo "$(date +%F" "%T) замок: cafe-gate взял — $TAG: $(basename "$PY") $*" >> "$S/heartbeat.log"
  "$S/heartbeat.sh" 9>&- 8>&- & HB=$!
  HOT=85 COOL=70 "$S/thermal_guard.sh" taskset -c 0 env OMP_NUM_THREADS=1 OPENBLAS_NUM_THREADS=1 \
    .venv/bin/python -I "$PY" "$@" > "$S/cafe-gate-$TAG.log" 2>&1
  rc=$?
  kill $HB 2>/dev/null
  echo "$(date +%F" "%T) замок: cafe-gate отпустил — $TAG (rc=$rc)" >> "$S/heartbeat.log"
  exit $rc' _ "$STAND" "$TAG" "$PY" "$@"
