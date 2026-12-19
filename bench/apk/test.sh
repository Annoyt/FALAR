#!/bin/bash
# Настольные тесты того кода из APK, который не зависит от Android:
#   ModelStore — загрузка моделей против локального сервера с обрывами, битыми файлами, 404, 503;
#   Heard      — «это прочли вслух с экрана», с упором на то, чтобы не съесть ответ собеседника;
#   Updates    — сравнение версий и разбор описания релиза, включая мусор вместо описания;
#   Brief      — бюджет контекста уточнителя, чтобы запрос не перерастал окно модели; ответ, вобравший фон
#                (длиннее реплики в разы, с куском другой реплики), — мимо реплики и выученного;
#   Chats      — правка человека неприкосновенна для автоматики («два перевода подряд» после правки);
#   Memo       — память разговора: кто говорит (по грамматике исходников), ключевые детали, потолок;
#                собеседники по голосам: сколько, имя из представления, о чём говорит каждый;
#   Voices     — голоса разговора: фраза кнопкой FALAR — знакомый голос или новый, номера, имена, файл;
#   Fbank      — признаки отпечатка голоса: сверка с эталоном tools/voiceprint_ref.py на живых записях;
#   BargeIn    — перебивание: человек поверх озвучки — приглушить, убедиться, замолчать; стук — отбой;
#                шаг в шаг с tools/barge_eval.py (… golden);
#   WordList   — свои слова: искажённое имя находится, обычное слово («sábado») именем не подменяется;
#   Pressure   — когда выгружать уточнитель по сигналу памяти: пик от подъёма пережидаем;
#   Gain       — чувствительность микрофона: ограничитель держит потолок и форму волны, срез — нет;
#   Hearing    — как слышно фразу: перегруз главнее тишины и шума, пороги, цифра в строке;
#   Cloud      — порядок облачных моделей: «быстрее» и «точнее», размер по имени;
#   Modules    — модули: по умолчанию под телефон, «как было» у обновившегося, какие кнопки есть;
#   TextRules  — текст вывески: регистр прописного текста, название улицы только с заглавной;
#   OcrCore    — офлайн-чтение снимка без моделей: рамки, вырез, строки и абзацы, цвета наложения;
#                со сверкой с эталоном tools/ocr_ref.py, если он собран (tools/ocr_golden.py);
#   OcrWords   — правка слов снимка по словарю: пропущенная буква, ударения, слипшиеся слова, но
#                не имена и не английский; со сверкой с tools/ocr_words.py (… golden);
#   Feedback   — ссылки обратной связи: GitHub по шаблонам не длиннее замеренного предела, бот в Telegram
#                с меткой топика; сверка полей и меток с .github/ISSUE_TEMPLATE и bot/lib/feedback.js;
#   Telemetry  — статистика по согласию: счётчики распознавания, ступени фона, правки, сбой без текста ошибки,
#                пакет и звук, отправка на локальный сервер, перехват сбоя только с согласием;
#   VoiceOut   — что озвучивать: «авто» в наушниках только русский, через динамик оба; ручной выбор;
#   DenoiseGate — шумодав нарезки «только при шуме»: когда включается и выключается по фону комнаты;
#   Wiener     — дешёвый шумодав для детектора речи в тишине: счёт как у близнеца в tools/vad_denoise_eval.py;
#   Screen     — что показывают экраны 0.26.0: ход перевода и загрузки в реплике, строка под названием,
#                гаснет ли «Улучшить», «Память разговора», метки модулей, «Облако», подсказка «Слов»;
#   WhatsNew   — «Что нового» после обновления: пункты всех пропущенных версий, сначала новое; сам
#                whatsnew.txt — разбирается, пункты короткие, запись для versionCode манифеста есть;
#   Clips      — живой звук реплик: формат по версии Android, имя без затирания соседнего, усиление тихой
#                записи при проигрывании (сам кодек, ClipCodec, — на телефоне: bench/audio/clip_bench.sh);
#   Learn      — «Слова»: реплики стенда (поле stand) не считаются;
#   Cards      — карточки «Слов» и «Фраз»: связка вместо слова, живые примеры от разных людей, перевод
#                именно своего предложения, фразы разными голосами, свои фразы — по сказанному по-русски;
#   Practice   — «Скажите сами»: что говорить, какие слова распознаны, вердикт по слову карточки;
#   BackupRules — резервная копия: в облако Google ничего, на новый телефон всё (манифест и res/xml).
#   Inbox — сказанное во время загрузки на диске: имена, звук туда и обратно, поток до нарезки, что берётся после выгрузки.
#   Slicer — сборка куска из кадров слушания: подпор, хвост, выдержка, минимум речи; тишина конца — подпор следующего,
#            разрыв кадров закрывает кусок сейчас, предел длины режет по тихому кадру;
#   Numbers — португальские числа словами для озвучки и транскрипции: числительные, род, деньги, время, проценты.
#   VoiceMsg — голосовое из мессенджера: склейка кусков, длительность, файл, отправитель, куда «Отправить перевод…», пометка 🎙;
#   Licenses — экран «Лицензии»: у каждой модели манифеста и библиотеки APK есть автор и лицензия, тексты дословны,
#              исходники GPL (espeak-ng) названы;
#   L — надписи по-португальски: выбор языка, у каждой надписи кода и пункта whatsnew.txt есть перевод в ui_pt.txt,
#       вставки совпадают, лишних строк нет; в экранах нет русских строк мимо L.
#   MicPair — два канала записи: копия одного микрофона или два разных, уровни, на сколько позже слышит правый.
# Сами экраны (касания, цвета, раскладка) — на телефоне: bench/apk/test_ui_device.sh и соседние.
# Мутационное тестирование тех же классов — bench/apk/mutate.sh.
#   bash bench/apk/test.sh
# org.json на столе берётся с Maven (на телефоне он в системе); tools/json.jar не в git.
# Cloud.java собирается с заглушками Android (tools/android.jar) — нужен только разбор ответа Cloud.Review.
set -e
A=$(cd "$(dirname "$0")" && pwd); R=$A/../..; J=$R/tools/json.jar; AJ=$R/tools/android.jar; OUT=$A/out/test
[ -f "$J" ] || curl -sSL -o "$J" https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar
rm -rf "$OUT"; mkdir -p "$OUT"
javac --release 11 -nowarn -cp "$J:$AJ:$A/libs/onnxruntime-1.29.0-classes.jar" -d "$OUT" \
  $A/src/dev/agenttranslator/L.java $A/test/LTest.java \
  $A/src/dev/agenttranslator/ModelStore.java $A/test/ModelStoreTest.java \
  $A/src/dev/agenttranslator/Heard.java $A/test/HeardTest.java \
  $A/src/dev/agenttranslator/Updates.java $A/test/UpdatesTest.java \
  $A/src/dev/agenttranslator/Brief.java $A/test/BriefTest.java \
  $A/src/dev/agenttranslator/Chats.java $A/src/dev/agenttranslator/Phrasebook.java \
  $A/src/dev/agenttranslator/TextRules.java $A/src/dev/agenttranslator/Translit.java $A/test/ChatsTest.java \
  $A/src/dev/agenttranslator/Memo.java $A/src/dev/agenttranslator/Cloud.java $A/test/MemoTest.java \
  $A/src/dev/agenttranslator/Voices.java $A/test/VoicesTest.java \
  $A/src/dev/agenttranslator/Fbank.java $A/test/FbankTest.java \
  $A/src/dev/agenttranslator/BargeIn.java $A/test/BargeInTest.java \
  $A/src/dev/agenttranslator/WordList.java $A/test/WordListTest.java \
  $A/src/dev/agenttranslator/Pressure.java $A/test/PressureTest.java \
  $A/src/dev/agenttranslator/Gain.java $A/test/GainTest.java $A/test/CloudTest.java \
  $A/src/dev/agenttranslator/Hearing.java $A/test/HearingTest.java \
  $A/src/dev/agenttranslator/OcrCore.java $A/test/OcrCoreTest.java \
  $A/src/dev/agenttranslator/OcrWords.java $A/test/OcrWordsTest.java \
  $A/src/dev/agenttranslator/Modules.java $A/test/ModulesTest.java $A/test/TextRulesTest.java \
  $A/src/dev/agenttranslator/Screen.java $A/test/ScreenTest.java \
  $A/src/dev/agenttranslator/WhatsNew.java $A/test/WhatsNewTest.java \
  $A/src/dev/agenttranslator/DenoiseGate.java $A/test/DenoiseGateTest.java \
  $A/src/dev/agenttranslator/Wiener.java $A/test/WienerTest.java \
  $A/src/dev/agenttranslator/Feedback.java $A/test/FeedbackTest.java \
  $A/src/dev/agenttranslator/VoiceOut.java $A/test/VoiceOutTest.java \
  $A/src/dev/agenttranslator/Telemetry.java $A/test/TelemetryTest.java \
  $A/src/dev/agenttranslator/Clips.java $A/test/ClipsTest.java \
  $A/src/dev/agenttranslator/Learn.java $A/test/LearnTest.java $A/test/BackupRulesTest.java \
  $A/src/dev/agenttranslator/Cards.java $A/test/CardsTest.java \
  $A/src/dev/agenttranslator/Practice.java $A/test/PracticeTest.java \
  $A/src/dev/agenttranslator/Inbox.java $A/test/InboxTest.java \
  $A/src/dev/agenttranslator/Slicer.java $A/test/SlicerTest.java \
  $A/src/dev/agenttranslator/Numbers.java $A/test/NumbersTest.java \
  $A/src/dev/agenttranslator/VoiceMsg.java $A/test/VoiceMsgTest.java \
  $A/src/dev/agenttranslator/MicPair.java $A/test/MicPairTest.java \
  $A/src/dev/agenttranslator/WordConf.java $A/test/WordConfTest.java \
  $A/src/dev/agenttranslator/NpuWire.java $A/src/dev/agenttranslator/NpuCheck.java $A/test/NpuWireTest.java \
  $A/src/dev/agenttranslator/Npu.java $A/src/dev/agenttranslator/NpuAsr.java $A/test/NpuTest.java \
  $A/src/dev/agenttranslator/Licenses.java $A/test/LicensesTest.java \
  $A/src/dev/agenttranslator/TtsVoices.java $A/test/TtsVoicesTest.java \
  $A/src/dev/agenttranslator/RefineVoice.java $A/test/RefineVoiceTest.java \
  $A/src/dev/agenttranslator/RepeatAsk.java $A/test/RepeatAskTest.java
fail=0
java -cp "$OUT:$J" dev.agenttranslator.ModelStoreTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.LicensesTest "$R" "$A/jni/arm64-v8a" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.TtsVoicesTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.RefineVoiceTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.HeardTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.UpdatesTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.BriefTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.ChatsTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.MemoTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.VoicesTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.FbankTest "$A/test/voiceprint_golden.json" "$R" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.BargeInTest "$A/test" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.WordListTest "$R/data/common_words.txt" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.PressureTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.GainTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.HearingTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.CloudTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.OcrCoreTest "$R/bench/ocr/runs/golden" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.OcrWordsTest "$R/data/ocr_words_pt.txt.gz" "$R/bench/ocr/runs/golden" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.ModulesTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.TextRulesTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.ScreenTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.FeedbackTest "$R" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.VoiceOutTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.TelemetryTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.WhatsNewTest "$A/whatsnew.txt" "$A/AndroidManifest.xml" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.DenoiseGateTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.ClipsTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.LearnTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.BackupRulesTest "$A" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.CardsTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.PracticeTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.WienerTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.LTest "$A" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.InboxTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.SlicerTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.NumbersTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.VoiceMsgTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.MicPairTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.WordConfTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.NpuWireTest || fail=1
java -cp "$OUT:$J" dev.agenttranslator.NpuTest "$R/models/manifest.json" || fail=1
java -cp "$OUT:$J" dev.agenttranslator.RepeatAskTest || fail=1
exit $fail
