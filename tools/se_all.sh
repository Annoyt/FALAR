#!/bin/bash
# Шаг 20, этап 1: шумодавы по очереди — очищенный звук живых реплик (окружение модели), затем распознавание fp32 на
# видеокарте. Сделанное пропускается: можно прервать и запустить снова.
#   bash tools/se_all.sh [--den] [модель …]    без моделей — все по порядку ниже; --den — только очистка звука
R=$(cd "$(dirname "$0")/.." && pwd)
MAIN=$(cd "$(git -C "$R" rev-parse --path-format=absolute --git-common-dir)/.." && pwd)
SE=$MAIN/private/work/se
env_of() {
  case $1 in
    gtcrn) echo sherpa;;
    ulunas|fastenhancer|dtln|rnnoise) echo cpu;;
    nsnet2|dpdfnet*|zipenhancer|voxlock) echo gpu;;
    *) echo torch;;
  esac
}
ALL="rnnoise dtln gtcrn ulunas nsnet2 zipenhancer voxlock deepfilternet3 frcrn mossformergan metadns64 tiger sepformer metricganplus htdemucs mossformer2 dpdfnet2 dpdfnetbaseline dpdfnet4 dpdfnet8 fastenhancer"
DEN_ONLY=; [ "$1" = --den ] && { DEN_ONLY=1; shift; }
for m in ${@:-$ALL}; do
  if [ ! -f "$SE/den/$m.live.npz" ]; then
    echo "== $(date +%H:%M) $m: шумодав ($(env_of $m))"
    bash "$R/tools/se_run.sh" "$(env_of $m)" denoise "$m" --set live 2>&1 | grep --line-buffered -v "^  $m live:\|[Ww]arn"
    [ "${PIPESTATUS[0]}" -eq 0 ] || { echo "!! $m: шумодав упал"; continue; }
  fi
  [ -n "$DEN_ONLY" ] && continue
  n=$("$MAIN/.venv/bin/python" -c "import json,sys; print(len(json.load(open(sys.argv[1]))['texts']))" "$SE/asr/$m.live.fp32.json" 2>/dev/null || echo 0)
  if [ "$n" -lt 1637 ]; then
    echo "== $(date +%H:%M) $m: распознавание"
    bash "$R/tools/se_run.sh" gpu asr "$m" --set live 2>&1 | tail -2
    [ "${PIPESTATUS[0]}" -eq 0 ] || echo "!! $m: распознавание упало"
  fi
done
echo "== $(date +%H:%M) готово"
