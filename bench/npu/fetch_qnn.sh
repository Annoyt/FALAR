#!/bin/bash
# Библиотеки для сборки с NPU (bench/apk/build.sh NPU=1) — в .stand/qnn-android, не в репозиторий:
#   ort/  — ONNX Runtime 1.29.0 с QNN для Android (Microsoft, Maven com.microsoft.onnxruntime:onnxruntime-android-qnn,
#           MIT): libonnxruntime.so вместо обычного и его libonnxruntime4j_jni.so; 9,4 МБ архив.
#   qnn/  — QNN 2.42 из публичного QAIRT SDK 2.42.0.251225 (Qualcomm, лицензия AI Stack License: распространять только
#           внутри своего приложения). Не весь SDK (1,54 ГБ): zip_peek.py читает по сети оглавление и 15 нужных файлов
#           (~58 МБ передачи, 155 МБ на диске) + LICENSE.pdf и NOTICE.txt. Версия — та же, что у qnn-runtime 2.42.0,
#           от которого зависит onnxruntime-android-qnn 1.29.0.
# Скачивание — только с разрешения владельца (правило проекта: что, откуда, сколько).
set -e
P=/home/not_me/antigravity-workspace/agentstuff/agenttranslator; Q=${QNN_DIR:-$P/.stand/qnn-android}
W=$(cd "$(dirname "$0")/../.." && pwd)
V=2.42.0.251225
SDK="https://apigwx-aws.qualcomm.com/qsc/public/v1/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/$V/v$V.zip"
AAR="https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android-qnn/1.29.0/onnxruntime-android-qnn-1.29.0.aar"
mkdir -p $Q/ort $Q/qnn $Q/tmp
# ONNX Runtime с QNN: из AAR только две .so (Python читает zip в памяти, ничего не исполняет); уже есть — не качать
if [ -s $Q/ort/libonnxruntime.so ] && [ -s $Q/ort/libonnxruntime4j_jni.so ]; then echo "ORT уже в $Q/ort"; else
curl -sfL --max-time 300 "$AAR" -o $Q/tmp/ort-qnn.aar
python3 -I - "$Q/tmp/ort-qnn.aar" "$Q/ort" <<'PY'
import sys, zipfile, pathlib
z = zipfile.ZipFile(sys.argv[1]); out = pathlib.Path(sys.argv[2])
for n in ("jni/arm64-v8a/libonnxruntime.so", "jni/arm64-v8a/libonnxruntime4j_jni.so"):
    (out / pathlib.Path(n).name).write_bytes(z.read(n)); print(n, "→", out)
PY
rm -f $Q/tmp/ort-qnn.aar
fi
# QNN_V=2.53.0 (с 17.12; 2.50.0 — 10.11) — библиотеки из Maven com.qualcomm.qti:qnn-runtime той же версии (AAR 84 МБ,
# читается ~80): ядро v85 (8 Elite Gen 6) — с 2.52. Готовые
# графы AI Hub собирает QAIRT 2.45/2.50/2.51, а граф новее библиотеки она не грузит (владелец 10.11: «собирай под все
# snapdragon»). Ссылка на QAIRT SDK 2.50 по образцу 2.42 — 404, в AAR же — те же .so, LICENSE.pdf и NOTICE.txt.
if [ -n "$QNN_V" ]; then
  J=jni/arm64-v8a
  python3 -I $W/bench/npu/zip_peek.py get "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/$QNN_V/qnn-runtime-$QNN_V.aar" --to $Q/qnn \
    $J/libQnnHtp.so $J/libQnnSystem.so $J/libQnnHtpPrepare.so \
    $J/libQnnHtpV68Stub.so $J/libQnnHtpV69Stub.so $J/libQnnHtpV73Stub.so $J/libQnnHtpV75Stub.so $J/libQnnHtpV79Stub.so $J/libQnnHtpV81Stub.so \
    $J/libQnnHtpV68Skel.so $J/libQnnHtpV69Skel.so $J/libQnnHtpV73Skel.so $J/libQnnHtpV75Skel.so $J/libQnnHtpV79Skel.so $J/libQnnHtpV81Skel.so \
    $(case $QNN_V in 2.4*|2.50.*|2.51.*) ;; *) echo $J/libQnnHtpV85Stub.so $J/libQnnHtpV85Skel.so;; esac) \
    LICENSE.pdf NOTICE.txt
  pdftotext -layout $Q/qnn/LICENSE.pdf $Q/qnn/AI-Stack-License.txt
  grep -q "AI Stack License" $Q/qnn/AI-Stack-License.txt || { echo "LICENSE.pdf — не AI Stack License, проверить"; exit 1; }
  echo "$QNN_V" > $Q/qnn/VERSION
  rmdir $Q/tmp 2>/dev/null || true
  ls -la $Q/ort $Q/qnn; exit 0
fi
# QNN: только библиотеки Android и HTP v68…v81
L=qairt/$V/lib
python3 -I $W/bench/npu/zip_peek.py get "$SDK" --to $Q/qnn \
  $L/aarch64-android/libQnnHtp.so $L/aarch64-android/libQnnSystem.so $L/aarch64-android/libQnnHtpPrepare.so \
  $L/aarch64-android/libQnnHtpV68Stub.so $L/aarch64-android/libQnnHtpV69Stub.so $L/aarch64-android/libQnnHtpV73Stub.so \
  $L/aarch64-android/libQnnHtpV75Stub.so $L/aarch64-android/libQnnHtpV79Stub.so $L/aarch64-android/libQnnHtpV81Stub.so \
  $L/hexagon-v68/unsigned/libQnnHtpV68Skel.so $L/hexagon-v69/unsigned/libQnnHtpV69Skel.so \
  $L/hexagon-v73/unsigned/libQnnHtpV73Skel.so $L/hexagon-v75/unsigned/libQnnHtpV75Skel.so \
  $L/hexagon-v79/unsigned/libQnnHtpV79Skel.so $L/hexagon-v81/unsigned/libQnnHtpV81Skel.so \
  qairt/$V/LICENSE.pdf qairt/$V/NOTICE.txt
pdftotext -layout $Q/qnn/LICENSE.pdf $Q/qnn/AI-Stack-License.txt
grep -q "AI Stack License" $Q/qnn/AI-Stack-License.txt || { echo "LICENSE.pdf — не AI Stack License, проверить"; exit 1; }
rmdir $Q/tmp 2>/dev/null || true
ls -la $Q/ort $Q/qnn
