#!/bin/bash
# «Переспросить» (RepeatAsk, экспериментально, владелец 01.11) на телефоне — по готовым разговорам, без касаний:
# экран снимается стендом uishot (и за погашенным экраном), кнопка нажимается стендом --es askrepeat 1.
#
#   bash bench/apk/test_repeat_device.sh          # INSTALL=1 — сначала поставить bench/apk/Falar.apk (build.sh)
#
# Разговор A: своя «Где здесь аптека?», затем собеседник «Bom dia, tudo bem?» с пометкой «dia» (поле doubt).
#   Q1 переключатель выключен (по умолчанию) — кнопки нет;
#   Q2 включён (--es exprepeat 1) — кнопка под репликой собеседника есть;
#   Q3 нажатие: в журнале «🔁 попросили повторить: Desculpe, não entendi a palavra «dia». Pode repetir?», у реплики в
#      разговоре — поле again, на экране — эта просьба крупно, кнопки больше нет;
#   Q4 разговор B — та же реплика без сомнительных слов: кнопки нет и при включённом;
#   Q5 в настройках — раздел «Экспериментальное» с «Переспросить»;
#   Q6 Falar не падал.
# Без звука: молчаливый режим стенда — просьба не произносится. Надписи — на языке телефона (pt или ru). В конце всё
# как было: переключатель выключен, молчаливый режим снят, тестовые разговоры удалены.
. "$(dirname "$0")/../stand.sh"   # $STAND, $PRIVATE — состояние стенда и данные телефонов внутри проекта
R=$(cd "$(dirname "$0")/../.." && pwd); A=$R/bench/apk
MAIN=$(cd "$(git -C "$R" rev-parse --path-format=absolute --git-common-dir)/.." && pwd)
if [ -z "$FALAR_STAND_LOCK" ]; then
  mkdir -p "$STAND"; exec 9>"$STAND/lock"
  flock -n 9 || { echo "на телефоне уже идёт проверка — вторую не начинаю"; exit 1; }; export FALAR_STAND_LOCK=1
fi
ADB=${ADB:-$( [ -x "$R/tools/platform-tools/adb" ] && echo "$R/tools/platform-tools/adb" || echo "$MAIN/tools/platform-tools/adb")}; PY=${PY:-python3}
PKG=app.falar; ACT=$PKG/dev.agenttranslator.MainActivity
F=/sdcard/Android/data/$PKG/files; LOG=$F/at.log
mkdir -p "$PRIVATE"; D=$(mktemp -d "$PRIVATE/repeat.XXXX")
TA=$(date +%s%3N); TB=$((TA + 1))
pass=0; fail=0
say() { printf '%s\n' "$*"; }
res() { if [ "$1" = 0 ]; then pass=$((pass+1)); say "PASS $2"; else fail=$((fail+1)); say "FAIL $2"; fi; }
sh() { $ADB shell "$@" < /dev/null 2>/dev/null | tr -d '\r'; }
FREE_S=${FREE_S:-60}
focus() { sh "dumpsys window | grep -m1 mCurrentFocus"; }
idle() {
  sh "dumpsys power" | grep -qE "mWakefulness=(Asleep|Dozing)" && return 0
  local a; a=$(sh "dumpsys power" | sed -n 's/.*lastUserActivityTime=[0-9]* (\([0-9]*\) ms ago).*/\1/p' | head -1)
  case "$(focus)" in *$PKG*|*com.miui.home*|*launcher*) [ "${a:-0}" -ge $((FREE_S * 1000)) ] && return 0;; esac; return 1
}
launch() {
  local n=0
  until idle; do n=$((n+1)); [ $n -eq 1 ] && say "  (запуск ждёт, пока телефон освободится: $(focus))"; sleep 5; done
  $ADB shell "am start -n $ACT $*" >/dev/null 2>&1
}
count() { sh "test -f $1 && wc -l < $1 || echo 0" | awk '{print $1+0}'; }
wl() { local i; for i in $(seq "$3"); do local l; l=$(sh "tail -n +$(($1+1)) $LOG | grep -E -m1 -- '$2'"); [ -n "$l" ] && { printf '%s\n' "$l"; return 0; }; sleep 1; done; return 1; }
# Разговор: «a» — с пометкой «dia» у собеседника, «b» — без пометок.
chat() {   # chat <a|b> <id>
  "$PY" - "$D/$1.json" "$1" "$2" <<'PY'
import json, sys
out, kind, tid = sys.argv[1], sys.argv[2], int(sys.argv[3])
t = [{"dir": "ru2pt", "src": "Где здесь аптека?", "dst": "Onde fica a farmácia?", "at": tid - 60000},
     {"dir": "pt2ru", "src": "Bom dia, tudo bem?", "dst": "Добрый день, как дела?", "at": tid - 30000}]
if kind == "a": t[1]["doubt"] = "4-7"
json.dump({"id": tid, "name": "ТЕСТ переспросить", "named": True, "saved": tid, "turns": t}, open(out, "w", encoding="utf-8"), ensure_ascii=False)
PY
}
# Снимок экрана стендом uishot в $D/<имя>.txt (подписи видимых видов); повтор, пока на снимке нет этого разговора.
shot() {   # shot <имя> [экран]
  local f=$F/repeat-$1 k i n0 n1
  for k in 1 2 3; do
    n0=-1; n1=; sh "rm -f $f.png $f.txt"; launch --es uishot repeat-$1 --es uiscreen "${2:-main}"
    for i in $(seq 20); do sleep 1; n1=$(sh "stat -c %s $f.txt 2>/dev/null"); [ -n "$n1" ] && [ "$n1" = "$n0" ] && break; n0=${n1:--1}; done
    $ADB pull "$f.txt" "$D/$1.txt" >/dev/null 2>&1; $ADB pull "$f.png" "$D/$1.png" >/dev/null 2>&1; sh "rm -f $f.png $f.txt"
    [ "${2:-main}" != main ] && return 0
    grep -qE 'Где здесь аптека|Desculpe, não entendi' "$D/$1.txt" 2>/dev/null && return 0
    sleep 3
  done
  return 1
}
chip() { grep -qxE 'Переспросить|Pedir para repetir' "$D/$1.txt"; }
restore() {
  say "== возврат"
  $ADB shell "am force-stop $PKG"; sleep 2
  launch --es exprepeat 0; sleep 2; launch --es silent 0; sleep 2
  $ADB shell "am force-stop $PKG"; sleep 1
  $ADB shell "rm -f $F/chats/$TA.json $F/chats/$TB.json $F/repeat-*.png $F/repeat-*.txt"
  say "  тестовые разговоры удалены · текущим снова станет: $(sh "ls -t $F/chats/ | head -1")"
  sh "dumpsys power" | grep -qE "mWakefulness=(Asleep|Dozing)" || launch
  [ -n "$KEEP" ] && say "  снимки: $D" || rm -rf "$D"
  say; say "итог: PASS $pass, FAIL $fail"
}
T0=$($ADB shell "date '+%m-%d %H:%M:%S.000'" 2>/dev/null | tr -d '\r')
crashed() { $ADB shell "logcat -d -v time -t '$T0'" 2>/dev/null | tr -d '\r' | grep -A3 'FATAL EXCEPTION' | grep -A1 'Process: app.falar' | grep -vE 'Process:|^--' | head -1 | cut -c1-160; }

[ -n "$(sh 'echo ok')" ] || { say "телефон не подключён"; exit 2; }
trap restore EXIT
if [ "$INSTALL" = 1 ]; then
  r=$($ADB install --no-incremental -r "${APK:-$A/Falar.apk}" 2>&1 | tail -1); say "== ставлю: $r"; case "$r" in Success*) ;; *) exit 1;; esac
fi
chat a $TA
$ADB shell "am force-stop $PKG"; sleep 1; $ADB push "$D/a.json" "$F/chats/$TA.json" >/dev/null 2>&1
m=$(count $LOG); launch --es silent 1 --es exprepeat 0; wl "$m" '🧩 модули:' 60 >/dev/null; sleep 2

say "== Q1–Q3: разговор с сомнительным «dia»"
shot off || { res 1 "Q1 на снимке нет тестового разговора"; exit 1; }
chip off && res 1 "Q1 выключено, а кнопка есть" || res 0 "Q1 выключено — кнопки нет"
m=$(count $LOG); launch --es exprepeat 1; wl "$m" '🧪 переспросить: включено' 15 >/dev/null; sleep 1
shot on; chip on && res 0 "Q2 включено — кнопка под репликой собеседника есть" || res 1 "Q2 включено, а кнопки нет"
m=$(count $LOG); launch --es askrepeat 1
l=$(wl "$m" "🔁 попросили повторить" 20)
case "$l" in *'Desculpe, não entendi a palavra «dia». Pode repetir?'*) res 0 "Q3 в журнале — просьба со словом «dia»";; *) res 1 "Q3 строки в журнале нет или не та: «${l:10:120}»";; esac
sleep 1; $ADB pull "$F/chats/$TA.json" "$D/a.after.json" >/dev/null 2>&1
"$PY" -c "import json,sys; t=json.load(open('$D/a.after.json',encoding='utf-8'))['turns']; sys.exit(0 if 'again' in t[-1] and 'again' not in t[0] else 1)" \
  && res 0 "Q3 у реплики собеседника — поле again" || res 1 "Q3 поля again у реплики нет"
shot asked
# крупный текст — словами, под каждым транскрипция для чтения вслух: просьба — строками «Desculpe,» … ««dia».»
grep -qx 'Desculpe,' "$D/asked.txt" && grep -qx '«dia».' "$D/asked.txt" && res 0 "Q3 на экране — просьба крупно, со словом «dia»" || res 1 "Q3 просьбы на экране нет"
chip asked && res 1 "Q3 после нажатия кнопка осталась" || res 0 "Q3 после нажатия кнопки нет"

say "== Q4: та же реплика без сомнительных слов"
chat b $TB
$ADB shell "am force-stop $PKG"; sleep 1; $ADB push "$D/b.json" "$F/chats/$TB.json" >/dev/null 2>&1
m=$(count $LOG); launch --es silent 1; wl "$m" '🧩 модули:' 60 >/dev/null; sleep 2
shot plain; chip plain && res 1 "Q4 сомнительных слов нет, а кнопка есть" || res 0 "Q4 без сомнительных слов — кнопки нет"

say "== Q5: настройки"
shot settings settings
grep -qxE 'Экспериментальное|Experimental' "$D/settings.txt" && chip settings && res 0 "Q5 в настройках — «Экспериментальное» с «Переспросить»" \
  || res 1 "Q5 раздела или переключателя в настройках нет"
c=$(crashed); [ -z "$c" ] && res 0 "Q6 Falar не падал" || res 1 "Q6 Falar упал: $c"
[ $fail = 0 ]
