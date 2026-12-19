#!/bin/bash
# Шаг 20: запуск tools/se_eval.py в нужном окружении — по одному тяжёлому делу (общий замок .stand/heavy.lock),
# на одном ядре, под сторожем температуры (ПК с андервольтом: HOT=85 COOL=70).
#   bash tools/se_run.sh gpu|cpu|sherpa|torch <команда se_eval.py> …
#     gpu    — ~/tools/venv-comet-gpu + onnxruntime-gpu (распознавание, ONNX на видеокарте)
#     cpu    — то же окружение, потоковые ONNX кадр за кадром на процессоре
#     sherpa — .venv проекта (sherpa-onnx: GTCRN тем же путём, что в приложении)
#     torch  — ~/tools/venv-se (PyTorch на видеокарте: clearvoice, denoiser, demucs, speechbrain, TIGER)
set -e
R=$(cd "$(dirname "$0")/.." && pwd)
MAIN=$(cd "$(git -C "$R" rev-parse --path-format=absolute --git-common-dir)/.." && pwd); STAND=$MAIN/.stand
V=$HOME/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
env=$1; shift
case $env in
  gpu|cpu) PY=$HOME/tools/venv-comet-gpu/bin/python; export LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib PYTHONPATH=$HOME/tools/ort-gpu-pkg;;
  sherpa) PY=$MAIN/.venv/bin/python;;
  torch) PY=$HOME/tools/venv-se/bin/python; export LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib;;
  *) echo "окружение: gpu|cpu|sherpa|torch"; exit 2;;
esac
exec flock -o "$STAND/heavy.lock" env HOT=85 COOL=70 "$STAND/thermal_guard.sh" taskset -c 2 "$PY" "$R/tools/se_eval.py" "$@"
