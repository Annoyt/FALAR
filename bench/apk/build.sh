#!/bin/bash
# Сборка APK без Gradle: javac + D8 + aapt2 link + zip + zipalign + apksigner.
set -e
A=$(cd "$(dirname "$0")" && pwd); R=$A/../..; AJ=$R/tools/android.jar; R8=$R/tools/r8.jar; OUT=$A/out
rm -rf $OUT && mkdir -p $OUT/classes $OUT/stage/lib/arm64-v8a
# Ресурсы: иконка запуска (адаптивная, с монохромным слоем) и значок уведомления. Компилируются
# первыми, потому что link порождает R.java (пакет app.falar из манифеста), который нужен javac.
aapt2 compile --dir $A/res -o $OUT/res.zip
# Манифест моделей вшивается в APK ресурсом (assets/models_manifest.json): приложение качает по нему
# само. Сборка падает, если версия манифеста не равна версии приложения или файлы из репозитория
# (repo_path: затравка, корпус, частотные слова) разошлись с хэшами — иначе телефон качал бы не то,
# что проверено. Обновление: поправить app и sha256/size в models/manifest.json, выложить tools/models_publish.sh.
python3 - "$A/AndroidManifest.xml" "$R/models/manifest.json" "$R" <<'PY'
import hashlib, json, os, re, sys
am, mp, root = sys.argv[1:4]
ver = re.search(r'versionName="([^"]+)"', open(am, encoding="utf-8").read()).group(1)
m = json.load(open(mp, encoding="utf-8"))
if m.get("app") != ver: sys.exit(f"models/manifest.json: app={m.get('app')} не равно versionName={ver}")
# Чужие репозитории Hugging Face — только с закреплённым коммитом: 07.11.2026 автор parakeet перезалил файлы в main,
# и новая установка 0.36.0 перестала скачивать распознавание (размер и sha256 не те). Свой репозиторий (own_repo) —
# можно main: файлы там только добавляются, старые остаются для старых версий.
for e in m["files"] + m.get("archives", []):
    s = e.get("source", {})
    if s.get("type") == "hf" and s.get("repo") != m.get("own_repo") and not re.fullmatch(r"[0-9a-f]{40}", s.get("revision", "")):
        sys.exit(f"models/manifest.json: {e['path']} из чужого {s.get('repo')} без закреплённого коммита (revision={s.get('revision', 'main')})")
for e in m["files"]:
    if not e.get("repo_path"): continue
    p = os.path.join(root, e["repo_path"]); h = hashlib.sha256(open(p, "rb").read()).hexdigest()
    if h != e["sha256"] or os.path.getsize(p) != e["size"]: sys.exit(f"{e['repo_path']} разошёлся с манифестом ({e['path']})")
PY
mkdir -p $OUT/assets && cp $R/models/manifest.json $OUT/assets/models_manifest.json
# Словарь правки слов снимка (OcrWords): 72 тыс. португальских форм, сжатых gzip (280 КБ).
# Лежит в APK, а не среди моделей: он часть кода чтения, меняется вместе с ним и качать его отдельно
# незачем. Пересборка — tools/ocr_words.py build.
cp $R/data/ocr_words_pt.txt.gz $OUT/assets/ocr_words_pt.txt.gz
# «Что нового» после обновления (WhatsNew): пункты по версиям, окно показывается без сети.
cp $A/whatsnew.txt $OUT/assets/whatsnew.txt
# Надписи по-португальски (L, UiLang): русская строка кода — ключ, перевод — после табуляции.
cp $A/ui_pt.txt $OUT/assets/ui_pt.txt
# Тексты лицензий чужих частей (Licenses, экран «Лицензии»): GPL 3.0 — eSpeak NG в мосте JNI и данных озвучки,
# Apache 2.0, MIT. Дословно; авторы и что изменено — в Licenses.java.
mkdir -p $OUT/assets/licenses && cp $A/licenses/*.txt $OUT/assets/licenses/
# NPU=1 — сборка с распознаванием на NPU Snapdragon (Npu, NpuAsr): ONNX Runtime с QNN вместо обычного и библиотеки
# QNN 2.42 (лицензия Qualcomm AI Stack: распространять только внутри приложения — поэтому в APK, а не модулем).
# Берутся из QNN_DIR (bench/npu/fetch_qnn.sh), в репозитории их нет. Там же лицензия Qualcomm и их NOTICE — в «Лицензии».
# .stand — в основной копии проекта (и у рабочих копий .worktrees/* тоже): через общий каталог git.
MAIN=$(cd "$(git -C "$A" rev-parse --path-format=absolute --git-common-dir)/.." && pwd)
# QNN — той же версии, что готовые графы под чипы Snapdragon (Npu.QNN_VERSION; собраны AI Hub этой версией QAIRT, а
# граф новее библиотеки она не грузит): bench/npu/fetch_qnn.sh QNN_V=2.53.0 QNN_DIR=…/qnn-android-2.53. Сборка сверяет
# VERSION каталога с Npu.QNN_VERSION — иначе в APK ушли бы библиотеки, которые графы из манифеста не поднимут.
Q=${QNN_DIR:-$MAIN/.stand/qnn-android-2.53}
# MTK=1 — сборка с распознаванием на NPU MediaTek (Npu, NpuAsr; ветка mtk-npu): своя сборка дополнения ORT для
# NeuroPilot с правками для int16 (bench/npu/neuropilot-ep/build.sh) и своя заглушка libneuron_op_capability.so вместо
# закрытой из его выпуска (у неё нет лицензии; решение владельца 10.11 «своя заглушка») — из MTK_EP_DIR, в репозиторий
# не идут. ORT — обычный 1.29 из jni (или с QNN при NPU=1): дополнение — модуль.
M=${MTK_EP_DIR:-$MAIN/.stand/mtk-ep/v0.3.0-int16-stub}
if [ -n "$MTK" ]; then
  # Закрытая библиотека — 1,7 МБ, заглушка — 4,5 КБ: больше 64 КБ — значит, не заглушка, и в APK она не идёт
  [ ! -s $M/libneuron_op_capability.so ] || [ "$(stat -c %s $M/libneuron_op_capability.so)" -le 65536 ] \
    || { echo "в $M закрытая libneuron_op_capability.so ($(stat -c %s $M/libneuron_op_capability.so) байт) — в APK идёт только своя заглушка: MTK_EP_DIR=$MAIN/.stand/mtk-ep/v0.3.0-int16-stub"; exit 1; }
  [ -s $M/libonnxruntime_providers_neuropilot.so ] && [ -s $M/libneuron_op_capability.so ] \
    || { echo "MTK=1: нет дополнения NeuroPilot в $M — bench/npu/neuropilot-ep/build.sh"; exit 1; }
fi
if [ -n "$NPU" ]; then
  [ -s $Q/ort/libonnxruntime.so ] && [ -s $Q/qnn/libQnnHtp.so ] || { echo "NPU=1: нет библиотек в $Q — bench/npu/fetch_qnn.sh"; exit 1; }
  QV=$(grep -o 'QNN_VERSION = "[0-9.]*"' $A/src/dev/agenttranslator/Npu.java | grep -o '[0-9][0-9.]*')
  case "$(cat $Q/qnn/VERSION 2>/dev/null)" in "$QV"|"$QV".*) ;;
    *) echo "NPU=1: в $Q QNN «$(cat $Q/qnn/VERSION 2>/dev/null || echo без VERSION)», а графы приложения — под $QV (Npu.QNN_VERSION): QNN_V=$QV.0 QNN_DIR=$MAIN/.stand/qnn-android-$QV bash bench/npu/fetch_qnn.sh"; exit 1;; esac
  grep -q "Qualcomm AI Runtime (QNN) $QV\"" $A/src/dev/agenttranslator/Licenses.java || { echo "NPU=1: в «Лицензиях» не QNN $QV (Licenses.java)"; exit 1; }
  mkdir -p $OUT/assets/licenses/qualcomm && cp $Q/qnn/AI-Stack-License.txt $Q/qnn/NOTICE.txt $OUT/assets/licenses/qualcomm/
fi
# Шумодав нарезки «только при шуме» (DenoiseGate, GTCRN, MIT, 0,5 МБ) — в APK: включён у всех по умолчанию.
# Файл из зеркала моделей (tools/models_fetch.py), сверяется с models/manifest.json: в APK — ровно проверенное.
python3 - "$R/models/manifest.json" "$R/models/denoiser/gtcrn_simple.onnx" <<'PY'
import hashlib, json, os, sys
mp, f = sys.argv[1:3]
e = next(x for x in json.load(open(mp, encoding="utf-8"))["files"] if x["path"] == "denoiser/gtcrn_simple.onnx")
if not os.path.exists(f): sys.exit(f"нет {f} — шумодав нарезки идёт в APK: python3 tools/models_fetch.py (или ссылка на зеркало моделей)")
if os.path.getsize(f) != e["size"] or hashlib.sha256(open(f, "rb").read()).hexdigest() != e["sha256"]: sys.exit(f"{f} разошёлся с манифестом")
PY
cp $R/models/denoiser/gtcrn_simple.onnx $OUT/assets/gtcrn_simple.onnx
# minSdk и targetSdk — только из манифеста: --min-sdk-version/--target-sdk-version у aapt2 лишь подставляют
# значение, которого в манифесте нет, и здесь стояли прежние 28/33, ничего не меняя (проверено 03.10).
# tools/android.jar — API 33: так собирается и под targetSdk 35, а то, чего в 33 нет, код берёт числами.
# APP_ID — пробная копия рядом с установленной: своё имя пакета, свои данные и настройки. Нужна там, где Falar стоит из
# выпуска (подпись релизным ключом): отладочную сборку поверх телефон не примет, а удалить выпуск — стереть человеку
# разговоры (POCO владельца, 10.11). Код и ресурсы те же (R остаётся app.falar); APP_LABEL — подпись под значком.
MF=$A/AndroidManifest.xml
if [ -n "$APP_ID" ]; then
  MF=$OUT/AndroidManifest.xml
  sed "s|android:label=\"Falar\"|android:label=\"${APP_LABEL:-Falar $APP_ID}\"|" $A/AndroidManifest.xml > $MF
  grep -q "android:label=\"${APP_LABEL:-Falar $APP_ID}\"" $MF || { echo "APP_ID: подпись под значком не подставилась"; exit 1; }
fi
aapt2 link -o $OUT/base.apk --manifest $MF ${APP_ID:+--rename-manifest-package $APP_ID} -I "$AJ" --java $OUT/gen -A $OUT/assets $OUT/res.zip
javac --release 11 -nowarn -cp "$AJ:$A/libs/onnxruntime-1.29.0-classes.jar" -d $OUT/classes $A/src/dev/agenttranslator/*.java $A/sherpa-java-api/*.java $OUT/gen/app/falar/R.java
# Код выхода D8 не терять: раньше его вывод шёл через grep с «|| true», и когда 28.09.2026 на
# сборке упала сама JVM (внутренняя ошибка JIT), скрипт спокойно собрал APK без половины кода —
# на 250 КБ меньше. Такой файл ушёл бы и в релиз: release.sh проверяет подпись, а не содержимое.
D8OUT=$(java -cp $R8 com.android.tools.r8.D8 --release --min-api 28 --lib "$AJ" --output $OUT/stage $(find $OUT/classes -name '*.class') $A/libs/onnxruntime-1.29.0-classes.jar 2>&1) \
  || { echo "$D8OUT" | tail -20; echo "D8 упал — APK не собран"; exit 1; }
echo "$D8OUT" | grep -vE 'warning|Warning|^Note' || true
[ -s $OUT/stage/classes.dex ] && [ $(stat -c %s $OUT/stage/classes.dex) -gt 400000 ] \
  || { echo "classes.dex пуст или подозрительно мал ($(stat -c %s $OUT/stage/classes.dex 2>/dev/null) байт) — APK не собран"; exit 1; }
# SLIM=1 — сборка без llama.cpp: это 228 МБ из 285 ради необязательного контекстного уточнителя.
# Приложение без него работает, переключатель «🧠 контекст» просто сообщает об ошибке.
if [ -n "$SLIM" ]; then
  for f in $A/jni/arm64-v8a/*.so; do case "$(basename $f)" in libllama*|libggml*|libmtmd*) ;; *) cp $f $OUT/stage/lib/arm64-v8a/;; esac; done
else
  cp $A/jni/arm64-v8a/*.so $OUT/stage/lib/arm64-v8a/
fi
if [ -n "$NPU" ]; then
  cp $Q/ort/libonnxruntime.so $Q/ort/libonnxruntime4j_jni.so $OUT/stage/lib/arm64-v8a/   # ORT 1.29.0 с QNN вместо обычного
  cp $Q/qnn/*.so $OUT/stage/lib/arm64-v8a/
fi
[ -z "$MTK" ] || cp $M/libonnxruntime_providers_neuropilot.so $M/libneuron_op_capability.so $OUT/stage/lib/arm64-v8a/
# Мост sherpa-onnx без синтеза речи (с 0.38.0, tools/sherpa-jni/build-notts.sh): в нём нет eSpeak NG (GPL-3.0) и Piper —
# озвучку делает синтез телефона (SysTts), а GPL не может лежать в одном APK с закрытыми библиотеками Qualcomm (NPU).
# Мост — из third_party/falar-jni/notts основной копии (в git его нет), сверяется по sha256: с прежним мостом (Piper,
# eSpeak) из bench/apk/jni сборка не выходит. Ниже — и проверка, что ни в одной .so нет eSpeak.
JNI_NOTTS=${JNI_NOTTS:-$MAIN/third_party/falar-jni/notts/libsherpa-onnx-jni.so}
JNI_NOTTS_SHA=2815e34a723f1b02e4a7a1621d3a4dade3c2da18d8c142c4fa4f758e15cc6bea
[ -s "$JNI_NOTTS" ] && [ "$(sha256sum "$JNI_NOTTS" | cut -c1-64)" = "$JNI_NOTTS_SHA" ] \
  || { echo "нет моста sherpa без синтеза речи ($JNI_NOTTS) или он не тот — bash tools/sherpa-jni/build-notts.sh"; exit 1; }
cp "$JNI_NOTTS" $OUT/stage/lib/arm64-v8a/libsherpa-onnx-jni.so
for f in $OUT/stage/lib/arm64-v8a/*.so; do
  [ "$(strings -a $f | grep -i -E '(^|[^a-z])espeak' | wc -l)" = 0 ] || { echo "в $(basename $f) нашлось eSpeak — в APK его быть не должно"; exit 1; }
done
# Сомнительные слова (WordConf) помечаются по уверенности распознавателя, а её отдаёт только пересобранный мост JNI
# (tools/sherpa-jni): в нём конструктор результата с восемью аргументами. С прежним приложение работает, но слов
# не помечает — об этом предупреждение.
grep -qaF '(Ljava/lang/String;[Ljava/lang/String;[FLjava/lang/String;Ljava/lang/String;Ljava/lang/String;[F[F)V' \
  $OUT/stage/lib/arm64-v8a/libsherpa-onnx-jni.so \
  || echo "⚠ libsherpa-onnx-jni.so без уверенности распознавателя (tools/sherpa-jni/README.md): сомнительные слова не помечаются"
# Версию берём только из манифеста: здесь оставались --version-code 10 --version-name 1.0 от
# старой нумерации, и сборка расходилась бы с тем, что записано в проекте.
cp $OUT/base.apk $OUT/unaligned.apk; (cd $OUT/stage && zip -q -r ../unaligned.apk classes.dex lib)
zipalign -f 4 $OUT/unaligned.apk $OUT/aligned.apk
# Подпись. По умолчанию отладочный ключ из репозитория — для стенда. Для публичной сборки:
#   FALAR_KEYSTORE=~/falar-release.keystore FALAR_KS_PASS=... bash bench/apk/build.sh
# Пароли передаются через окружение (apksigner понимает env:ИМЯ), а не аргументом: аргумент виден
# в списке процессов любому на машине. Ключ и пароль в репозиторий не попадают никогда; сменить
# ключ после первого публичного релиза нельзя без переустановки у всех, кто поставил.
# Имя: -npu — сборка с NPU (QNN, а у выпуска ещё и NeuroPilot: release.sh собирает NPU=1 MTK=1), -mtk — только
# NeuroPilot (стенд MediaTek).
SUF=${SLIM:+-slim}; if [ -n "$NPU" ]; then SUF=$SUF-npu; elif [ -n "$MTK" ]; then SUF=$SUF-mtk; fi
OUTAPK=$A/Falar$SUF${APP_ID:+-$APP_ID}.apk
if [ -n "$FALAR_KEYSTORE" ]; then
  [ -f "$FALAR_KEYSTORE" ] || { echo "нет файла ключа: $FALAR_KEYSTORE"; exit 1; }
  [ -n "$FALAR_KS_PASS" ] || { echo "нужен FALAR_KS_PASS (пароль хранилища)"; exit 1; }
  export FALAR_KS_PASS FALAR_KEY_PASS=${FALAR_KEY_PASS:-$FALAR_KS_PASS}
  apksigner sign --ks "$FALAR_KEYSTORE" --ks-key-alias "${FALAR_KEY_ALIAS:-falar}" \
    --ks-pass env:FALAR_KS_PASS --key-pass env:FALAR_KEY_PASS --out $OUTAPK $OUT/aligned.apk
  KIND="релизный ключ"
else
  apksigner sign --ks $R/tools/debug.keystore --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --out $OUTAPK $OUT/aligned.apk
  KIND="ОТЛАДОЧНЫЙ ключ, не для раздачи"
fi
ls -la $OUTAPK | awk -v k="$KIND" '{print "APK:",$5/1048576,"MB",$NF,"·",k}'
sha256sum $OUTAPK | awk '{print "sha256:",$1}'
