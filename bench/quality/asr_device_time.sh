#!/bin/bash
# Шаг 16г: время и память распознавания parakeet на телефоне по вариантам сжатия — без установки приложения.
# Код распознавания приложения (Engine) и AsrTimeRun идут отдельным процессом (app_process) на библиотеках приложения
# (sherpa-onnx 1.13.8, onnxruntime 1.28.2), по одной модели на процесс, порядок A B C C B A. Экрана скрипт не касается.
#
#   bash bench/quality/asr_device_time.sh <куски.bin> <куски.json> <имя>=<каталог модели> …
#
# Каталоги моделей — на ПК (encoder.int8.onnx, decoder.int8.onnx, joiner.int8.onnx, tokens.txt), заливаются в
# /data/local/tmp/falar-asr и в конце удаляются. Итог — ~/.cache/falar-stand/asr-time/<время>/<имя>-<n>.json и таблица.
#
# Телефон — рабочий телефон человека. Один прогон на стенде за раз (замок, как у test_*_device.sh), и каждый прогон
# ждёт, пока телефоном не пользуются: экран погашен или последнее касание больше минуты назад, на экране FALAR или
# рабочий стол, само приложение почти не нагружает процессор, свободно не меньше гигабайта памяти.
R=$(cd "$(dirname "$0")/../.." && pwd)
MAIN=$(cd "$(git -C "$R" rev-parse --git-common-dir)/.." && pwd)
pick() { [ -e "$R/$1" ] && echo "$R/$1" || echo "$MAIN/$1"; }
ADB=${ADB:-$(pick tools/platform-tools)/adb}
BIN=$1; IDX=$2; shift 2; ARMS=("$@")
THREADS=${THREADS:-4}; MASK=${MASK:-f0}   # как распознаёт приложение: 4 потока на больших ядрах (Redmi cpu4–7)
STATE=${XDG_CACHE_HOME:-$HOME/.cache}/falar-stand; OUT=$STATE/asr-time/$(date +%Y%m%d-%H%M%S); mkdir -p "$OUT"
DT=/data/local/tmp/falar-asr
say() { printf '%s %s\n' "$(date +%T)" "$*" | tee -a "$OUT/run.log"; }

[ ${#ARMS[@]} -ge 2 ] || { echo "нужно хотя бы два варианта модели: имя=каталог"; exit 1; }
[ -n "$ANDROID_SERIAL" ] || [ "$($ADB devices | grep -c 'device$')" -le 1 ] \
  || { say "подключено несколько телефонов — укажите ANDROID_SERIAL (Redmi: f6lnlrorgi59xwge)"; exit 1; }
if [ -z "$FALAR_STAND_LOCK" ]; then
  exec 9>"$STATE/lock"
  flock -n 9 || { say "на телефоне идёт другая проверка — жду замок стенда"; flock 9; }
  export FALAR_STAND_LOCK=1
fi
$ADB get-state >/dev/null 2>&1 || { say "телефон не подключён"; exit 1; }

# ---- сборка: тот же код распознавания, что в приложении, — в dex
B=$(mktemp -d); trap 'rm -rf "$B"; $ADB shell rm -rf $DT >/dev/null 2>&1' EXIT
AJ=$(pick tools/android.jar)
javac --release 11 -nowarn -encoding UTF-8 -cp "$AJ:$R/bench/apk/libs/onnxruntime-1.29.0-classes.jar" -sourcepath "$R/bench/apk/src" \
  -d "$B/classes" "$R/bench/apk/src/dev/agenttranslator/Engine.java" "$R"/bench/apk/sherpa-java-api/*.java \
  "$R/bench/quality/AsrTimeRun.java" > "$OUT/javac.log" 2>&1 || { say "не собралось: $OUT/javac.log"; exit 2; }
java -cp "$(pick tools/r8.jar)" com.android.tools.r8.D8 --release --min-api 28 --lib "$AJ" --output "$B/asr.jar" \
  $(find "$B/classes" -name '*.class') "$R/bench/apk/libs/onnxruntime-1.29.0-classes.jar" > "$OUT/d8.log" 2>&1 \
  || { say "dex не собрался: $OUT/d8.log"; exit 2; }
J=$(pick bench/apk/jni)/arm64-v8a
need=$(du -cm "$BIN" "${ARMS[@]#*=}" | tail -1 | cut -f1)
free=$($ADB shell df -k /data/local/tmp | tail -1 | awk '{print int($4 / 1024)}')   # df телефона (toybox) не знает -m
[ "${free:-0}" -gt $((need + 1024)) ] || { say "на телефоне свободно ${free} МБ, нужно ${need} МБ и запас"; exit 1; }
$ADB shell "rm -rf $DT && mkdir -p $DT"
for f in "$B/asr.jar" "$J/libonnxruntime_sherpa.so" "$J/libsherpa-onnx-jni.so" "$BIN" "$IDX"; do
  $ADB push "$f" $DT/ >/dev/null || { say "не залилось: $f"; exit 2; }
done
for arm in "${ARMS[@]}"; do
  name=${arm%%=*}; dir=${arm#*=}; $ADB shell "mkdir -p $DT/$name"
  for f in encoder.int8.onnx decoder.int8.onnx joiner.int8.onnx tokens.txt; do
    $ADB push "$(readlink -f "$dir/$f")" $DT/$name/$f >/dev/null || { say "не залилось: $dir/$f"; exit 2; }
  done
  say "залито: $name ($(du -shL "$dir" | cut -f1))"
done

# ---- телефоном не пользуются? (как в mt_device_time.sh)
idle() {
  local p now last foc cpu mem
  $ADB get-state >/dev/null 2>&1 || { echo "телефон пропал"; return 2; }
  p=$($ADB shell dumpsys power 2>/dev/null | tr -d '\r')
  mem=$($ADB shell grep MemAvailable /proc/meminfo | tr -dc '0-9')
  [ "${mem:-0}" -ge 1000000 ] || { echo "свободно ${mem:-?} КБ памяти"; return 1; }
  cpu=$($ADB shell top -b -n 1 -q -o %CPU,ARGS 2>/dev/null | tr -d '\r' | awk '$2 == "app.falar" {print int($1); exit}')
  [ "${cpu:-0}" -lt 15 ] || { echo "приложение занято: ${cpu}% процессора"; return 1; }
  echo "$p" | grep -q 'mWakefulness=Awake' || return 0          # экран погашен
  now=$(echo "$p" | sed -n 's/.*mLastWakeTime=\([0-9]*\) (\([0-9]*\) ms ago).*/\1 \2/p' | awk '{print $1+$2}')
  last=$(echo "$p" | sed -n 's/.*mLastUserActivityTime[^=]*=\([0-9]*\).*/\1/p' | head -1)
  [ -n "$now" ] && [ -n "$last" ] && [ $((now - last)) -ge 60000 ] || { echo "касание меньше минуты назад"; return 1; }
  foc=$($ADB shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | tr -d '\r')
  echo "$foc" | grep -qE 'app\.falar|launcher|com\.miui\.home|NotificationShade' || { echo "на экране чужое: ${foc##* }"; return 1; }
}
wait_idle() {
  local why i
  for i in $(seq 240); do
    why=$(idle); case $? in 0) return 0;; 2) say "$why — замер прерван"; exit 1;; esac
    [ $((i % 10)) = 1 ] && say "жду: $why"; sleep 30
  done
  say "телефоном пользуются уже два часа — замер не начат"; exit 1
}

run() {   # имя номер
  wait_idle
  say "$1 ($2): потоков $THREADS, маска ядер $MASK · батарея $($ADB shell dumpsys battery | grep -m1 temperature | tr -dc '0-9' | sed 's/\(.\)$/,\1 °C/')"
  $ADB shell "cd $DT && taskset $MASK app_process -Djava.class.path=$DT/asr.jar -Djava.library.path=$DT /system/bin \
    dev.agenttranslator.AsrTimeRun $DT/$1 $THREADS $DT/$(basename "$BIN") $DT/$(basename "$IDX") $DT/$1-$2.json" \
    > "$OUT/$1-$2.log" 2>&1
  $ADB pull $DT/$1-$2.json "$OUT/" >/dev/null 2>&1 || { say "прогон $1-$2 не дал результата: $OUT/$1-$2.log"; tail -5 "$OUT/$1-$2.log"; return 1; }
  say "$(tail -1 "$OUT/$1-$2.log")"
}

names=(); for arm in "${ARMS[@]}"; do names+=("${arm%%=*}"); done
for name in "${names[@]}"; do run "$name" 1 || exit 2; done                     # A B C
for ((i = ${#names[@]} - 1; i >= 0; i--)); do run "${names[$i]}" 2 || exit 2; done   # C B A

python3 - "$OUT" "${names[@]}" <<'EOF' | tee -a "$OUT/run.log"
import json, sys
from pathlib import Path
out, names = Path(sys.argv[1]), sys.argv[2:]
res = {n: [json.loads((out / f'{n}-{k}.json').read_text()) for k in (1, 2)] for n in names}
base = sum(r['total_ms'] for r in res[names[0]]) / 2
print(f'| вариант | время на куски, с | к {names[0]} | RTF | загрузка, с | пик памяти |')
print('|---|---|---|---|---|---|')
for n in names:
    t = sum(r['total_ms'] for r in res[n]) / 2
    print(f"| {n} | {t / 1000:.1f} ({res[n][0]['total_ms'] / 1000:.1f}; {res[n][1]['total_ms'] / 1000:.1f}) | ×{t / base:.2f} | "
          f"{sum(r['rtf'] for r in res[n]) / 2:.3f} | {sum(r['load_ms'] for r in res[n]) / 2000:.1f} | "
          f"{max(int(r['VmHWM'].split()[0]) for r in res[n]) / 1024:.0f} МБ |")
for n in names[1:]:
    same = sum(a == b for a, b in zip(res[names[0]][0]['texts'], res[n][0]['texts']))
    print(f'{n}: тексты как у {names[0]} в {same} из {len(res[n][0]["texts"])} кусков')
EOF
say "готово: $OUT"
