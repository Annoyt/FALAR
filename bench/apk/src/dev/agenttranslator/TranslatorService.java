package dev.agenttranslator;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.*;
import android.net.*;
import android.os.*;
import android.util.Log;
import com.k2fsa.sherpa.onnx.*;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Foreground-сервис (§5): держит движок, микрофон, VAD и воспроизведение; живёт с погашенным экраном. */
public class TranslatorService extends Service {
  static final String TAG = "AT", CH = "at_pipeline", ACT_STOP = "dev.agenttranslator.STOP"; static final int NOTIF = 1;
  public interface Listener { void onLog(String s); void onStatus(String s); void onReady();
    /** Реплика разобранной, а не строкой журнала: экрану нужно показать стороны по отдельности —
     *  португальскую крупно (её читает собеседник), русскую мелко. */
    void onTurn(String dir, String src, String dst, boolean refined);
    /** Строка-подсказка на экране разговора: причина отказа, итог пересмотра. null — только обновить кнопку «Улучшить». */
    void onHint(String s);
    /** Список реплик изменился не через новую реплику: правка, пересмотр, удаление. */
    void onHistory();
    /** По последней реплике попросили повторить (RepeatAsk): экрану — показать просьбу. */
    default void onAsked() {}
    /** Имена собственные из облачного ответа — кандидаты в свои слова, добавляет человек. */
    void onNames(java.util.List<String[]> names, boolean manual);
    /** Модели по манифесту: чего не хватает, ход загрузки. Первый вызов — итог проверки при старте. */
    void onModels(ModelStore.State s);
    /** Состояние проверки и установки обновления приложения; пустая строка — сказать нечего. */
    void onUpdate(String state);
    /** Что приложение делает прямо сейчас: «перевожу…», «уточняю перевод» — для полосы на экране
     *  разговора. kind — чья работа (BUSY_ORDER): живой перевод и уточнитель экран показывает в
     *  реплике, облако и загрузки — в шапке. what == null — ничего; total > 0 — сделано done из
     *  total, иначе без хода. */
    void onBusy(String kind, String what, int done, int total);
    /** Снимок прочитан и переведён: реплика «📷» с меткой at легла в разговор chatId — показать
     *  перевод поверх снимка. */
    void onPhoto(long chatId, long at);
    /** Включённые модули изменились: спрятать или показать их кнопки и пункты. */
    void onModules();
    /** Модели грузятся, но говорить, удерживать, снимать и набирать уже можно: кнопки — тусклые, рабочие.
     *  Готовность — onReady. */
    void onEarly();
    /** Сказанное во время загрузки распознано, перевод — когда поднимется переводчик. */
    void onHeard(String dir, String text); }
  public class LocalBinder extends Binder { public TranslatorService get() { return TranslatorService.this; } }
  final IBinder binder = new LocalBinder(); final Handler main = new Handler(Looper.getMainLooper());
  final ExecutorService worker = Executors.newSingleThreadExecutor(); volatile Listener listener;
  /** Граница фразы: знак конца предложения — либо перевод строки. Строка вывески знаков препинания
   *  не имеет, и без второго условия «FARMÁCIA / Aberto das 8h às 20h / Proibido fumar» уезжало
   *  в перевод одним куском: получалось «АФРАКТИКА … Пройбиду Фумар». */
  static final String SENT = "(?<=[.!?…])\\s+(?=\\S)|\\s*\\n+\\s*";
  /** Порог «похоже на ожидаемый язык». Замер на настоящих выводах parakeet: свои фразы 0.50–1.00,
   *  чужой язык и шум 0.00–0.27, между ними разрыв. См. results/2026-09-12-langgate.md. */
  static final double LANG_MIN = 0.40;
  public volatile Engine eng; public Phrasebook pb; public Speaker spk; public WordList words; public Cloud cloud; public Chats chats; public Learn learn; volatile boolean recording = false, vadMode = false, running = true, capturing = false; volatile long muteUntil = 0;
  // ---- пока грузятся модели (владелец 03.10: «запись на распознавание уже надо вести», «главное чтобы это
  // не мешало процессу загрузки»). Микрофон открывается до моделей, кадры копятся в очереди захвата; как
  // поднялось распознавание (engAsr) — нарезка и распознавание накопленного, текст сразу на экране; перевод,
  // голоса разговора и запись в разговор — в worker, за загрузкой, по порядку; озвучка грузится последней.
  /** Распознавание и нарезка готовы (Engine.asrUp), перевод ещё грузится. Тот же объект, что потом станет eng;
   *  eng по-прежнему значит «готово всё, кроме, может быть, озвучки». */
  volatile Engine engAsr;
  /** Загрузка идёт: кнопки на экране тусклые, но работают (Listener.onEarly). */
  public volatile boolean loading = false;
  /** Озвучка ещё грузится (loadTtsLate): перевод не ждёт её, а встаёт в очередь озвучки. */
  volatile boolean ttsLoading = false;
  /** Распознать сказанное до готовности перевода — своим потоком: worker в это время грузит модели. */
  final ExecutorService early = Executors.newSingleThreadExecutor();
  /** Сколько фраз ещё у early: пока они не отданы в worker, новые идут за ними, чтобы порядок не сбился. */
  final java.util.concurrent.atomic.AtomicInteger earlyPending = new java.util.concurrent.atomic.AtomicInteger();
  /** Недоразобранное на диске — на случай выгрузки посреди загрузки (Inbox). */
  volatile Inbox inbox;
  /** Стенд (--es earlylisten 0|1, с следующего запуска): 0 — как было, микрофон ждёт загрузки. */
  volatile boolean earlyListen = true;
  /** Стенд (--es earlyasr now|wait, с следующего запуска): wait — распознавание накопленного ждёт перевода,
   *  чтобы не отнимать у его загрузки ядра. */
  volatile boolean earlyAsrWait = false;
  /** Когда начался запуск (boot): от него стенд меряет, когда что появилось. */
  volatile long bootAt = 0;
  /** Фразы, отданные worker и ещё не разобранные (submitPhrase): озвучка грузится, когда их нет (loadTtsLate). */
  final java.util.concurrent.atomic.AtomicInteger phraseJobs = new java.util.concurrent.atomic.AtomicInteger();
  /** Нарезка посреди фразы: её ещё говорят — озвучка подождёт, пока фразу не переведут. */
  final Object asrLock = new Object();
  /** «Читаю вслух»: человек держит крупный текст и произносит португальскую фразу сам, по
   *  транскрипции. Микрофон в это время глух — иначе приложение слышит владельца, считает его
   *  собеседником и переводит ему же его фразу обратно. */
  public volatile boolean readingAloud = false;
  /** Последняя проговорённая вслух португальская фраза и когда закончилась её озвучка. */
  volatile String spokenPt; volatile long spokenPtEnd;
  /** 0 — слушать всегда, 1 — молчать, пока держат текст, 2 — молчать, пока показана транскрипция.
   *  При 1 и 2 работают ещё два тихих фильтра: своя фраза с экрана и свой голос по-португальски. */
  public volatile int readGuard = 1;
  /** Найденное обновление и строка о нём для экрана. Магазина нет, и без этой проверки человек,
   *  поставивший сборку однажды, о следующей не узнает никогда. */
  public volatile Updates.Info update; public volatile String updateState = ""; public volatile boolean updateBusy = false;
  /** Стенд: описание релиза берётся отсюда вместо GitHub. Не сохраняется. */
  public volatile String updateBase;
  /** Стендовое (bench/air): «молчать» — переводить, но не озвучивать, иначе собственный голос
   *  лезет в воздух между фразами и портит замер; уровень фона для SNR каждого сегмента. */
  /** Стенд (--es feedonly 1): микрофон в нарезку не идёт и вне подачи записи — слышна только подача.
   *  Без этого после «▷ подача закончена» нарезка снова слушала комнату, а gain_sweep ждал, пока журнал
   *  перестанет расти, — 02.10 16 минут живых сегментов с домашними разговорами. Снимается сбросом fromUi
   *  и перезапуском сервиса (не сохраняется). */
  volatile boolean feedOnly = false;
  volatile boolean silent = false; volatile double noiseRms = 0; volatile double segNoiseDb = Double.NaN, segDb = Double.NaN; volatile long segAt = 0; volatile long segPos = 0; volatile String fixedDir = null; volatile String dumpSegs = null; volatile int rawSec = 0; volatile boolean feeding = false; volatile long vadSamples = 0; volatile boolean duplex = true; volatile boolean autoLang = true; volatile String micSource = "builtin";
  /** Что слушаем. Микрофон открыт только пока включена хотя бы одна кнопка или идёт удержание:
   *  фоновое прослушивание без спроса — это и лишний расход, и запись чужих разговоров. */
  public volatile boolean listenPt = false, listenRu = false; volatile boolean probing = false; volatile boolean keepWarm = true; volatile int padMs = 0; volatile double outGainDb = 0, micGainDb = 0; volatile String split = "off"; int trackCh = 1; AudioTrack spkTrack; int spkRate = 0; volatile AudioDeviceInfo capRouted = null; final List<float[]> rawBuf = new ArrayList<>();
  /** Чувствительность прослушивания. Ставится в потоке нарезки, а не при захвате: там она
   *  одинаково ложится на живой микрофон и на подачу записи (feedwav), и её можно проверять на
   *  записях комнаты. Удержанию — своя, на всю фразу при отпускании (pttStop). */
  final Gain gainListen = new Gain(16000);
  /** Стенд: false — прежний срез по ±0,99 вместо ограничителя (--es limiter 0); gainTest —
   *  чувствительность на прогон (--es micgaintest), главнее настройки и в неё не пишется. Отдельным
   *  полем, потому что после подъёма движков micGainDb перечитывается из настроек и затёр бы её. */
  volatile boolean limiterOn = true; volatile double gainTest = Double.NaN;
  /** Автоматическая чувствительность — по умолчанию. По замеру на записях комнаты
   *  (results/2026-09-29-mic-gain.md) и нарезка, и распознавание лучше всего при речи около
   *  −24 dBFS; громче и тише — хуже в обе стороны, и одна ручка не подходит разом тихому и обычному
   *  собеседнику: +24 дБ спасают тихого (WER 56 → 15 %) и портят обычного (16 → 28 %).
   *  Прослушивание: после каждой фразы усиление сдвигается к нужному на AUTO_STEP пути и
   *  запоминается: очень тихую речь (−48 dBFS) VAD не слышит вовсе, и сессия, начатая с нуля,
   *  теряла первые восемь фраз, пока не поймала одну. Удержание: фраза есть целиком, и усиление
   *  считается по ней самой. */
  static final double TARGET_DB = -24, AUTO_MIN = -12, AUTO_MAX = 24, AUTO_STEP = 0.7;
  volatile boolean micAuto = true; volatile double autoDb = 0;
  double micGain() { double t = gainTest; return !Double.isNaN(t) ? t : micAuto ? autoDb : micGainDb; }
  boolean autoOn() { return micAuto && Double.isNaN(gainTest); }
  static double clampAuto(double db) { return Math.max(AUTO_MIN, Math.min(AUTO_MAX, db)); }
  void saveAuto() { getSharedPreferences("at", MODE_PRIVATE).edit().putFloat("micautodb", (float) autoDb).apply(); }
  /** Уровень входа для полосы на экране, dBFS после усиления: пик кадров с плавным спадом
   *  (1,5 дБ за кадр 32 мс), чтобы опрос 5–10 раз в секунду видел всплески, а не случайный кадр.
   *  levelOver — вход в кадре упёрся в край шкалы ещё до усиления. */
  volatile float levelDb = -120; volatile boolean levelOver = false; volatile long levelAt = 0;
  /** Как слышно, 0…1 (Hearing.Live) — цвет кнопки удержания и полоски под кнопками слушания:
   *  1 — зелёный, 0 — красный, −1 — цвета ещё нет (речи пока не было). Считается по речи с начала
   *  удержания или слушания; паузы его не трогают, и в паузе цвет держится. Держат кнопку и молчат
   *  полторы секунды — 0, «не слышу». liveSpeech — речь была в последнюю секунду (полоска слушания
   *  в паузе серая). */
  volatile float liveQ = -1; volatile boolean liveSpeech = false;
  /** Стенд: звук вместо микрофона у удержания (--es micfile), 16 кГц; micFilePos — где мы в нём
   *  (с нуля на каждом нажатии). */
  volatile float[] micFile = null; int micFilePos = 0;
  /** Оценки для liveQ — по удержанию целиком и по каждой нарезанной фразе слушания, как их итоги в
   *  журнале. У удержания — в шкале до усиления, фон свой; у слушания — после усиления, фон нарезки
   *  (noiseRms). Каждую трогает только свой поток — удержание поток захвата, слушание поток нарезки;
   *  сброс слушания извне — флагом, его делает сам поток нарезки. */
  final Hearing.Live pttLive = new Hearing.Live(), listenLive = new Hearing.Live();
  volatile boolean listenLiveReset = true;
  /** Сброс VAD извне — тоже флагом: Silero живёт в потоке нарезки, и reset() из другого потока
   *  посреди acceptWaveform() ронял приложение («Vad_acceptWaveform: vector», поток vad) — так
   *  выключали «Слушать», пока шёл звук (test_hearing_device.sh на Redmi 01.10: два прогона из трёх,
   *  в том числе на 0.26.0 как вышла). */
  volatile boolean vadReset = false;
  /** Подача записи началась — шумодав нарезки с чистого листа, счёт его времени тоже (стенд --es
   *  vaddenoise). Счёт ведёт поток нарезки, итог пишет поток подачи, когда очередь кадров разобрана:
   *  после подачи кадров может не быть вовсе, и ждать следующего кадра, чтобы написать итог, нельзя. */
  volatile boolean dnReset = false; volatile long dnCostNs, dnCostCpu, dnCostFrames, dnCostAll; volatile String dnCostMode = "raw";
  /** Цена фильтра Винера (ступень 3): процессорное время потока и кадров, с той же подачи записи. */
  volatile long qCostCpu, qCostFrames;
  /** Модель шумодава нарезки — из APK (assets/gtcrn_simple.onnx, 0,5 МБ, GTCRN, MIT): он включён у всех по
   *  умолчанию, качать его отдельно незачем. Движку нужен путь к файлу, поэтому модель один раз за жизнь
   *  процесса сверяется с копией во внутренней папке приложения и, если та другой длины (новая версия,
   *  обрыв записи), переписывается через временный файл. Не вышло — null, нарезка по исходному. */
  volatile File dnModelFile;
  File dnModel() {
    File f = dnModelFile;
    if (f != null) return f;
    f = new File(new File(getFilesDir(), "denoiser"), "gtcrn_simple.onnx");
    try (java.io.InputStream in = getAssets().open("gtcrn_simple.onnx")) {
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[1 << 16]; int n;
      while ((n = in.read(b)) > 0) bo.write(b, 0, n);
      if (f.length() != bo.size()) {
        f.getParentFile().mkdirs();
        File tmp = new File(f.getPath() + ".part");
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) { bo.writeTo(o); }
        if (!tmp.renameTo(f)) throw new java.io.IOException("не переименовался " + tmp);
      }
      return dnModelFile = f;
    } catch (Exception e) { log("🔇 модель шумодава не легла в папку приложения: " + e); return null; }
  }
  /** Во что обошёлся шумодав нарезки: доля времени, когда он работал, и сколько ядра он ест, пока работает, —
   *  по процессорному времени потока нарезки. Время по часам — справочно: при подаче записи ×4 рядом
   *  распознаёт parakeet, потоки делят ядра, и часы завышают цену (на первом прогоне — 18 %). */
  void logDn(String mode, long ns, long cpu, long frames, long all) {
    if (all == 0) return;
    double sec = frames * FRAME_MS / 1000.0, core = frames == 0 ? 0 : cpu / 1e9 / sec, wall = frames == 0 ? 0 : ns / 1e9 / sec;
    long qf = qCostFrames, qc = qCostCpu;
    String q = qf == 0 ? "" : String.format(Locale.ROOT, "; фильтр Винера для детектора — %.1f %% ядра потока", 100 * (qc / 1e9) / (qf * FRAME_MS / 1000.0));
    log(String.format(Locale.ROOT, "🔇 шумодав нарезки (%s): работал %.0f %% времени (%.0f с из %.0f), пока работает — %.1f %% ядра по процессору потока (по часам %.1f %%)%s",
        mode, 100.0 * frames / all, sec, all * FRAME_MS / 1000.0, 100 * core, 100 * wall, q));
    tsv("vaddn_cost", mode, "" + frames, "" + all, "" + (cpu / 1000000), "" + (ns / 1000000));
  }
  /** Фон комнаты по слушанию, dBFS до усиления, и когда он мерился (uptime). Удержанию он нужен,
   *  когда в самой записи тишины нет — заговорили сразу, отпустили сразу. Годен ROOM_MS: комната
   *  за пару минут меняется редко, а устаревший фон занизил бы шум. */
  volatile double roomDb = Double.NaN; volatile long roomAt = 0; double pttRoomDb = Double.NaN;
  static final long ROOM_MS = 120_000;
  double room() { return android.os.SystemClock.uptimeMillis() - roomAt <= ROOM_MS ? roomDb : Double.NaN; }
  /** Как слышно последнюю фразу, для журнала at.tsv: речь и фон по самой фразе, доли отсчётов —
   *  перегруз входа, работа ограничителя, срез. */
  volatile double segGainDb = 0, segSpeechDb = Double.NaN, segFloorDb = Double.NaN, segOverPct = 0, segLimPct = 0, segCutPct = 0;
  final List<float[]> pttBuf = new ArrayList<>(); String pttDir = "pt2ru"; AudioTrack track; int trackRate = 0; Thread capThread;
  PowerManager.WakeLock wl; volatile String lastDir, lastSrc, lastDst, lastLine = "";
  /** Сомнительные слова последней реплики (WordConf): исходник и пары [начало, конец) знаков в нём — одним
   *  объектом, чтобы экран не взял пометки одной реплики к тексту другой, пока сервис меняет последнюю. */
  public static final class Doubt {
    public final String src; public final int[] spans;
    Doubt(String src, int[] spans) { this.src = src; this.spans = spans; }
    /** Пометки для текста src; к другому тексту — никаких. */
    public int[] of(String text) { return src.equals(text) ? spans : new int[0]; }
  }
  public volatile Doubt lastDoubt = null;
  /** В журнал уже сказано, отдаёт ли библиотека распознавателя уверенность в словах (один раз за запуск). */
  volatile boolean probsTold = false;
  public static class Turn { public final int n; public final String dir, asr, mt; public final long at; public volatile String refined;
    /** Реплику поправили или удалили, пока она ждала озвучки: поток озвучки её пропускает. */
    public volatile boolean dropped;
    /** Уточнение до озвучки (RefineVoice): идёт или кончилось (live; null — не начиналось), с какого времени ждёт голос
     *  (liveT0, мс), ответ уточнителя (liveOut; null — тот же перевод, отброшен или не успел) и записана ли реплика. */
    volatile java.util.concurrent.CountDownLatch live; volatile long liveT0; volatile String liveOut; boolean saved;
    Turn(int n, String d, String a, String m, long at) { this.n = n; dir = d; asr = a; mt = m; this.at = at; } }
  public final List<Turn> history = Collections.synchronizedList(new ArrayList<>()); int turnNo = 0;
  /** Знаков на токен у модели уточнителя — замер при её запуске (Brief). */
  volatile double llmCpt = Brief.DEFAULT_CHARS_PER_TOKEN;
  public volatile Llm llm; public volatile boolean contextMode = false; final ExecutorService llmWorker = Executors.newSingleThreadExecutor(); volatile boolean refinePending = false, refineRunning = false;
  /** «Уточнять до озвучки» (RefineVoice, владелец 10.11): при «Точнее» голос выбранного языка ждёт уточнитель. */
  public volatile String refineVoice = RefineVoice.PT;
  /** Уточнение до озвучки — своим потоком: проход разбора на llmWorker его в очереди не держит, а сам уступает ему
   *  (refineLoop ждёт, пока liveBusy > 0). */
  final ExecutorService liveExec = Executors.newSingleThreadExecutor(r -> new Thread(r, "refine-live"));
  final java.util.concurrent.atomic.AtomicInteger liveBusy = new java.util.concurrent.atomic.AtomicInteger();
  volatile boolean llmLoading = false, liveLoadSaid = false;
  /** Интервалы разбора контекста, в репликах: 0 — только по кнопке. Локальный — уточнитель 🧠,
   *  облачный — пересмотр всего разговора. Счётчики идут с последнего разбора и сбрасываются
   *  ручным нажатием; cloudBackoff удваивает облачный интервал после отказа 429 или обрыва —
   *  бесплатные модели лимитируют по частоте, и автоматика не должна выжигать попытки к моменту,
   *  когда человек нажмёт кнопку сам. */
  public volatile int refineEvery = 3, cloudEvery = 0; volatile int sinceLocal = 0, sinceCloud = 0, cloudBackoff = 1;
  public volatile boolean cloudBusy = false; volatile boolean cloudSkipLogged = false;
  /** Облако — на своём исполнителе: перебор моделей длится до 45 с, и всё это время речь
   *  (worker) и локальный уточнитель (llmWorker) стоять не должны. */
  final ExecutorService cloudWorker = Executors.newSingleThreadExecutor();
  /** «Хранить звук собеседников»: португальская речь собеседника ложится рядом с репликой (Chats, поле
   *  `audio`; Clips, ClipCodec), пока жив разговор. По умолчанию выключено — решение владельца 03.10:
   *  приложение не должно молча копить записи окружающих. */
  public volatile boolean keepAudio = false;
  /** Запись кусочков — своим потоком с фоновым приоритетом, после того как реплика уже на экране и
   *  звучит: перевод её не ждёт («флоу скорости не должен нас покидать», владелец 01.10). Пишется WAV —
   *  это запись файла без кодека (Clips.EXT, замер results/2026-10-03-clip-codec.md). */
  final ExecutorService clipIo = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignore) {}
    r.run(); }, "clips"));
  /** Фоновая работа «Слов» (перевод слов, дальше — разбор фраз): своим потоком с фоновым приоритетом и
   *  только в затишье живого пути (quietFor). Владелец 03.10: «отбор фраз в словарь не должен тормозить
   *  приложение, а проходить фоном, вне времени активной деятельности — главное». Раньше перевод слов
   *  стоял в одной очереди с живым переводом (worker): открыли «Слова» посреди разговора — и до 200
   *  переводов слов вставали перед репликой собеседника. */
  final ExecutorService learnIo = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignore) {}
    r.run(); }, "learn"));
  /** Сколько живой путь должен молчать, чтобы фоновая работа «Слов» взяла своё. */
  static final long QUIET_MS = 3000;
  /** Когда живой путь (распознавание, перевод реплики) был занят в последний раз — busy("live"). */
  volatile long liveAt = 0;
  /** Живой путь свободен уже ms: не держат FALAR, ничего не звучит, не распознаётся и не переводится, и
   *  слушание ms не слышало речи. */
  boolean quietFor(long ms) {
    if (recording || writingSpeech || busyNow.containsKey("live")) return false;
    return System.currentTimeMillis() - Math.max(liveAt, lastSpeechAt) >= ms;
  }
  /** Дождаться затишья; false — служба останавливается. */
  boolean awaitQuiet(long ms) throws InterruptedException {
    while (running && !quietFor(ms)) Thread.sleep(250);
    return running;
  }
  /** Реплики, сказанные до этого времени, — стендовые (Chats, поле `stand`): их не учат «Слова». */
  volatile long standUntil = 0;
  /** Явный выбор, главнее догадки: TRUE — «stand 1», FALSE — «stand 0» или кнопку нажал человек; null —
   *  решает автоматика (стендовый вход, молчаливый режим, глухой микрофон). Первый прогон
   *  test_audio_device.sh 03.10: «stand 0» не перебивал молчаливый режим, и живая реплика ушла в стенд. */
  volatile Boolean standSet = null;
  /** Сколько метка стенда держится после последней стендовой команды: стенд, бросивший прогон без
   *  «stand 0», не должен навсегда пометить живые разговоры. */
  static final long STAND_MS = 30 * 60_000L;
  /** Стендовые входы: подача записи, текста, файла вместо микрофона, снимка. */
  static final String[] STAND_IN = {"feedwav", "feedasr", "feedtext", "testwav", "segwav", "micfile", "photofile", "soak"};
  /** Последняя реплика в маскированном виде — для пина: ключ и перевод со слотами вместо чисел
   *  и имён, как их ищет lookup. */
  volatile String lastMaskedSrc, lastMaskedDst; volatile List<String[]> lastSlots = new ArrayList<>(); volatile long lastAt = 0;
  /** Метка последней реплики, разобранной локальным проходом: следующий берёт всё, что позже. */
  volatile long lastLocalAt = 0;
  /** До какой реплики (её at) и в каком разговоре облако уже пересмотрело разговор — для «Улучшить».
   *  Отметка нужна отдельно от правок: облако могло прочесть фразу и ничего в ней не менять. */
  volatile long lastCloudAt = 0, lastCloudChat = 0;
  /** Имена из облачных ответов, ещё не разобранные человеком. */
  public final List<String[]> pendingNames = Collections.synchronizedList(new ArrayList<>());
  /** Модели по манифесту, вшитому в APK: проверка при старте, загрузка с Hugging Face, необязательное по кнопке. */
  public ModelStore store; File modelsDir; volatile long lastModelNotif; volatile String lastModelPhase = "";

  @Override public void onCreate() {
    super.onCreate();
    UiLang.init(this);   // уведомление, подсказки и ход загрузки — на языке надписей
    // Сбой — файлом в telemetry/, только с согласием на статистику; уйдёт со следующим пакетом.
    Telemetry.collect = Telemetry.YES.equals(getSharedPreferences("at", MODE_PRIVATE).getString("telemetry", Telemetry.ASK));
    Telemetry.catchCrashes(teleDir(), myName());
    tele.merge(Telemetry.Counters.load(prefOrNull("tele_counters"), System.currentTimeMillis()));
    main.postDelayed(energyEvery, 60_000L);              // расход заряда за слушание — раз в минуту (energyTick)
    NotificationManager nm = getSystemService(NotificationManager.class);
    nm.createNotificationChannel(new NotificationChannel(CH, L.t("Переводчик"), NotificationManager.IMPORTANCE_LOW));
    if (toForeground()) init();
  }
  /** Служба стала видимой (startForeground) — до этого она не грузит ничего. */
  boolean fg = false;
  /** Видимая служба с микрофоном. С targetSdk 34 Android 14+ разрешает её, только пока экран Falar на
   *  виду (или по исключению системы), а с Android 12 и сам запуск видимой службы из фона: иначе
   *  startForeground бросает исключение. Так бывает, когда службу поднимает система — START_STICKY
   *  после падения, ответ установщика после обновления. Слушать из фона она всё равно не смогла бы:
   *  микрофон в фоне глушится с Android 11. Поэтому не падаем, а ждём, пока Falar откроют (onStartCommand). */
  boolean toForeground() {
    Notification n = notif(L.t("Загрузка моделей…"));
    try {
      if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE); else startForeground(NOTIF, n);
      return fg = true;
    } catch (RuntimeException e) {
      Log.w(TAG, "startForeground", e);
      log("⏸ служба из фона не запустилась (" + e.getClass().getSimpleName() + ") — поднимется, когда откроют Falar");
      return false;
    }
  }
  void init() {
    wl = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AT:pipeline"); wl.acquire();
    modelsDir = new File(getExternalFilesDir(null), "models");
    // Каталог модели NPU создаёт само приложение: созданный по adb (владелец shell) оно не может ни читать, ни писать —
    // так модели стенда (bench/npu/npu_app_device.sh) кладутся в каталог приложения без смены прав (RTL их запрещает).
    if (Npu.chip() != null) new File(modelsDir, "npu").mkdirs();
    // Хранилище создаём здесь, а не в фоне: стендовые интенты (models/modelsbase) приходят сразу за onCreate.
    try { store = new ModelStore(modelsDir, readAsset("models_manifest.json"), this::netAllowed, this::onStoreState, this::log); }
    catch (Throwable t) { Log.e(TAG, "manifest", t); status(L.f("Ошибка манифеста моделей: %s", t)); return; }
    store.npuFor(Npu.manifestChip(Npu.chip(), Npu.socModel(), new File(getApplicationInfo().nativeLibraryDir)), Npu.socBase(Npu.socModel()), Npu.htpArch(Npu.socModel()));
    // Модули: выбор человека; до выбора (новая установка) — по умолчанию под этот телефон.
    SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE);
    String saved = sp.getString(PREF_MODULES, null);
    modules = saved != null ? Modules.parse(saved) : Modules.defaults(totalRam());
    if (saved != null) {
      // Новый модуль, включённый по умолчанию (шумоподавление), у обновившегося включается сам —
      // выбор сохраняли, когда его ещё не было (Modules.withNew).
      Set<String> known = sp.contains(PREF_KNOWN) ? Modules.parse(sp.getString(PREF_KNOWN, "")) : null, was = modules;
      modules = Modules.withNew(was, known);
      if (known == null || !modules.equals(was)) sp.edit().putString(PREF_MODULES, Modules.join(modules)).putString(PREF_KNOWN, String.join(",", Modules.CHOICE)).apply();
      for (String m : modules) if (!was.contains(m)) log("🧩 новый модуль включён: " + Modules.title(m) + " — выключить можно в «Модули и файлы»");
    }
    modulesChosen = saved != null; store.modules = storeModules();
    worker.submit(this::boot);
  }
  String readAsset(String name) throws java.io.IOException {
    try (java.io.InputStream in = getAssets().open(name)) {
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[1 << 14]; int n;
      while ((n = in.read(b)) > 0) bo.write(b, 0, n);
      return new String(bo.toByteArray(), "UTF-8");
    }
  }
  /** Старт: сверка того, что лежит, с манифестом. Всё обязательное на месте — грузим движки;
   *  нет — экран первого запуска, загрузка по кнопке, и loadAll() придёт из onStoreState. */
  void boot() {
    try {
      long t = System.nanoTime();
      ModelStore.Plan p = store.check("core");
      long ms = (System.nanoTime() - t) / 1000000;
      log("📦 модели " + store.app + ": обязательных на месте " + p.have + "/" + (p.have + p.need.size())
          + (p.need.isEmpty() ? "" : ", не хватает " + ModelStore.mb(p.bytes) + " МБ") + " · проверка " + ms + " мс"
          + (store.hashedBytes > 0 ? ", прохэшировано " + ModelStore.mb(store.hashedBytes) + " МБ" : ", по кэшу"));
      tsv("models_check", "" + p.have, "" + p.need.size(), "" + p.bytes, "" + ms, "" + store.hashedBytes);
      // Обновились с версии без модулей: обязательное на месте, выбора не было — включаем то, что
      // уже скачано (облако — если есть ключ), экрана выбора не показываем (решение владельца 28.09).
      if (!modulesChosen && p.need.isEmpty()) {
        Set<String> inst = new LinkedHashSet<>();
        for (String m : Modules.CHOICE) if (store.bytes(m) > 0 && store.installed(m)) inst.add(m);
        setModules(Modules.upgraded(inst, new File(modelsDir, "openrouter.json").exists()), "как было до модулей");
        store.summarize();                             // мы на рабочем потоке: состояние ниже — уже с модулями
      }
      // Заменённое уже скачанным и сверенным — убрать до загрузки движков: они возьмут новый путь.
      store.cleanObsolete();
      // С 0.38.0 голос — синтез телефона (SysTts): голоса Piper и данные eSpeak NG (tts_ru, tts_pt, ~150 МБ) не нужны
      long freed = 0;
      for (String d : new String[]{"tts_ru", "tts_pt"}) { freed += rmTree(new File(modelsDir, d)); freed += rmTree(new File(modelsDir, d + ".zip")); freed += rmTree(new File(modelsDir, d + ".zip.part")); }
      if (freed > 0) log("🗑 голоса Piper больше не нужны (озвучка — синтез телефона): удалено " + ModelStore.mb(freed) + " МБ");
      ModelStore.State st = store.state(); Listener l = listener; if (l != null) main.post(() -> l.onModels(st));
      if (st.upgrade > 0) log("📦 можно облегчить перевод: скачать " + ModelStore.mb(st.upgradeBytes) + " МБ — «Система» → «облегчить перевод»; до тех пор работает прежний путь");
      if (st.autoMissing > 0) log("📦 модулям не хватает " + ModelStore.mb(st.autoBytes) + " МБ: " + whatFetch(store.autos()) + " — докачается само по разрешённой сети");
      if (!p.need.isEmpty()) {
        status(L.f("Нужно скачать модели: %d файлов, %s МБ", p.need.size(), ModelStore.mb(p.bytes)));
        notify(L.f("Нужно скачать модели (%s МБ)", ModelStore.mb(p.bytes))); return;
      }
      loadAll();
    } catch (Throwable t) { Log.e(TAG, "boot", t); status(L.f("Ошибка: %s", t)); }
  }
  void loadAll() {
    final File models = modelsDir;
    if (eng != null) return;
    try {
      if (!new File(models, "silero_vad.onnx").exists()) { status(L.f("Нет моделей. Залейте их в\n%s", models.getAbsolutePath()));
        log("❌ моделей не видно в " + models.getAbsolutePath() + " (каталог есть: " + models.isDirectory() + ", читается: " + models.canRead() + ")"); return; }
      Engine.mtVariant = getSharedPreferences("at", MODE_PRIVATE).getString("mt_variant", "");
      Engine.mtBeam = getSharedPreferences("at", MODE_PRIVATE).getBoolean("mt_quality", true) ? Engine.MT_BEAM_QUALITY : 1;
      refineVoice = RefineVoice.parse(getSharedPreferences("at", MODE_PRIVATE).getString("refine_voice", RefineVoice.PT));
      Engine.withTts = mod(Modules.TTS);
      Engine.ttsOpen = lg -> SysTts.open(this, chosenVoices(), chosenSpeeds(), lg::log);
      readSoundPrefs();
      earlyStart();
      npuFirst();                 // первая сборка графа NPU на версии — до моделей, если после них она не уместится
      // Ход загрузки — экрану: этапы «распознавание · перевод · словарь и разговоры · озвучка»,
      // сколько каждый шёл в прошлый раз экран берёт из load_ms (владелец 01.10: «не хватает
      // индикации загрузки моделей, чтобы было понятно, что вот-вот скоро включится»). Озвучка —
      // последней (loadTtsLate): перевод сказанного во время загрузки её не ждёт.
      final int nStages = Engine.withTts ? 4 : 3;
      ttsLoading = Engine.withTts; Engine.ttsLater = true;
      Engine.stage = w -> busy("load", "asr".equals(w) ? L.k("распознавание") : L.k("перевод"), "asr".equals(w) ? 0 : 1, nStages);
      Engine.asrUp = this::asrUp;
      eng = new Engine(models, this::log);
      Engine.stage = null; Engine.asrUp = null;
      final long restFrom = System.nanoTime();
      busy("load", L.k("словарь и разговоры"), 2, nStages);
      pb = new Phrasebook(models, mod(Modules.CORPUS));
      spk = new Speaker(models, mod(Modules.SPEAKER)); words = new WordList(models); cloud = new Cloud(models); ocr = new Ocr(models);
      Object[] old = Voices.retireOld(models);
      if ((int) old[0] >= 0) log("🎤 общие голоса прежних версий удалены: " + old[0] + " — теперь голос запоминается в каждом разговоре фразой кнопкой FALAR"
          + (((String) old[1]).isEmpty() ? "" : " (файл не прочёлся: " + old[1] + ")"));
      // По умолчанию «точнее»: сырой перевод понятен редко, и от облака ждут прежде всего качества.
      cloud.preferQuality = getSharedPreferences("at", MODE_PRIVATE).getBoolean("cloud_quality", true);
      chats = new Chats(getExternalFilesDir(null)); learn = new Learn(chats, models, getExternalFilesDir(null));
      // Рабочая история — из текущего разговора. Раньше после запуска она была пустой, и уточнитель
      // видел только реплики, сказанные после перезапуска, — а процесс теперь завершается через
      // минуту в свёрнутом виде, и каждое возвращение было бы разговором с чистого листа.
      // Восстановленные реплики уже разобраны в прошлый раз: отметку разбора ставим на последнюю.
      rebuildHistory();
      synchronized (history) { if (!history.isEmpty()) { lastLocalAt = history.get(history.size() - 1).at; log("↩ продолжаем разговор: восстановлено реплик " + history.size()); } }
      log("📝 " + words.stats());
      if (pb.pinsWithDigits > 0) log("📌 пинов с числом без маски: " + pb.pinsWithDigits + " — они не срабатывают, перезакрепите их кнопкой «запомнить»");
      if (mod(Modules.CLOUD)) log(cloud.ready ? "☁ «Улучшить» облаком доступно: " + cloud.models.length + " бесплатных моделей"
                                               : "☁ облако включено, но ключа нет (models/openrouter.json) — «Улучшить» только уточнителем");
      if (mod(Modules.SPEAKER)) log(spk.ready ? "🎤 отпечаток голоса готов за " + spk.loadMs + " мс · голосов в разговоре: " + chats.voices.size()
                                              : "🎤 модели отпечатка голоса ещё нет — докачается, до тех пор слушание переводит все голоса");
      android.content.SharedPreferences pr = getSharedPreferences("at", MODE_PRIVATE);
      // Звук без реплики — от разговоров, удалённых мимо приложения (стенд), и от прерванной записи. Уборка
      // читает разговоры — поэтому в затишье, как вся фоновая работа «Слов» (quietFor).
      learnIo.submit(() -> { try { if (!awaitQuiet(QUIET_MS)) return; long[] s = chats.sweepAudio(10 * 60_000L), all = chats.audioSize();
        if (s[0] > 0) log("🎙 убран звук без реплики: " + s[0] + " файлов, " + ModelStore.mb(s[1]) + " МБ");
        if (keepAudio || all[0] > 0) log("🎙 звук собеседников " + (keepAudio ? "хранится" : "не пишется") + " · сейчас " + all[0] + " реплик, " + ModelStore.mb(all[1]) + " МБ");
        zipLater();                                   // WAV, не дожатые до остановки, — в ближайшее затишье
      } catch (Throwable t) { log("🎙 уборка звука: " + t); } });
      restoreContext();
      maybeCheckUpdates();
      // Статистика — через 15 с: команды стенда (--es telemetrybase) успевают прийти раньше, и сеть не мешает
      // загрузке моделей.
      main.postDelayed(() -> maybeSendTelemetry(false), 15000);
      heartbeat(); startWarm(); startSay(); watchNetwork();
      // Слушание могли включить ещё во время загрузки (earlyStart или кнопкой) — тогда оно уже идёт.
      boolean lp = pr.getBoolean("lpt", false), lr = pr.getBoolean("lru", false);
      if (!vadMode) { if (lp || lr) setListen(lp, lr); else { log("🎚 микрофон выключен: включите «Слушать PT» или «Слушать RU»"); status(L.t("Микрофон выключен")); } }
      final long rest = (System.nanoTime() - restFrom) / 1000000;
      loading = false;
      tsv("early", "ready", "" + (System.currentTimeMillis() - bootAt));
      Listener l = listener; if (l != null) main.post(l::onReady);
      // Озвучка — отдельной задачей за всем, что уже стоит в очереди: перевод сказанного во время загрузки
      // идёт раньше её загрузки, а сам голос его ждёт в очереди озвучки (ttsLoading).
      final long askedTts = System.currentTimeMillis();
      worker.submit(() -> loadTtsLate(rest, nStages, askedTts));
    } catch (Throwable t) { Log.e(TAG, "init", t); status(L.f(L.k("Ошибка: %s"), t)); Engine.stage = null; Engine.asrUp = null; loading = false; ttsLoading = false; busy("load", null, 0, 0); }
  }
  /** Распознавание на NPU (Npu, NpuAsr; «Экспериментальное», владелец 09.11: по умолчанию включено, где возможно).
   *  Владелец 10.11: «если не работает — чтобы процесс шёл на процессоре; если падает — иметь причину; при каждом
   *  выпуске как минимум раз выбирать». Поэтому:
   *  - NPU — в своём процессе (NpuService, NpuClient): падение дополнения (код на C++) убивает только его, приложение
   *    распознаёт процессором дальше; сторож останавливает этот процесс, когда свободной памяти мало;
   *  - на каждой версии Falar и прошивке (npuId) — заново: граф собирается заново (сохранённый — от прежней модели и
   *    рантайма), первые фразы сверяются с процессором (NpuCheck: «две из трёх»), и только потом NPU распознаёт сам;
   *  - отказ — с причиной (стадия и текст: ошибка ORT, сигнал и кадры падения, память) — в журнал и, по согласию, в
   *    статистику; до новой версии или прошивки не пробуется (npu_fail), но включение переключателя пробует снова;
   *  - память закончилась посреди работы (система или сторож закрыли NPU) — не отказ: снова при следующем запуске.
   *  Своим потоком после загрузки всего остального: граф при первом запуске собирается десятки секунд, очередь фраз его
   *  не ждёт. Собранный граф — в no_backup: не уезжает ни в облачную копию, ни на другой телефон. */
  /** Первая сборка графа QNN: на её пике процесс занимает 2,65–3,13 ГБ (AI Hub 09.11, модель приложения
   *  parakeet-encoder-npu.onnx через ONNX Runtime с QNN: S26 2,65 · S24 2,72 · 7 Gen 4 2,72 · A73 3,12), хотя после
   *  сборки прирост — лишь 0,1–0,7 ГБ (прежний порог 2 ГБ считался от прироста). Сторож смотрит на пик: на A73 в RTL
   *  при 3,7 ГБ свободных на миг оставалось 0,77. Поэтому — пик 3,1 и сторожевые 0,8: только при 4 ГБ свободных, иначе —
   *  через 10 минут или до загрузки моделей при следующем запуске (npuFirst). Из сохранённого графа — 0,4–1,3 с. */
  static final long NPU_FIRST_BUILD_FREE = 4_000_000_000L;
  /** MediaTek: первая сборка графа NeuroPilot частями — минус 1,7 ГБ свободной памяти (POCO X7 Pro 10.11; одной частью
   *  телефон уходил в перезагрузку по нехватке памяти) — поэтому только при 3 ГБ свободных. */
  static final long NPU_FIRST_BUILD_FREE_MTK = 3_000_000_000L;
  /** Сторож процесса NPU: свободной памяти меньше — остановить (на стенде POCO и Redmi 10.11 так вовремя останавливалась
   *  сборка, телефон цел); подъём графа дольше NPU_BUILD_MAX_MS — тоже (QNN на 7 Gen 4 — 102 с, NeuroPilot на POCO — 43 с). */
  static final long NPU_GUARD_FREE = 800L << 20, NPU_BUILD_MAX_MS = 5 * 60_000L;
  /** Пробный прогон дольше — граф ушёл на процессор (A52s 09.11: QNN без htp_arch — 2,35 с), NPU не включать. NPU —
   *  14–90 мс на окно (AI Hub, 8 телефонов), MediaTek ~150 мс (POCO 10.11). */
  static final long NPU_PROBE_MAX_MS = 600;
  volatile long npuFree = Npu.mediatek() ? NPU_FIRST_BUILD_FREE_MTK : NPU_FIRST_BUILD_FREE;
  /** Сколько фраз распознал NPU — в журнал первые три и каждая двадцатая: видно, что фразы идут через NPU и за сколько. */
  int npuPhrases;
  /** Сверка первых фраз этой версии (npuShadow): тексты процессора и NPU; npuCheckIo — NPU в фоне, фраза не ждёт. */
  volatile NpuCheck npuCheck;
  final ExecutorService npuCheckIo = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "npu-check"); t.setPriority(Thread.MIN_PRIORITY); return t; });

  void startNpu() {
    final Engine e = eng; if (e == null || e.npu != null || e.npuShadow != null || "готовится".equals(e.npuState)) return;
    final File lib = new File(getApplicationInfo().nativeLibraryDir);
    final Npu.Chip chip = Npu.chip();
    String why = Npu.unavailable(chip, lib, modelsDir);
    final SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE);
    e.npuOn = sp.getBoolean(Npu.PREF, true);
    if (why != null) { e.npuState = why; return; }
    if (!e.npuOn) { e.npuState = L.k("выключено"); return; }
    final String id = npuId();
    String failed = npuFailWhy(sp, id);
    if (failed != null) {
      e.npuState = L.k("не справляется с моделью");
      log("⚡ NPU на этой версии и прошивке уже отказал (" + failed + ") — распознаёт процессор; снова попробую после обновления");
      return;
    }
    // Подъём графа начался и не кончился вместе со всем приложением: Falar закрыли или телефон перезагрузился (так было
    // на POCO 09.11, когда граф не влез в память). Раз — могли просто закрыть: ещё попытка; дважды — отказ.
    String tried = sp.getString("npu_try", "");
    int tries = tried.startsWith(id + "|") ? Integer.parseInt(tried.substring(id.length() + 1)) : 0;
    if (tries >= 2) { npuFailed(id, "start", "подъём графа дважды оборвался вместе с приложением (закрытие Falar или перезагрузка телефона)"); return; }
    if (tries == 1) log("⚡ NPU: прошлый подъём графа оборвался вместе с приложением — пробую ещё раз");
    // Готовый граф своего чипа (Npu.prebuilt, собран AI Hub) — на телефоне ничего не собирается: ни памяти на сборку,
    // ни сохранённого графа не нужно (ctx = null), только загрузка ~0,6 ГБ. Сверка с процессором — та же, на каждой версии.
    final boolean pre = Npu.prebuiltReady(chip, modelsDir);
    final File saved = npuCtx(chip);
    // Граф — под эту версию и прошивку: сохранённый от прежней загрузился бы и молча считал бы прежней моделью.
    if (!id.equals(sp.getString("npu_ctx", ""))) { NpuAsr.deleteCtx(saved); sp.edit().remove("npu_ctx").remove("npu_ok").apply(); }
    final File ctx = pre ? null : saved;
    if (!pre && !ctx.exists()) {
      android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
      ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(mi);
      if (mi.availMem < npuFree) {
        e.npuState = L.k("ждёт свободной памяти");
        log("⚡ NPU: для первой сборки графа нужно " + (npuFree / 1_000_000) + " МБ свободной памяти, сейчас " + (mi.availMem >> 20) + " МБ — попробую через 10 минут");
        main.postDelayed(this::startNpu, 10 * 60_000L);
        return;
      }
    }
    e.npuState = L.k("готовится");
    final boolean checked = id.equals(sp.getString("npu_ok", ""));
    log((pre ? "⚡ NPU: поднимаю готовый граф " + (Npu.model(chip, modelsDir).equals(Npu.prebuilt(Npu.socModel()))
            ? "чипа " + Npu.socModel() : "поколения v" + Npu.htpArch(Npu.socModel()) + " (запасной, своего у " + Npu.socModel() + " нет)")
            : ctx.exists() ? "⚡ NPU: поднимаю сохранённый граф"
            : "⚡ NPU: собираю граф (первый раз на этой версии — до двух минут), пока распознаёт процессор")
        + " · " + (Npu.verified(chip, Npu.socModel()) ? "чип проверен" : "чип не проверен — пробую в отдельном процессе"));
    sp.edit().putString("npu_try", id + "|" + (tries + 1)).commit();   // commit: запись до возможного падения телефона
    Thread t = new Thread(() -> npuUp(e, chip, lib, ctx, id, checked), "npu");
    t.setPriority(Thread.MIN_PRIORITY); t.start();
  }

  /** Сохранённый граф NPU этого чипа (в no_backup: в облачную копию не идёт, после переустановки собирается заново). */
  File npuCtx(Npu.Chip chip) {
    return new File(getNoBackupFilesDir(), chip == Npu.Chip.MEDIATEK ? "npu/encoder-mtk-ctx.onnx" : "npu/encoder-ctx.onnx");
  }

  /** Сколько памяти займут движки (распознавание и перевод): размер их файлов и ~250 МБ на остальное (экран, Java,
   *  VAD, словари). POCO X7 Pro, 10.11: файлы 1,4 ГБ, Falar с ними — 1,6 ГБ. */
  long engineBytes() { return dirBytes(new File(modelsDir, "asr_multi")) + dirBytes(new File(modelsDir, "mt")) + (250L << 20); }
  static long dirBytes(File d) {
    long s = 0; File[] fs = d.listFiles();
    if (fs != null) for (File f : fs) s += f.isDirectory() ? dirBytes(f) : f.length();
    return s;
  }

  /** Первая сборка графа NPU на этой версии — до загрузки моделей (владелец 10.11: «1 вариант … и сообщить
   *  пользователю, что это займёт время»). Сборке нужно ещё 1,7–2,2 ГБ сверх занятого (A16W8, POCO X7 Pro), а Falar с
   *  моделями занимает 1,6 ГБ: на телефоне с 8 ГБ после загрузки она не помещается (сторож останавливал её на 774 МБ
   *  свободных), до загрузки — помещается. Поэтому, если после моделей памяти не хватит, граф собирается сейчас — в
   *  процессе NPU, который потом закрывается (память сборки — модель, компилятор — уходит вся), а после моделей NPU
   *  поднимается уже из сохранённого графа (2 с, мало памяти; startNpu). Раз на версию и прошивку. Человеку — этап
   *  загрузки «граф NPU» со своей подписью и временем (Screen.npuCaption) и строка состояния. Слушание уже идёт
   *  (earlyStart): сказанное копится и переводится после загрузки. Где памяти хватает и после моделей, — как раньше:
   *  граф собирается после загрузки, пока распознаёт процессор, без ожидания. */
  void npuFirst() {
    final Npu.Chip chip = Npu.chip();
    final File lib = new File(getApplicationInfo().nativeLibraryDir);
    if (Npu.unavailable(chip, lib, modelsDir) != null) return;
    final SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE);
    if (!sp.getBoolean(Npu.PREF, true)) return;
    final String id = npuId();
    if (npuFailWhy(sp, id) != null) return;                        // отказ на этой версии — скажет startNpu
    String tried = sp.getString("npu_try", "");
    int tries = tried.startsWith(id + "|") ? Integer.parseInt(tried.substring(id.length() + 1)) : 0;
    if (tries >= 2) return;                                         // дважды оборвался — отказ запишет startNpu
    if (Npu.prebuiltReady(chip, modelsDir)) return;                // готовый граф своего чипа — собирать нечего
    final File ctx = npuCtx(chip);
    if (!id.equals(sp.getString("npu_ctx", ""))) { NpuAsr.deleteCtx(ctx); sp.edit().remove("npu_ctx").remove("npu_ok").apply(); }
    if (ctx.exists()) return;
    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
    ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(mi);
    final long eb = engineBytes();
    if (mi.availMem - eb >= npuFree) return;                       // уместится и после моделей
    if (mi.availMem < npuFree) {
      log("⚡ NPU: для первой сборки графа нужно " + (npuFree / 1_000_000) + " МБ свободной памяти, сейчас " + (mi.availMem >> 20)
          + " МБ — и это до загрузки моделей; распознаёт процессор, соберу при следующем запуске");
      return;
    }
    if (tries == 1) log("⚡ NPU: прошлый подъём графа оборвался вместе с приложением — пробую ещё раз");
    log("⚡ NPU: первый запуск этой версии — собираю граф до загрузки моделей: после них он не уместится (свободно "
        + (mi.availMem >> 20) + " МБ, моделям нужно ≈ " + (eb >> 20) + " МБ, сборке — " + (npuFree / 1_000_000) + ")");
    String wait = L.t("Первый запуск этой версии: готовлю распознавание на NPU — до двух минут, один раз");
    status(wait); notify(wait);
    busy("load", Screen.NPU_STAGE, 0, 1);
    sp.edit().putString("npu_try", id + "|" + (tries + 1)).commit();   // commit: запись до возможного падения телефона
    long t0 = System.nanoTime();
    NpuClient c = null;
    try {
      c = NpuClient.connect(this, 30_000, this::npuEnded);
      c.guard(NPU_GUARD_FREE, NPU_BUILD_MAX_MS);
      java.util.Map<String, String> opts = chip == Npu.Chip.MEDIATEK ? Npu.neuronOptions(lib) : Npu.qnnOptions(lib);
      long ms = c.start(chip == Npu.Chip.MEDIATEK ? "neuron" : "qnn", new File(modelsDir, "asr_multi"), new File(modelsDir, "npu"),
          new File(Npu.model(chip, modelsDir)).getName(), ctx, lib, opts);
      long all = (System.nanoTime() - t0) / 1_000_000;
      if (!ctx.exists()) { c.report("граф собран, но не сохранился (" + ctx.getName() + ") — после загрузки моделей его не собрать", false); return; }
      sp.edit().remove("npu_try").remove("npu_mem").putString("npu_ctx", id).putLong("npu_build_ms", all).apply();
      log("⚡ NPU: граф собран за " + all + " мс (" + c.how + ", сборка " + ms + " мс, свободно не меньше "
          + (c.minFree == Long.MAX_VALUE ? "?" : (c.minFree >> 20) + " МБ") + ") — процесс сборки закрываю, загружаю модели; NPU поднимется из сохранённого графа");
    } catch (NpuClient.Remote x) {
      if (c != null) c.report(x.getMessage(), false); else npuFailed(id, "start", x.getMessage());
    } catch (Throwable x) {
      if (c == null) npuFailed(id, "start", NpuWire.why(x));       // процесс NPU не поднялся вовсе
      else if (!c.closed()) {                                       // закрыт — уже сообщено: смерть или сторож
        if (x instanceof android.os.DeadObjectException) { NpuClient.Exit ex = c.exit(); c.report(ex.why, ex.memory); }
        else c.report(NpuWire.why(x), false);
      }
    } finally {
      if (c != null) c.close();
      busy("load", null, 0, 0);
    }
  }

  /** Поднять NPU в его процессе: связь, сторож, граф, пробный прогон; потом — сверка (не проверен) или сразу в работу. */
  void npuUp(Engine e, Npu.Chip chip, File lib, File ctx, String id, boolean checked) {
    long t0 = System.nanoTime();
    NpuClient c = null;
    try {
      c = NpuClient.connect(this, 30_000, this::npuEnded);
      c.guard(NPU_GUARD_FREE, NPU_BUILD_MAX_MS);
      java.util.Map<String, String> opts = chip == Npu.Chip.MEDIATEK ? Npu.neuronOptions(lib) : Npu.qnnOptions(lib);
      long ms = c.start(chip == Npu.Chip.MEDIATEK ? "neuron" : "qnn", new File(modelsDir, "asr_multi"), new File(modelsDir, "npu"),
          new File(Npu.model(chip, modelsDir)).getName(), ctx, lib, opts);
      long probe = c.probe();
      if (probe > NPU_PROBE_MAX_MS) {
        c.report("пробный прогон " + probe + " мс — граф не на NPU (" + opts.getOrDefault("htp_arch", chip == Npu.Chip.MEDIATEK ? "NeuroPilot" : "поколение HTP не задано") + ")", false);
        return;
      }
      getSharedPreferences("at", MODE_PRIVATE).edit().remove("npu_try").remove("npu_mem").putString("npu_ctx", id).apply();
      String took = (System.nanoTime() - t0) / 1_000_000 + " мс (" + c.how + ", граф " + ms + " мс, пробный прогон " + probe + " мс, свободно не меньше "
          + (c.minFree == Long.MAX_VALUE ? "?" : (c.minFree >> 20) + " МБ") + ")";
      if (checked) {
        c.stage = "run"; e.npu = c; e.npuState = c.how;
        log("⚡ NPU готов за " + took + "; на этой версии уже проверен");
      } else {
        c.stage = "check"; npuCheck = new NpuCheck(); e.npuShadow = c; e.npuState = L.k("проверяется");
        log("⚡ NPU поднят за " + took + " — первые фразы распознаю и процессором, и NPU и сверяю");
      }
    } catch (NpuClient.Remote x) {
      if (c != null) c.report(x.getMessage(), false); else npuFailed(id, "start", x.getMessage());
    } catch (Throwable x) {
      if (c == null) { npuFailed(id, "start", NpuWire.why(x)); return; }   // процесс NPU не поднялся вовсе
      if (c.closed()) return;                                               // уже сообщено: смерть или сторож
      if (x instanceof android.os.DeadObjectException) { NpuClient.Exit ex = c.exit(); c.report(ex.why, ex.memory); }
      else c.report(NpuWire.why(x), false);
    }
  }

  /** Конец работы NPU (NpuClient.Listener): кто бы ни сообщил — фразы дальше распознаёт процессор. */
  void npuEnded(NpuClient c, String stage, String why, boolean memory) {
    Engine e = eng;
    if (e != null) { if (e.npu == c) e.npu = null; if (e.npuShadow == c) { e.npuShadow = null; npuCheck = null; } }
    final SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE);
    final String id = npuId();
    if (memory) {
      if ("start".equals(stage)) {                       // граф не уместился: могла быть неудачная минута — ещё раз
        String m = sp.getString("npu_mem", "");
        int n = m.startsWith(id + "|") ? Integer.parseInt(m.substring(id.length() + 1)) + 1 : 1;
        if (n >= 2) { sp.edit().remove("npu_mem").apply(); npuFailed(id, stage, why + " — второй раз на этой версии"); return; }
        sp.edit().remove("npu_try").putString("npu_mem", id + "|" + n).apply();
        if (e != null) e.npuState = L.k("остановлен: мало памяти");
        log("⚡ NPU: граф не уместился — " + why + ". Распознаёт процессор; попробую при следующем запуске (второй раз — отказ до новой версии)");
        teleNpu(stage, why);
        return;
      }
      sp.edit().remove("npu_try").apply();               // посреди работы освобождали память — NPU не виноват
      if (e != null) e.npuState = L.k("остановлен: мало памяти");
      log("⚡ NPU остановлен: " + why + " — дальше распознаёт процессор; снова попробую при следующем запуске");
      teleNpu(stage, why);
      return;
    }
    npuFailed(id, stage, why);
  }

  /** Отказ NPU на этой версии и прошивке: запомнить с причиной, сказать в журнал и, по согласию, разработчику. */
  void npuFailed(String id, String stage, String why) {
    Engine e = eng;
    try {
      getSharedPreferences("at", MODE_PRIVATE).edit().remove("npu_try").putString("npu_fail", new JSONObject().put("id", id)
          .put("stage", stage).put("why", why).put("at", System.currentTimeMillis()).toString()).apply();
    } catch (JSONException ignore) { }
    if (e != null) e.npuState = L.k("не справляется с моделью");
    log("⚡ NPU отказал — " + npuStage(stage) + ": " + why + ". Распознаёт процессор; снова попробую в следующей версии Falar или после обновления прошивки");
    teleNpu(stage, why);
  }

  static String npuStage(String s) {
    switch (s) {
      case "start": return "подъём графа";
      case "probe": return "пробный прогон";
      case "check": return "сверка с процессором";
      case "run": return "распознавание фразы";
      default: return s;
    }
  }

  /** Причина — разработчику со статистикой (по согласию): записью сбоя вида «npu»; текстов разговора в ней нет —
   *  только стадия и текст ошибки ORT, сигнал и кадры падения, память. Телефон и чип — в пакете (teleDevice). */
  void teleNpu(String stage, String why) {
    if (!Telemetry.collect || standNow()) return;
    try {
      File d = teleDir(); d.mkdirs();
      long now = System.currentTimeMillis();
      JSONObject o = new JSONObject().put("at", now / 1000).put("kind", "npu").put("what", Telemetry.cut(why, 300)).put("where", stage)
          .put("v", myName()).put("state", Telemetry.onScreen ? Telemetry.SCREEN : Telemetry.BACKGROUND);
      try (java.io.OutputStream out = new java.io.FileOutputStream(new File(d, "crash-" + now + ".json"))) { out.write(o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    } catch (Throwable ignore) { }
  }

  /** Расход заряда за слушание для статистики (Telemetry.Energy; владелец 10.11: «NPU эффективнее — собирать, сколько
   *  мы расходуем заряда активно»): раз в минуту, пока служба жива, и при смене состояния — счётчик заряда
   *  (BatteryManager, мкА·ч), на батарее ли, где распознаётся: NPU, процессор или не в счёте (не слушает, стенд, сверка
   *  NPU — работают оба). Нагрев — температура батареи и уровень PowerManager. Только с согласием на статистику. */
  final Telemetry.Energy energy = new Telemetry.Energy();
  final Runnable energyEvery = new Runnable() {
    @Override public void run() { energyTick(); if (running) main.postDelayed(this, 60_000L); }
  };
  void energyTick() {
    if (!Telemetry.collect) return;
    try {
      BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
      long uah = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
      boolean onBattery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_DISCHARGING;
      Engine e = eng;
      int where = !capturing || e == null || standNow() || e.npuShadow != null ? Telemetry.Energy.NONE
          : e.npuServing() ? Telemetry.Energy.NPU : Telemetry.Energy.CPU;
      energy.sample(tele, System.currentTimeMillis(), uah, onBattery, where);
      if (where != Telemetry.Energy.NONE) {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int t10 = b == null ? Integer.MIN_VALUE : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        int th = Build.VERSION.SDK_INT >= 29 ? ((PowerManager) getSystemService(POWER_SERVICE)).getCurrentThermalStatus() : -1;
        tele.heat(t10, th);
      }
    } catch (Throwable ignore) { }
  }

  /** Отказ NPU случился без согласия на статистику, а согласие дали потом — в окне «NPU не заработал»
   *  (MainActivity.maybeAskNpuData): записать его причину сейчас, ради неё и просили (teleNpu при отказе её не писал). */
  void teleNpuLast() {
    try {
      JSONObject o = new JSONObject(getSharedPreferences("at", MODE_PRIVATE).getString("npu_fail", ""));
      if (npuId().equals(o.optString("id"))) teleNpu(o.optString("stage"), o.optString("why"));
    } catch (JSONException ignore) { }
  }

  /** Причина отказа NPU на этой версии и прошивке (npu_fail), или null — не отказывал. Запись прежнего вида — сам id. */
  static String npuFailWhy(SharedPreferences sp, String id) {
    String r = sp.getString("npu_fail", "");
    if (r.isEmpty()) return null;
    if (r.equals(id)) return "причина не записана";
    try { JSONObject o = new JSONObject(r); return id.equals(o.optString("id")) ? npuStage(o.optString("stage")) + ": " + o.optString("why") : null; }
    catch (JSONException e) { return null; }
  }

  /** Сверка фразы, пока NPU не проверен: NPU распознаёт её в фоне (процессор уже распознал), тексты — в NpuCheck. */
  void npuShadowRun(final NpuClient c, final float[] fed, final String cpu) {
    final NpuCheck k = npuCheck;
    if (k == null || c.closed()) return;
    npuCheckIo.submit(() -> {
      Engine e = eng;
      if (c.closed() || e == null || e.npuShadow != c) return;
      NpuAsr.Result r;
      try { r = c.run(fed); }
      catch (NpuClient.Remote x) { c.report("сверка: " + x.getMessage(), false); return; }
      catch (android.os.DeadObjectException x) { return; }               // процесс умер — причину сообщит его смерть
      catch (Throwable x) { c.report("сверка: " + NpuWire.why(x), false); return; }
      NpuCheck.Verdict v = k.add(cpu, r == null ? null : r.text);
      if (v == NpuCheck.Verdict.OK) {
        if (e.npuShadow != c) return;
        c.stage = "run"; e.npu = c; e.npuShadow = null; npuCheck = null; e.npuState = c.how;
        getSharedPreferences("at", MODE_PRIVATE).edit().putString("npu_ok", npuId()).apply();
        log("⚡ NPU проверен: " + k.summary() + " — дальше фразы распознаёт он");
        energyTick();
      } else if (v == NpuCheck.Verdict.FAIL) {
        c.report("результат не совпал с процессором: " + k.summary(), false);
      }
    });
  }
  /** Прошивка и версия Falar: NPU, отказавший на них (npu_fail), до обновления одного или другого не пробуется. */
  String npuId() { return android.os.Build.FINGERPRINT + "/" + myCode(); }
  /** Модели NPU (модуль npu, 0,6 ГБ) нужны: на этом чипе в этой сборке NPU возможен (ModelStore.npuFor оставил их в
   *  списке), переключатель «Распознавание на NPU» включён и NPU здесь не отказывал. Тогда они докачиваются в фоне, как
   *  файлы включённых модулей (ModelStore.autos, по разрешённой сети), и NPU поднимается сам (reloadOptional). */
  boolean npuWanted() {
    if (store == null || store.bytes(Modules.NPU) == 0) return false;
    SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE);
    return sp.getBoolean(Npu.PREF, true) && npuFailWhy(sp, npuId()) == null;
  }
  /** Модули для хранилища: выбранные человеком и модели NPU, если нужны (npuWanted). */
  Set<String> storeModules() {
    Set<String> s = new LinkedHashSet<>(modules);
    if (npuWanted()) s.add(Modules.NPU);
    return s;
  }
  /** Переключатель «Распознавание на NPU». */
  public void setNpu(boolean on) {
    SharedPreferences np = getSharedPreferences("at", MODE_PRIVATE);
    SharedPreferences.Editor ned = np.edit().putBoolean(Npu.PREF, on);
    // включили сами — пробовать снова и после отказа: падение NPU приложению теперь не страшно (свой процесс)
    if (on && npuFailWhy(np, npuId()) != null) { ned.remove("npu_fail").remove("npu_try"); log("⚡ NPU включён вручную — пробую снова на этой версии"); }
    ned.apply();
    if (store != null) {                               // модели NPU: включили — докачать (раз за включение), выключили — не качать
      store.modules = storeModules();
      if (on) autoFetchTried = false;
      worker.submit(() -> { store.summarize(); if (on && eng != null) maybeAutoFetch(); });
    }
    Engine e = eng; if (e == null) return;
    e.npuOn = on; log("⚡ NPU " + (on ? "включён" : "выключен") + (e.npu == null ? "" : " · фраз на NPU " + e.npuCalls));
    if (!on) {                                         // выключили — процесс NPU закрыть: его память (граф, веса) — сразу
      NpuClient c = e.npu != null ? e.npu : e.npuShadow;
      e.npu = null; e.npuShadow = null; npuCheck = null;
      if (c != null) { c.close(); e.npuState = L.k("выключено"); }
    }
    if (on && e.npu == null && e.npuShadow == null && !"готовится".equals(e.npuState)) startNpu();
    energyTick();
  }
  /** Озвучка — после остального и после сказанного: фразы в очереди перевода (они встают за этой задачей —
   *  она уходит в конец очереди за ними), фраза, которую ещё говорят, и не нарезанный звук идут вперёд. Иначе
   *  фраза, законченная сразу после загрузки перевода, ждала бы голоса 2,8 с (прогон 03.10: перевод на 11,2 с при
   *  фразе до 6,9 с). Ждёт не дольше 10 с: при непрерывной речи голоса всё же поднимутся. Дальше — как было в
   *  конце загрузки: строка модулей (по ней стенд узнаёт, что всё поднялось), «Готово», ход загрузки. */
  void loadTtsLate(long restMs, int nStages, long since) {
    boolean said = earlyPending.get() > 0 || phraseJobs.get() > 0 || slicer.inSpeech || capQ.size() > 32;
    if (said && System.currentTimeMillis() - since < 10_000) {
      try { Thread.sleep(50); } catch (InterruptedException e) { return; }
      worker.submit(() -> loadTtsLate(restMs, nStages, since)); return;
    }
    if (System.currentTimeMillis() - since > 100) tsv("early", "tts_after", "" + (System.currentTimeMillis() - since));
    try {
      if (mod(Modules.TTS)) {
        busy("load", L.k("озвучка"), nStages - 1, nStages); eng.loadTts(); voiceTag();
        for (String lg : SysTts.LANGS) if (!eng.hasVoice(lg)) noVoice(lg);      // скажем сразу, а не на первой реплике
        Listener l0 = listener; if (l0 != null) main.post(l0::onModules);
      }
      else log("TTS не загружается: модуль «Озвучка» выключен");
    } catch (Throwable t) { Log.e(TAG, "tts", t); log("TTS: " + t); }
    finally { ttsLoading = false; }
    log("🧩 модули: " + modulesLine());
    status(L.f("Готово. ASR %d · MT %d · TTS %d мс · %s", eng.loadAsrMs, eng.loadMtMs, eng.loadTtsMs, pb.stats()));
    // Сколько шёл каждый этап — для хода загрузки в следующий раз: распознавание, перевод, озвучка, остальное.
    getSharedPreferences("at", MODE_PRIVATE).edit().putString("load_ms", eng.loadAsrMs + "," + eng.loadMtMs + "," + eng.loadTtsMs + "," + restMs).apply();
    busy("load", null, 0, 0);
    notify(L.f("Готов. %s", pb.stats()));
    startNpu();
    maybeAutoUpgrade("");
  }
  /** Настройки звука — до микрофона: слушание открывается раньше моделей, и нарезка того, что сказали во
   *  время загрузки, должна идти с тем же усилением и порогом, что всегда. */
  void readSoundPrefs() {
    android.content.SharedPreferences pr = getSharedPreferences("at", MODE_PRIVATE);
    micGainDb = pr.getFloat("micgain", 0); outGainDb = pr.getFloat("gain", 0); micAuto = pr.getBoolean("micauto", true);
    autoDb = clampAuto(pr.getFloat("micautodb", 0));
    log("🎚 чувствительность: " + (micAuto ? String.format(Locale.ROOT, "авто, сейчас %+.1f дБ", autoDb) : "вручную, " + micGainDb + " дБ"));
    micSource = pr.getString("micsrc", "builtin");
    dualMode = pr.getString("dualmic", "auto");
    holdMs = pr.getInt("hold", 1500);
    bargeOn = pr.getBoolean("barge", true); bargeOffMs = pr.getFloat("barge_off", Float.NaN);
    voiceWhat = Math.max(0, Math.min(3, pr.getInt("voicewhat", VoiceOut.AUTO)));
    refineEvery = pr.getInt("refine_every", 3); cloudEvery = pr.getInt("cloud_every", 0);
    readGuard = pr.getInt("read_guard", 1);
    keepAudio = pr.getBoolean("keep_audio", false);
  }

  // ---- пока грузятся модели -------------------------------------------------------------------------
  /** До моделей: экрану — «можно говорить», недоразобранное прошлого запуска — в очередь, микрофон — если
   *  «Слушать» был включён (владелец 03.10). Звук только копится: загрузке это не мешает — нарезки и
   *  распознавания до engAsr нет. */
  void earlyStart() {
    bootAt = System.currentTimeMillis();
    android.content.SharedPreferences pr = getSharedPreferences("at", MODE_PRIVATE);
    earlyListen = pr.getBoolean("early_listen", true); earlyAsrWait = "wait".equals(pr.getString("early_asr", "now"));
    if (!earlyListen) { log("👂 стенд: во время загрузки не слушаю (--es earlylisten 0)"); return; }
    loading = true;
    boolean lp = pr.getBoolean("lpt", false), lr = pr.getBoolean("lru", false);
    try {
      // Рядом с разговорами и их звуком (files/inbox): в облачную копию не уходит, как и они (backup_rules).
      Inbox in = new Inbox(new File(getExternalFilesDir(null), "inbox"));
      int[] stale = {0}; List<Inbox.Item> left = in.leftovers(System.currentTimeMillis(), stale);
      inbox = in;
      if (stale[0] > 0) log("📥 недоразобранное прошлого запуска старше 10 мин — удалено без перевода: " + stale[0]);
      int nRaw = 0, nSeg = 0, nText = 0;
      for (Inbox.Item it : left) {
        if (it.kind.equals("raw")) {
          if (!(lp || lr)) continue;                      // нарезки не будет — dropRaw ниже
          float[] x = Inbox.readPcm(it.f);
          synchronized (capLock) { for (int o = 0; o + 512 <= x.length; o += 512) capQ.offer(Arrays.copyOfRange(x, o, o + 512)); rawPending = true;
            // хвост тишины: поток оборвался посреди фразы или сразу за ней — без паузы нарезка её не закроет
            for (int k = 0; k < (slicer.hangMs + 300) / FRAME_MS; k++) capQ.offer(new float[512]); }
          nRaw++;
        } else if (it.kind.equals("text")) {
          final String t = Inbox.readText(it.f); final File f = it.f; nText++;
          submitPhrase(() -> { try { processText("pt2ru", t, true, false, 0, 0, "набрано"); } finally { f.delete(); } });
        } else {
          final float[] x = Inbox.readPcm(it.f); final String d = it.dir; final boolean ptt = it.kind.equals("ptt"); nSeg++;
          submitHeard(d, x, it.f, h -> { segDb = db(rms(x, x.length)); segNoiseDb = Double.NaN; segAt = 0; segPos = 0;
            if (ptt) process(d, x, 16000, true, voicesOn() ? new Who(spkExec.submit(() -> spk.embed(x, 16000)), false) : null, h);
            else route(x, h, fixedDir, autoLang && fixedDir == null); });
        }
      }
      if (!(lp || lr)) in.dropRaw();
      if (nRaw + nSeg + nText > 0) log("📥 от прошлого запуска осталось несказанное: потоков " + nRaw + ", фраз " + nSeg + ", набранных " + nText + " — переведу, как загружусь");
    } catch (Throwable t) { log("📥 недоразобранное: " + t); }
    if ((lp || lr) && !vadMode) setListen(lp, lr);
    Listener l = listener; if (l != null) main.post(l::onEarly);   // после setListen: экран берёт из него, что слушаем
  }
  /** Распознавание поднялось (Engine.asrUp, ещё внутри загрузки): нарезка начинает с накопленного. Поток
   *  микрофона до этой минуты — на диске (Inbox raw); граница RAW_END в очереди: нарезка, дойдя до неё,
   *  дочитала поток, и его файлы больше не нужны. */
  void asrUp(Engine e) {
    synchronized (capLock) {
      engAsr = e;
      Inbox in = inbox;
      if (in != null && (rawPending || in.rawOpen())) { in.closeRaw(); capQ.offer(RAW_END); rawPending = false; }
    }
    tsv("early", "asr", "" + (System.currentTimeMillis() - bootAt), "" + capQ.size());
    if (loading && capQ.size() > 0) log(String.format(Locale.ROOT, "👂 распознавание поднялось: в очереди %.1f с звука — режу и распознаю, пока грузится перевод", capQ.size() * 0.032));
  }
  /** Распознанное заранее (early): process берёт его вместо распознавания. */
  static final class Recog {
    final Engine.Asr ar; final int[] cuts; final long ms;
    Recog(Engine.Asr ar, int[] cuts, long ms) { this.ar = ar; this.cuts = cuts; this.ms = ms; }
  }
  /** Строка журнала о сомнительных словах реплики: слова с уверенностью и сколько из них нашлось в тексте реплики
   *  (текст после распознавания правят — числа, свои слова). null — сомнительных нет. */
  static String doubtLine(List<WordConf.Word> words, int[] doubt) {
    StringBuilder b = new StringBuilder(); int n = 0;
    for (WordConf.Word w : words) {
      if (w.conf >= WordConf.DOUBT) continue;
      b.append(n++ == 0 ? "" : " · ").append('«').append(w.text).append("» ").append(String.format(Locale.ROOT, "%.2f", w.conf));
    }
    if (n == 0) return null;
    return "🔎 распознаватель не уверен (< " + WordConf.DOUBT + "): " + b + (doubt.length / 2 < n ? " · в тексте отмечено " + doubt.length / 2 + " из " + n : "");
  }
  /** Распознать фразу. Тишина перед речью: модель обучена на высказываниях с паузой в начале, и резкий старт
   *  с нулевой отметки сбивает ей первые токены («A que» → «RKA4JL»). В микрофонном пути это закрывает подпор
   *  начала, а при подаче файлом взять тишину неоткуда — дорисовываем. Где реплика делится на предложения —
   *  по времени токенов (Clips.cuts): по ним «Слова» играют живой звук одного предложения; метки — от
   *  начала подставленной тишины. Распознавание — по одному: early и worker могут сойтись на стыке загрузки. */
  Recog recog(String dir, float[] samples, int sr, Engine en) {
    float[] use = asrFor(samples), fed = use;           // два микрофона: выровненная сумма той же длины (dualAsr)
    if (padMs > 0) { int pad = padMs * sr / 1000; fed = new float[pad + use.length];
      System.arraycopy(use, 0, fed, pad, use.length); }
    long t0 = System.nanoTime(); Engine.Asr ar; long npuBefore = en.npuCalls;
    synchronized (asrLock) { ar = en.asrFull(dir.substring(0, 2), fed, sr); }   // sherpa ресемплирует сам
    long ms = (System.nanoTime() - t0) / 1000000;
    boolean onNpu = en.npuCalls > npuBefore;
    if (onNpu && (++npuPhrases <= 3 || npuPhrases % 20 == 0))
      log(String.format(Locale.ROOT, "⚡ фраза на NPU: %.1f с речи за %d мс (%d-я)", samples.length / (double) sr, ms, npuPhrases));
    if (Telemetry.collect && !standNow()) tele.asr(onNpu, ms);
    NpuClient shadow = en.npuShadow;                   // NPU не проверен на этой версии: та же фраза — ему, в фоне
    if (shadow != null && !onNpu && sr == 16000 && en.asrMulti != null && !(en.denoiseOn && en.denoiser != null))
      npuShadowRun(shadow, fed.clone(), ar.text);
    if (!probsTold && ar.tokens != null && ar.tokens.length > 0) {   // с прежней библиотекой JNI пометок нет — видно по журналу
      probsTold = true;
      log(ar.probs != null ? "🔎 распознаватель отдаёт уверенность в словах — сомнительные помечаются"
                           : "🔎 библиотека распознавателя без уверенности в словах (tools/sherpa-jni) — сомнительные не помечаются");
    }
    return new Recog(ar, Clips.cuts(ar.tokens, ar.times, ar.durs, samples, sr, (fed.length - samples.length) / (double) sr), ms);
  }
  /** Фраза, которую ещё некому перевести: early распознаёт её, как только поднялось распознавание, и сразу
   *  показывает (onHeard); job — всё остальное (голос разговора, перевод, запись) — уходит в worker, а он
   *  отработает его после загрузки, по порядку. Пока у early есть фразы, новые идут через него же: иначе
   *  фраза после загрузки обогнала бы сказанную во время неё. saved — копия на диске, удаляется после job. */
  void submitHeard(final String dir, final float[] pcm, final File saved, final java.util.function.Consumer<Recog> job) {
    earlyPending.incrementAndGet();
    early.submit(() -> {
      Recog h = null;
      try {
        while (running && engAsr == null && eng == null && loading) Thread.sleep(50);   // удержали раньше, чем поднялось распознавание
        Engine en = engAsr;
        if (eng == null && !earlyAsrWait && en != null) {
          h = recog(dir, pcm, 16000, en);
          final String txt = h.ar.text; final double sec = pcm.length / 16000.0;
          tsv("early", "heard", "" + (System.currentTimeMillis() - bootAt), "" + h.ms, String.format(Locale.ROOT, "%.1f", sec), txt.isEmpty() ? "0" : "1");
          if (!txt.isEmpty()) {
            log(String.format(Locale.ROOT, "👂 распознано во время загрузки: %.1f с речи за %d мс — переведу, как поднимется перевод", sec, h.ms));
            Listener l = listener; if (l != null) main.post(() -> l.onHeard(dir, txt));
          }
        }
      } catch (Throwable t) { log("👂 распознать во время загрузки не вышло: " + t); h = null; }
      final Recog fh = h;
      submitPhrase(() -> { try { job.accept(fh); } finally { if (saved != null) saved.delete(); } });
      earlyPending.decrementAndGet();
    });
  }
  /** Перевода ещё нет — фраза пойдёт через early (submitHeard). */
  boolean isEarly() { return eng == null || earlyPending.get() > 0; }
  /** Фраза — в worker; пока она там, озвучка не начинает грузиться (loadTtsLate). */
  void submitPhrase(Runnable r) { phraseJobs.incrementAndGet(); worker.submit(() -> { try { r.run(); } finally { phraseJobs.decrementAndGet(); } }); }
  Notification notif(String text) {
    PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, TranslatorService.class).setAction(ACT_STOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    return new Notification.Builder(this, CH).setSmallIcon(app.falar.R.drawable.ic_stat_falar).setContentTitle("Falar" + (vadMode ? L.t(" · слушаю") : "")).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
      .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), L.t("Стоп"), stop).build()).build();
  }
  /** Текст уведомления сейчас: при смене языка надписей уведомление перерисовывается (заголовок и «Стоп»). */
  volatile String lastNotif;
  void notify(String text) { lastNotif = text; getSystemService(NotificationManager.class).notify(NOTIF, notif(text)); }

  @Override public int onStartCommand(Intent i, int flags, int id) {
    if (i != null && ACT_STOP.equals(i.getAction())) { stopSelf(); return START_NOT_STICKY; }
    // Служба поднята из фона и видимой не стала (toForeground). Этот запуск может быть уже от экрана —
    // ещё попытка; нет — остановка до следующего открытия Falar.
    if (!fg) { if (!toForeground()) { stopSelf(id); return START_NOT_STICKY; } init(); }
    // Ответ системного установщика. Первый — просьба показать человеку окно подтверждения:
    // без неё сессия висит, а снаружи выглядит, будто обновление молча не поставилось.
    if (i != null && ACT_INSTALLED.equals(i.getAction())) {
      int st = i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -1);
      if (st == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
        Intent ui = i.getParcelableExtra(Intent.EXTRA_INTENT);
        if (ui != null) { ui.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); try { startActivity(ui); } catch (Throwable e) { log("⬆ окно установки не открылось: " + e); } }
      } else if (st == android.content.pm.PackageInstaller.STATUS_SUCCESS) { upd(L.t("Обновление установлено")); log("⬆ обновление установлено"); }
      else { String m = i.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE);
        upd(L.f("установка не прошла — %s", installWhy(m))); log("⬆ установка не прошла (" + st + "): " + m); }
      return START_STICKY;
    }
    if (i != null) standFrom(i);
    // Стенд: живой звук реплик. keepaudio 1|0 — как переключатель в настройках; playclip last|<номер> —
    // проиграть звук реплики текущего разговора; audiodrop 1 — «Удалить звук, оставить текст».
    // Всё, что трогает разговоры, — через worker: на холодном запуске разговоры поднимает boot() в той же
    // очереди, и команда, проверившая их сразу, молча пропала бы.
    if (i != null && i.hasExtra("keepaudio")) {
      String v = i.getStringExtra("keepaudio");
      // стенд запоминает, чтобы вернуть; через worker — после того, как boot() прочёл настройку
      if ("show".equals(v)) worker.submit(() -> log("🎙 хранить звук собеседников: " + (keepAudio ? "да" : "нет")));
      else setKeepAudio("1".equals(v));
    }
    // --es sent <k> — одно предложение реплики по её разрезу, тем же путём, что ▶ у примера в «Словах».
    if (i != null && i.hasExtra("playclip")) { final String w = i.getStringExtra("playclip"), sent = i.getStringExtra("sent");
      worker.submit(() -> { if (chats == null) return; int idx = "last".equals(w) ? chats.size() - 1 : Integer.parseInt(w);
        if (sent == null) playClip(idx); else playClipSent(idx, Integer.parseInt(sent)); }); }
    // Стенд: «Скажите сами» на записи (--es practicewav <wav> --es practicetarget <что сказать> [--es practicekey
    // <слово карточки>]) — распознаётся и сверяется тем же practiceRun, что у кнопки; в метрику не пишется (её
    // пишет экран), в разговор не идёт.
    if (i != null && i.hasExtra("practicewav")) { final String wav = i.getStringExtra("practicewav"), key = i.getStringExtra("practicekey");
      final String target = i.getStringExtra("practicetarget") == null ? "" : i.getStringExtra("practicetarget");
      worker.submit(() -> { try { WaveReader wr = new WaveReader(wav); float[] x = wr.getSamples(); int sr = wr.getSampleRate();
        practiceRun(target, sr == 16000 ? x : Clips.resample(x, sr, 16000), (r, v) -> log("🎙 стенд: скажите сами — " + (r == null ? "не расслышал"
            : String.format(Locale.ROOT, "доля %.2f", r.share()) + (key == null ? "" : " · слово «" + key + "» " + (r.keyOk(key) ? "распознано" : "не распознано")))));
      } catch (Throwable t) { log("Ошибка теста: " + t); } }); }
    if (i != null && i.hasExtra("audiodrop")) worker.submit(() -> { if (chats != null) dropAllAudio(); });
    // Стенд: пометить реплики прежних прогонов (tools/stand_mark.py кладёт в files/ строки «разговор метка»)
    // или снять все метки, если одна легла на живую реплику.
    if (i != null && i.hasExtra("standmark")) {
      final File f = new File(getExternalFilesDir(null), new File(i.getStringExtra("standmark")).getName());
      worker.submit(() -> { try {
        if (chats == null) { log("🧪 стенд: разговоры не открыты — пометка не сделана"); return; }
        Map<Long, Set<Long>> m = new HashMap<>(); int lines = 0;
        for (String ln : new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8").split("\n")) {
          String[] p = ln.trim().split("\\s+"); if (p.length != 2) continue;
          m.computeIfAbsent(Long.parseLong(p[0]), k -> new HashSet<>()).add(Long.parseLong(p[1])); lines++;
        }
        int n = chats.markStand(m); f.delete();
        log("🧪 стенд: помечено реплик прогонов " + n + " из " + lines + " в " + m.size() + " разговорах — «Слова» их не считают");
      } catch (Throwable t) { log("🧪 стенд: список реплик прогонов не прочёлся — " + t); } });
    }
    if (i != null && i.hasExtra("standunmark"))
      worker.submit(() -> { if (chats != null) log("🧪 стенд: метка прогона снята с " + chats.unmarkStand() + " реплик"); });
    // Стенд: голос в текущий разговор, как фраза кнопкой FALAR, только без распознавания
    // (--es voicewav <wav> --es lang ru|pt), и чей это голос по голосам разговора (--es voiceid <wav>).
    if (i != null && i.hasExtra("voicewav")) { final String wav = i.getStringExtra("voicewav"), lang = "ru".equals(i.getStringExtra("lang")) ? "ru" : "pt";
      worker.submit(() -> { try { WaveReader wr = new WaveReader(wav); long t = System.nanoTime();
        float[] e = spk == null ? null : spk.embed(wr.getSamples(), wr.getSampleRate());
        if (e == null || chats == null) { log("🎤 стенд: голос не записан — " + (spk == null || !spk.ready ? "модели отпечатка нет" : "запись короче " + Speaker.MIN_SECONDS + " с")); return; }
        Voices.Match m = chats.voices.best(e, false); int before = chats.voices.size();
        Voices.Voice v = chats.enroll(e, lang, System.currentTimeMillis());
        log("🎤 стенд: " + new File(wav).getName() + " → " + voiceNote(v, m, chats.voices.size() > before) + " (" + (System.nanoTime() - t) / 1000000 + " мс)");
        Listener l = listener; if (l != null) main.post(l::onHistory); } catch (Throwable t) { log("🎤 стенд: ошибка записи голоса — " + t); } }); }
    // Стенд: отпечаток на телефоне против эталона со стола (tools/voiceprint_ref.py golden):
    // --es voicegold <json>, записи — рядом с json по имени файла. Java-признаки и ORT на телефоне
    // должны дать тот же отпечаток (косинус ≈ 1); заодно — сколько он стоит на фразу.
    if (i != null && i.hasExtra("voicegold")) { final File gp = new File(i.getStringExtra("voicegold"));
      worker.submit(() -> { try {
        org.json.JSONArray g = new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(gp.toPath()), "UTF-8"));
        StringBuilder b = new StringBuilder("🎤 эталон отпечатка:"); float worst = 2;
        for (int k = 0; k < g.length(); k++) {
          org.json.JSONObject o = g.getJSONObject(k); File w = new File(gp.getParentFile(), new File(o.getString("wav")).getName());
          WaveReader wr = new WaveReader(w.getAbsolutePath()); long t = System.nanoTime();
          float[] e = spk == null ? null : spk.embed(wr.getSamples(), wr.getSampleRate()); long ms = (System.nanoTime() - t) / 1000000;
          org.json.JSONArray ge = o.getJSONArray("emb"); float c = -2;
          if (e != null && e.length == ge.length()) { c = 0; for (int j = 0; j < e.length; j++) c += e[j] * (float) ge.getDouble(j); }
          worst = Math.min(worst, c);
          b.append(String.format(Locale.ROOT, " %s %.4f (%d мс, %.1f с)", w.getName(), c, ms, wr.getSamples().length / 16000.0));
        }
        log(b.append(String.format(Locale.ROOT, " · худший %.4f", worst)).toString());
      } catch (Throwable t) { log("🎤 эталон отпечатка: ошибка — " + t); } }); }
    // Стенд: кусок слушания как есть — прямо в решение по голосу (route), минуя нарезку VAD: её разрез
    // от прогона к прогону разный, а проверить надо голос и разрез двоих (--es segwav <wav 16 кГц>).
    // Фон куска — --es segnoise <дБ> (как уровень шума нарезки): без него фон неизвестен, и незнакомый голос не проходит как чёткий.
    if (i != null && i.hasExtra("segwav")) { final String wav = i.getStringExtra("segwav"), nzs = i.getStringExtra("segnoise");
      worker.submit(() -> { try { WaveReader wr = new WaveReader(wav); float[] x = wr.getSamples();
          segDb = db(rms(x, x.length)); segNoiseDb = nzs == null ? Double.NaN : Double.parseDouble(nzs);
          log("▷ стенд: кусок слушания " + new File(wav).getName() + String.format(Locale.ROOT, ", %.1f с, речь над фоном %.0f дБ", x.length / 16000.0, segDb - segNoiseDb));
          route(x, null, fixedDir, autoLang && fixedDir == null); }
        catch (Throwable t) { log("▷ стенд: кусок не прочёлся — " + t); } }); }
    if (i != null && i.hasExtra("voiceid")) { final String wav = i.getStringExtra("voiceid");
      worker.submit(() -> { try { WaveReader wr = new WaveReader(wav); long t = System.nanoTime();
        float[] e = spk == null ? null : spk.embed(wr.getSamples(), wr.getSampleRate()); long ms = (System.nanoTime() - t) / 1000000;
        if (e == null || chats == null) { log("🎤 стенд: " + new File(wav).getName() + " — отпечатка нет"); return; }
        StringBuilder b = new StringBuilder();
        for (Voices.Voice v : chats.voices.all()) b.append(String.format(Locale.ROOT, " %d=%.3f", v.n, Voices.cos(e, v.print())));
        Voices.Match m = chats.voices.best(e, true);
        log("🎤 стенд: " + new File(wav).getName() + " →" + (b.length() == 0 ? " голосов нет" : b.toString()) + " · "
            + (m.hit() ? "голос " + m.v.n : "чужой") + " (" + ms + " мс)"); } catch (Throwable t) { log("🎤 стенд: ошибка опознания — " + t); } }); }
    // Стендовая подача текста ровно тем же путём, что у снимка: перевод строки пишется как «\n».
    // Нужна потому, что облако на одном и том же снимке отвечало и за 10 с, и за 49 с — проверять
    // на нём разбор строк и маски нельзя, воспроизводимости нет.
    if (i != null && i.hasExtra("feedtext")) {
      final String t = i.getStringExtra("feedtext").replace("\\n", "\n");
      worker.submit(() -> processText("pt2ru", unshout(t), true, false, 0, 0, "текст"));
    }
    // То же, но как будто это распознанная речь, а не набранный текст: фильтры чтения вслух
    // работают только на микрофонном пути, а проверять эвристику на живом голосе нельзя —
    // распознавание одной и той же фразы отличается от раза к разу, воспроизводимости нет.
    // Стенд: набранная фраза — тем же путём, что «Набрать фразу» (typedText): во время загрузки ждёт её конца.
    if (i != null && i.hasExtra("typed")) typedText(i.getStringExtra("typed"));
    if (i != null && i.hasExtra("feedasr")) {
      final String t = i.getStringExtra("feedasr").replace("\\n", "\n");
      worker.submit(() -> processText("pt2ru", unshout(t), true, false, 0, 0, "asr"));
    }
    if (i != null && i.hasExtra("voicewhat")) setVoiceWhat(VoiceOut.parse(i.getStringExtra("voicewhat")));
    // Стенд голосов (test_voice_device.sh): --es ttsvoice ru:имя — тот же выбор, что в «Голосах»; --es ttsvoice show — что стоит
    if (i != null && i.hasExtra("ttsvoice")) {
      String v = i.getStringExtra("ttsvoice"); SysTts st = sysTts();
      if ("show".equals(v)) log("🔊 голоса: " + (st == null ? "синтеза нет" : st.describe()));
      else if (v.contains(":")) setTtsVoice(v.substring(0, v.indexOf(':')), v.substring(v.indexOf(':') + 1));
    }
    // Скорость речи (test_voice_device.sh, возврат стенда): --es ttsspeed ru:1.5 или ru:1.0,pt:1.2 — тот же путь, что
    // ползунки «Скорость речи»; --es ttsspeed show — что стоит
    if (i != null && i.hasExtra("ttsspeed")) {
      String v = i.getStringExtra("ttsspeed");
      if ("show".equals(v)) log("🔊 скорость: ru " + TtsVoices.speedLabel(ttsSpeed("ru")) + " · pt " + TtsVoices.speedLabel(ttsSpeed("pt")));
      else for (String p : v.split(",")) {
        int k = p.indexOf(':'); if (k <= 0) continue;
        try { setTtsSpeed(p.substring(0, k).trim(), Float.parseFloat(p.substring(k + 1).trim().replace(',', '.'))); } catch (NumberFormatException ignore) {}
      }
    }
    if (i != null && i.hasExtra("hold")) {
      holdMs = Math.max(0, Math.min(6000, Integer.parseInt(i.getStringExtra("hold"))));
      getSharedPreferences("at", MODE_PRIVATE).edit().putInt("hold", holdMs).apply();
      log(holdMs == 0 ? "🔊 озвучка сразу, без ожидания паузы"
                      : "🔊 озвучка ждёт " + String.format(Locale.ROOT, "%.1f", holdMs / 1000.0) + " с тишины");
    }
    // Перебивание (BargeIn): --es barge 1|0 — включить/выключить и запомнить; --es barge forget — забыть выученное
    // (поправку времени и усиление тракта) и учиться заново.
    if (i != null && i.hasExtra("barge")) {
      String v = i.getStringExtra("barge"); android.content.SharedPreferences.Editor ed = getSharedPreferences("at", MODE_PRIVATE).edit();
      if ("forget".equals(v)) { for (String k : getSharedPreferences("at", MODE_PRIVATE).getAll().keySet()) if (k.startsWith("barge_")) ed.remove(k);
        bargeOffMs = Double.NaN; bargeVol = -1; bargeForget = true; ed.apply(); log("🗣 перебивание: выученное забыто, учусь заново"); }
      else { bargeOn = "1".equals(v); ed.putBoolean("barge", bargeOn).apply(); log(bargeOn ? "🗣 перебивание включено" : "🗣 перебивание выключено: пока телефон говорит, микрофон глух"); }
    }
    // Стенд: модели по манифесту. modelsbase — локальный сервер вместо Hugging Face (adb reverse), не сохраняется.
    if (i != null && i.hasExtra("modelsbase") && store != null) { String b = i.getStringExtra("modelsbase"); store.baseOverride = b == null || b.isEmpty() || "off".equals(b) ? null : b; log("⬇ стенд: источник моделей " + (store.baseOverride == null ? "Hugging Face" : store.baseOverride)); }
    if (i != null && i.hasExtra("anynet")) setAnyNet("1".equals(i.getStringExtra("anynet")));
    if (i != null && i.hasExtra("telemetrybase")) { String b = i.getStringExtra("telemetrybase"); teleBase = b == null || b.isEmpty() || "off".equals(b) ? null : b; log("📊 стенд: статистика и звук — на " + (teleBase == null ? "бота" : teleBase)); }
    if (i != null && i.hasExtra("telemetry")) { String t = i.getStringExtra("telemetry");
      if ("now".equals(t)) maybeSendTelemetry(true);
      else if ("show".equals(t)) log("📊 стенд: " + teleLine());
      else if ("crash".equals(t)) new Thread(() -> { throw new IllegalStateException("стенд: проверка сбоя"); }, "crash-test").start();
      else setTelemetry("yes".equals(t) ? Telemetry.YES : "no".equals(t) ? Telemetry.NO : Telemetry.ASK); }
    if (i != null && i.hasExtra("updatebase")) { String b = i.getStringExtra("updatebase"); updateBase = b == null || b.isEmpty() || "off".equals(b) ? null : b; log("⬆ стенд: описание релиза из " + (updateBase == null ? "GitHub" : updateBase)); }
    if (i != null && i.hasExtra("update")) { String u = i.getStringExtra("update");
      if ("check".equals(u)) { getSharedPreferences("at", MODE_PRIVATE).edit().remove("update_check").apply(); checkUpdates(true); }
      else if ("install".equals(u)) installUpdate(); }
    // Стенд: поднять уточнитель так же, как перед проходом разбора (проверка памяти, замер
    // токенизатора), и дать ему уйти по простою — без разбора и без касания разговоров.
    // Стенд: слушание, как кнопками «Слушать PT/RU», без касаний экрана владельца.
    if (i != null && i.hasExtra("listen")) { String w = i.getStringExtra("listen");
      setListen("pt".equals(w) || "both".equals(w), "ru".equals(w) || "both".equals(w));
      Listener l = listener; if (l != null) main.post(loading ? l::onEarly : l::onReady); }
    if (i != null && i.hasExtra("llmprobe")) llmWorker.submit(() -> {
      boolean ok = ensureLlm();
      log("🧠 проба уточнителя: " + (ok ? "поднят" : "не поднят"));
      if (ok) { main.removeCallbacks(llmIdleUnload); main.postDelayed(llmIdleUnload, LLM_IDLE_MS); }
    });
    // Стенд: способ загрузки перевода для замера памяти («off» — как всегда); вступает при следующем запуске.
    if (i != null && i.hasExtra("mtvariant")) { String v = i.getStringExtra("mtvariant"); v = v == null || "off".equals(v) ? "" : v;
      getSharedPreferences("at", MODE_PRIVATE).edit().putString("mt_variant", v).apply(); log("🧪 стенд: перевод грузится как «" + (v.isEmpty() ? "обычно" : v) + "» со следующего запуска"); }
    // Стенд: сырой перевод пачки фраз самим движком — без правил, словаря, выученного, озвучки и без
    // записи в разговор. Нужен, чтобы сравнивать способы перевода на телефоне по эталонам: одна и та
    // же фраза на столе и на телефоне переводится по-разному. Строки файла: «pt2ru|ru2pt \t исходник»;
    // ответ — рядом, в «<файл>.out»: «направление \t исходник \t перевод \t мс».
    if (i != null && i.hasExtra("mtbatch")) { final String path = i.getStringExtra("mtbatch");
      worker.submit(() -> {
        if (eng == null) { log("🧪 пачка: движок ещё загружается"); return; }
        int n = 0; long t0 = System.nanoTime();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(path), "UTF-8"));
             java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(path + ".out"), "UTF-8")) {
          for (String line; (line = r.readLine()) != null; ) {
            String[] f = line.split("\t", 2); if (f.length < 2 || !(f[0].equals("pt2ru") || f[0].equals("ru2pt"))) continue;
            long t = System.nanoTime(); String out = eng.translate(f[0], f[1]); long ms = (System.nanoTime() - t) / 1000000;
            w.write(f[0] + "\t" + f[1] + "\t" + out.replace('\t', ' ').replace('\n', ' ') + "\t" + ms + "\n"); n++;
          }
          log("🧪 пачка: " + n + " фраз за " + (System.nanoTime() - t0) / 1000000 + " мс · резидентно " + Engine.rssMb() + " МБ → " + path + ".out");
        } catch (Throwable e) { log("🧪 пачка оборвалась на " + n + ": " + e); }
      }); }
    // Стенд: включённые модули — «--es modules tts,ocr» (пусто — только перевод речи);
    // «--es modules show» — записать в журнал; «--es modules unused-delete» — удалить файлы выключенных.
    if (i != null && i.hasExtra("modules") && store != null) {
      String v = i.getStringExtra("modules");
      if ("show".equals(v)) log("🧩 модули сейчас: [" + Modules.join(modules) + "] · неиспользуемые файлы " + ModelStore.mb(unusedBytes()) + " МБ");
      else if ("unused-delete".equals(v)) removeUnusedModels();
      else { Set<String> want = Modules.parse(v); for (String m : Modules.CHOICE) setModule(m, want.contains(m)); }
    }
    // Стенд: офлайн-чтение набора снимков (bench/ocr) — каталог на телефоне с pNN.jpg. На каждый
    // pNN.txt (строки как на вывеске) и pNN.para (абзацы для перевода), время — в журнал и at.tsv.
    // Сверка с расшифровкой — на столе: tools/ocr_eval.py --got <каталог>.
    if (i != null && i.hasExtra("ocrbench")) { final String path = i.getStringExtra("ocrbench");
      new Thread(() -> {
        if (ocr == null || !ocr.ready()) { log("🧪 снимки: моделей чтения нет (models/ocr)"); return; }
        // .png — те же пиксели, что у эталона на столе (без разницы декодеров JPEG)
        File[] fs = new File(path).listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".jpg") || n.toLowerCase(Locale.ROOT).endsWith(".png"));
        if (fs == null || fs.length == 0) { log("🧪 снимки: в " + path + " нет .jpg и .png"); return; }
        Arrays.sort(fs); List<Long> all = new ArrayList<>(), det = new ArrayList<>(), rec = new ArrayList<>(), load = new ArrayList<>();
        long rss0 = Engine.rssMb(), rssMax = rss0;
        for (File f : fs) {
          try {
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bm == null) { log("🧪 снимки: не прочитался " + f.getName()); continue; }
            int w = bm.getWidth(), h = bm.getHeight(); int[] px = new int[w * h]; bm.getPixels(px, 0, w, 0, 0, w, h); bm.recycle();
            long t = System.nanoTime(); Ocr.Page pg = ocr.read(px, w, h); long ms = (System.nanoTime() - t) / 1_000_000;
            rssMax = Math.max(rssMax, Engine.rssMb());
            String base = f.getName().substring(0, f.getName().length() - 4);
            StringBuilder pr = new StringBuilder(); for (OcrCore.Para p : pg.paras) pr.append(pr.length() > 0 ? "\n" : "").append(p.text);
            write(new File(f.getParentFile(), base + ".txt"), pg.lines); write(new File(f.getParentFile(), base + ".para"), pr.toString());
            OcrWords ow = ocrWords();                                     // .fixed — строки после правки слов (сверка с tools/ocr_words.py)
            if (ow != null) { StringBuilder fx = new StringBuilder(); for (String l : pg.lines.split("\n", -1)) fx.append(fx.length() > 0 ? "\n" : "").append(ow.fix(l, null));
              write(new File(f.getParentFile(), base + ".fixed"), fx.toString()); }
            all.add(ms); det.add(pg.detMs); rec.add(pg.recMs); load.add(pg.loadMs);
            tsv("ocrbench", base, "" + w, "" + h, "" + pg.boxes, "" + pg.loadMs, "" + pg.detMs, "" + pg.recMs, "" + pg.layoutMs, "" + ms);
          } catch (Throwable e) { log("🧪 снимки: " + f.getName() + " — " + e); }
        }
        log("🧪 снимки: " + all.size() + " · медиана " + med(all) + " мс (модели " + med(load) + ", детектор " + med(det) + ", распознаватель " + med(rec)
            + ") · наибольшее " + (all.isEmpty() ? 0 : Collections.max(all)) + " мс · резидентно " + rss0 + " → до " + rssMax + " МБ → " + path);
      }, "ocrbench").start(); }
    // Стенд: снимок, лежащий на телефоне, — чтение и перевод без реплики: абзацы «было → стало» в
    // журнал и <файл>.json рядом со снимком. Для сравнения перевода до и после правки, не трогая разговоры.
    if (i != null && i.hasExtra("photodry")) { final File f = new File(i.getStringExtra("photodry"));
      new Thread(() -> {
        if (ocr == null || !ocr.ready()) { log("🧪 снимок: моделей чтения нет (models/ocr)"); return; }
        long t0 = System.nanoTime();
        try {
          PhotoDone d = photoTranslate(f);
          if (d == null) return;
          long ms = (System.nanoTime() - t0) / 1_000_000; photoLog(d, ms);
          for (int k = 0; k < d.blocks.length(); k++) { org.json.JSONObject b = d.blocks.getJSONObject(k);
            log("🧪 " + b.getString("src") + " ⇒ " + b.optString("dst", "(как есть)")); }
          write(new File(f.getPath() + ".json"), new org.json.JSONObject().put("w", d.w).put("h", d.h).put("ms", ms).put("blocks", d.blocks).toString(1));
        } catch (Throwable e) { log("🧪 снимок: " + e); }
        finally { busy("live", null, 0, 0); }
      }, "photodry").start(); }
    // Стенд: снимок, лежащий на телефоне, — весь путь, как после камеры: чтение, перевод, наложение.
    if (i != null && i.hasExtra("photofile") && chats != null && !mod(Modules.OCR)) log("📷 стенд: модуль «Чтение снимков» выключен — снимок не читается");
    else if (i != null && i.hasExtra("photofile") && chats != null) {
      try {
        File src = new File(i.getStringExtra("photofile")), dst = new File(chats.photos(), "p" + System.currentTimeMillis() + ".jpg");
        chats.photos().mkdirs(); java.nio.file.Files.copy(src.toPath(), dst.toPath());
        photoRead(dst);
      } catch (Throwable e) { log("📷 стенд: " + e); }
    }
    if (i != null && i.hasExtra("rss")) {
      android.os.Debug.MemoryInfo mi = new android.os.Debug.MemoryInfo(); android.os.Debug.getMemoryInfo(mi);
      log("🧪 память: резидентно " + Engine.rssMb() + " МБ · PSS " + (mi.getTotalPss() >> 10) + " МБ · нативная куча " + (android.os.Debug.getNativeHeapAllocatedSize() >> 20) + " МБ");
    }
    if (i != null && i.hasExtra("llmneed")) {
      try { llmNeed = Long.parseLong(i.getStringExtra("llmneed").trim()) << 20; log("🧠 стенд: уточнителю нужно " + (llmNeed >> 20) + " МБ сверх порога системы (до перезапуска)"); }
      catch (RuntimeException e) { log("🧠 стенд: llmneed — число мегабайт, а пришло «" + i.getStringExtra("llmneed") + "»"); }
    }
    if (i != null && i.hasExtra("llmload")) {   // стенд: как сервер держит веса (mmap|none), вступает при следующем запуске уточнителя
      String m = i.getStringExtra("llmload"); getSharedPreferences("at", MODE_PRIVATE).edit().putString("llm_load", m).apply();
      log("🧠 режим загрузки уточнителя: " + m + " — перезапускаю его");
      unloadLlm("сменён режим загрузки");
    }
    if (i != null && i.hasExtra("readguard")) setReadGuard(Integer.parseInt(i.getStringExtra("readguard")));
    if (i != null && i.hasExtra("reading")) setReadingAloud("1".equals(i.getStringExtra("reading")));
    if (i != null && i.hasExtra("models") && store != null) {
      String m = i.getStringExtra("models");
      if ("check".equals(m)) worker.submit(() -> { long t = System.nanoTime(); ModelStore.Plan p = store.check("all"); ModelStore.State st = store.state();
        log("📦 проверка: на месте " + p.have + ", нет " + p.need.size() + (p.need.isEmpty() ? "" : " " + p.need) + " · обязательных нет " + st.coreMissing + " (" + ModelStore.mb(st.coreBytes) + " МБ), необязательных нет " + st.optMissing + " (" + ModelStore.mb(st.optBytes) + " МБ) · " + (System.nanoTime() - t) / 1000000 + " мс");
        tsv("models_check", "" + p.have, "" + p.need.size(), "" + p.bytes, "" + (System.nanoTime() - t) / 1000000, "" + store.hashedBytes);
        Listener l = listener; if (l != null) main.post(() -> l.onModels(st)); });
      else if ("verify".equals(m)) verifyModels();
      else if ("stop".equals(m)) cancelModels();
      else if ("core".equals(m) || "optional".equals(m) || "all".equals(m)) downloadModels(m);
      else if ("upgrade".equals(m)) worker.submit(this::downloadUpgrade);
      else { ModelStore.Item it = store.byPath(m); if (it != null) downloadModels(Collections.singletonList(it)); else log("⬇ нет такого элемента в манифесте: " + m); }
    }
    if (i != null && i.hasExtra("denoise")) setDenoise("1".equals(i.getStringExtra("denoise")));
    if (i != null && i.hasExtra("vaddenoise")) setVadDenoise(i.getStringExtra("vaddenoise"));
    if (i != null && i.hasExtra("word")) addWord(i.getStringExtra("word"));
    if (i != null && i.hasExtra("vad")) setVad("1".equals(i.getStringExtra("vad")));
    // Каталоги под модели создаёт приложение, а не adb: на Android 16 каталог, созданный shell,
    // остаётся shell:ext_data_rw с правами 0770, и приложение внутрь не входит — «моделей нет».
    // Файлы внутри при этом ложатся 0666 и читаются, поэтому чинить надо только каталоги.
    if (i != null && i.hasExtra("mkdirs")) new Thread(() -> {
      File base = getExternalFilesDir(null); int ok = 0, bad = 0;
      try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(new File(base, "dirs.txt")))) {
        String s;
        while ((s = r.readLine()) != null) { s = s.trim(); if (s.isEmpty() || s.contains("..")) continue;
          File d = new File(base, s); if (d.isDirectory() || d.mkdirs()) ok++; else bad++; }
      } catch (Exception e) { log("📁 список каталогов не прочитан: " + e); }
      log("📁 каталогов готово " + ok + (bad > 0 ? ", не вышло " + bad : "")); tsv("mkdirs", "" + ok, "" + bad);
    }, "mkdirs").start();
    // Сохранение сегментов на диск: без этого спор «что услышал микрофон» решается догадками.
    if (i != null && i.hasExtra("dumpsegs")) { String d = i.getStringExtra("dumpsegs");
      dumpSegs = d == null || d.isEmpty() || "off".equals(d) ? null : d;
      if (dumpSegs != null) new File(dumpSegs).mkdirs();
      log("💾 сегменты " + (dumpSegs == null ? "не сохраняются" : "пишутся в " + dumpSegs)); }
    if (i != null && (i.hasExtra("preroll") || i.hasExtra("tail") || i.hasExtra("gate") || i.hasExtra("minspeech") || i.hasExtra("hang"))) {
      if (i.hasExtra("preroll")) slicer.preRollMs = Integer.parseInt(i.getStringExtra("preroll"));
      if (i.hasExtra("tail")) slicer.tailMs = Integer.parseInt(i.getStringExtra("tail"));
      if (i.hasExtra("gate")) gateDb = Double.parseDouble(i.getStringExtra("gate"));
      if (i.hasExtra("minspeech")) minSpeechFixed = Integer.parseInt(i.getStringExtra("minspeech"));   // −1 — снова по тишине/шуму
      if (i.hasExtra("hang")) slicer.hangMs = Integer.parseInt(i.getStringExtra("hang"));
      String ms = minSpeechFixed >= 0 ? minSpeechFixed + " мс" : MIN_SPEECH_QUIET + " мс в тишине, " + MIN_SPEECH_NOISE + " при шуме";
      log("🎚 нарезка: подпор " + slicer.preRollMs + " мс · хвост " + slicer.tailMs + " мс · порог +" + gateDb + " дБ над фоном · минимум речи " + ms + " · выдержка " + slicer.hangMs + " мс");
      tsv("segcfg", "" + slicer.preRollMs, "" + slicer.tailMs, "" + gateDb, "" + minSpeechFixed, "" + slicer.hangMs);
    }
    if (i != null && (i.hasExtra("vadthr") || i.hasExtra("vadsil") || i.hasExtra("vadminspeech"))) {
      Engine e = eng;
      float thr = i.getStringExtra("vadthr") == null ? (e == null ? 0.5f : e.vadThreshold) : Float.parseFloat(i.getStringExtra("vadthr"));
      float sil = i.getStringExtra("vadsil") == null ? (e == null ? 0.05f : e.vadMinSilence) : Float.parseFloat(i.getStringExtra("vadsil"));
      if (i.hasExtra("vadminspeech")) { String v = i.getStringExtra("vadminspeech"); vadMinSpeechFixed = v.isEmpty() || v.equals("auto") ? Float.NaN : Float.parseFloat(v); }   // auto — по тишине/шуму
      if (e != null) { e.retuneVad(thr, sil); log("🎚 VAD: порог " + thr + ", тишина " + sil + " с, минимум речи " + (Float.isNaN(vadMinSpeechFixed) ? Engine.VAD_MIN_SPEECH_QUIET + " с в тишине, " + Engine.VAD_MIN_SPEECH_NOISE + " при шуме" : vadMinSpeechFixed + " с")); }
    }
    // Стенд: удержание слышит запись вместо микрофона (--es micfile <wav 16 кГц>, пусто — снова
    // микрофон), с начала записи на каждом нажатии. Удержание идёт целиком по-настоящему — касание,
    // кольцо, цвет, распознавание, — только звук известный (test_mic_device.sh M6,
    // measure_live_cost.sh). Слушание при этом слышит комнату, как обычно. feedwav для этого не
    // годится: он подаёт в нарезку слушания, а удержание берёт звук прямо из потока захвата.
    if (i != null && i.hasExtra("micfile")) { String f = i.getStringExtra("micfile");
      try { micFile = f == null || f.isEmpty() ? null : new WaveReader(f).getSamples(); log("🎙 стенд: " + (micFile == null ? "снова микрофон" : "вместо микрофона будет " + new File(f).getName())); }
      catch (Throwable t) { micFile = null; log("🎙 стенд: запись не прочиталась — " + t); } }
    // Стенд: слушать ли во время загрузки (earlylisten 0|1) и ждать ли распознаванию накопленного перевода
    // (earlyasr now|wait) — сравнить загрузку с ними и без них. Со следующего запуска; commit — стенд следом
    // останавливает приложение.
    if (i != null && i.hasExtra("earlylisten")) { boolean on = !"0".equals(i.getStringExtra("earlylisten"));
      getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("early_listen", on).commit();
      log("👂 стенд: во время загрузки " + (on ? "слушаю" : "не слушаю") + " — со следующего запуска"); }
    if (i != null && i.hasExtra("earlyasr")) { String v = "wait".equals(i.getStringExtra("earlyasr")) ? "wait" : "now";
      getSharedPreferences("at", MODE_PRIVATE).edit().putString("early_asr", v).commit();
      log("👂 стенд: накопленное во время загрузки распознаю " + (v.equals("wait") ? "после загрузки перевода" : "сразу") + " — со следующего запуска"); }
    if (i != null && i.hasExtra("feedonly")) { feedOnly = "1".equals(i.getStringExtra("feedonly"));
      log(feedOnly ? "🎙 стенд: микрофон глухой — нарезка слышит только подачу записи" : "🎙 стенд: микрофон снова слышен"); }
    // Подача записанного потока комнаты вместо микрофона. Нужна потому, что комната между
    // прогонами меняется сильнее, чем настройки нарезки (SNR гулял 14–21 дБ), и сравнивать
    // параметры последовательными прогонами бессмысленно. Здесь же путь ровно тот, что у живого
    // микрофона: те же кадры, та же очередь, тот же VAD.
    if (i != null && i.hasExtra("feedwav")) {
      final String wav = i.getStringExtra("feedwav");
      final int speed = i.getStringExtra("speed") == null ? 1 : Integer.parseInt(i.getStringExtra("speed"));
      new Thread(() -> { try {
        // Стереозапись комнаты (bench/air/record_air2.sh): в нарезку — среднее каналов, как отдаёт телефон, L и R — в side,
        // как у живого захвата в два канала; «два ли микрофона» решается по первым 2 с подачи. --es dualmic off — только среднее.
        int[] wr8 = new int[1]; float[][] chs = MicPair.readWav(new File(wav), wr8);
        final boolean fst = chs != null && chs.length == 2;
        float[] s2;
        if (fst) {
          s2 = new float[chs[0].length]; for (int k = 0; k < s2.length; k++) s2[k] = (chs[0][k] + chs[1][k]) * 0.5f;
          if ("off".equals(dualMode)) dualMic = Boolean.FALSE;
          else { MicPair.Detect d = new MicPair.Detect(2 * 16000); d.add(chs[0], chs[1], chs[0].length); dualVerdict(Boolean.TRUE.equals(d.verdict()), d); }
        } else { WaveReader wr = new WaveReader(wav); s2 = wr.getSamples(); }
        feeding = true; capClear(); capOffer(GAP); noiseRms = 0; vadSamples = 0; listenLiveReset = true; dnReset = true;   // GAP: кусок и подпор прошлой подачи — не в эту
        log("▷ подаю " + new File(wav).getName() + ": " + String.format(Locale.ROOT, "%.1f", s2.length / 16000.0) + " с, скорость ×" + speed + (fst ? ", два канала" : ""));
        tsv("feed_begin", new File(wav).getName(), "" + s2.length, "" + speed);
        for (int o = 0; o + 512 <= s2.length && running; o += 512) {
          float[] fr = Arrays.copyOfRange(s2, o, o + 512);
          if (fst && !"off".equals(dualMode)) side.put(fr, Arrays.copyOfRange(chs[0], o, o + 512), Arrays.copyOfRange(chs[1], o, o + 512));
          while (running && !capOffer(fr)) Thread.sleep(5);     // темп — свой, как у микрофона: и во время загрузки
          if (speed > 0) Thread.sleep(32 / speed);
        }
        while (!capQ.isEmpty() && running) Thread.sleep(50);
        Thread.sleep(1500);
        feeding = false;
        log("▷ подача закончена"); tsv("feed_end", new File(wav).getName());
        if (!"raw".equals(dnCostMode)) logDn(dnCostMode, dnCostNs, dnCostCpu, dnCostFrames, dnCostAll);
      } catch (Throwable t) { feeding = false; log("▷ ошибка подачи: " + t); } }, "feed").start();
    }
    // Проверка наушников: куда уходит вывод, какова задержка, и слышит ли микрофон озвучку.
    // Последнее решает главный вопрос — можно ли не глушить вход во время озвучки, то есть
    // вести разговор одновременно, а не по очереди.
    // Задержка вывода акустически: приложение даёт щелчок и ловит его собственным микрофоном.
    // Системные метки предъявления на A2DP с аппаратным обходом врут (1393/1190/595/ничего),
    // поэтому меряем по звуку. Прогон через динамик служит опорой: разница между ним и наушником
    // и есть добавка Bluetooth, входной тракт в ней сокращается.
    if (i != null && i.hasExtra("echolat")) {
      final int reps = i.getStringExtra("reps") == null ? 12 : Integer.parseInt(i.getStringExtra("reps"));
      new Thread(() -> { try {
        final int rate = 16000, period = rate;                // щелчок раз в секунду
        ensureTrack(rate);
        log("⏱ задержка по звуку, выход: " + outName() + ", " + reps + " щелчков подряд");
        probing = true; capClear();
        // Непрерывный ряд: дорожка не простаивает, поэтому меряется установившаяся задержка,
        // а не разовое пробуждение тракта (оно давало разброс 599–1661 мс).
        float[] train = new float[reps * period];
        for (int r = 0; r < reps; r++)
          for (int k = 0; k < rate / 20; k++)
            train[r * period + k] = (float) (0.8 * Math.sin(2 * Math.PI * 1000 * k / rate));
        final List<long[]> heard = Collections.synchronizedList(new ArrayList<>());   // {время, уровень×1e6}
        Thread ear = new Thread(() -> {
          try { while (!Thread.currentThread().isInterrupted()) {
            float[] w = capQ.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (w == null) continue;
            heard.add(new long[]{System.currentTimeMillis(), (long) (tone(w, w.length, 1000, 16000) * 1e6)});
          } } catch (InterruptedException e) {}
        }, "ear"); ear.start();
        Thread.sleep(300);
        long t0 = System.currentTimeMillis();
        for (int o = 0; o < train.length; o += 1600) track.write(train, o, Math.min(1600, train.length - o), AudioTrack.WRITE_BLOCKING);
        Thread.sleep(1500); ear.interrupt(); probing = false;
        // порог: вчетверо выше медианы уровня
        long[] lv = new long[heard.size()]; for (int k = 0; k < lv.length; k++) lv[k] = heard.get(k)[1];
        Arrays.sort(lv); long med = lv.length == 0 ? 0 : lv[lv.length / 2];
        StringBuilder got = new StringBuilder(); int ok = 0; long sum = 0; long last = -9999;
        for (long[] h : heard) {
          if (h[1] < med * 4 || h[0] - last < 500) continue;
          last = h[0];
          long k = Math.round((h[0] - t0) / 1000.0);          // какой это по счёту щелчок
          long lat = h[0] - t0 - k * 1000;
          if (k < 0 || k >= reps || lat < -400 || lat > 900) continue;
          got.append(lat).append(" "); sum += lat; ok++;
        }
        long mx = 0; for (long[] h : heard) mx = Math.max(mx, h[1]);
        log("⏱ " + outName() + ": " + (ok == 0 ? "не поймано" : got + "мс · среднее " + (sum / ok) + " мс по " + ok + " из " + reps)
            + " · тон 1 кГц: медиана " + med + ", пик " + mx + ", кадров " + heard.size());
        tsv("echolat", outName(), got.toString().trim(), ok > 0 ? "" + (sum / ok) : "", "" + ok);
      } catch (Throwable t) { probing = false; log("⏱ ошибка: " + t); } }, "echolat").start();
    }
    // Проверка разведения по ушам: русская фраза, потом португальская. Слышны они должны быть
    // в разных наушниках. Оговорка, которую надо проверить ухом: многие TWS сводят каналы в моно,
    // когда надет один вкладыш, — тогда разведение не сработает.
    // Длинный тон в один канал: короткие фразы на слух не локализуются, а три секунды — да.
    // Стенд: эхо озвучки в микрофоне (--es aectest vr,vr_aec,vc,vc_aec или vr_e1,vr_d1,vr_q1,…). Телефон
    // говорит фразу через динамик и сам же её записывает — по конфигурации за раз: источник
    // VOICE_RECOGNITION (как у приложения) или VOICE_COMMUNICATION, со встроенным эхоподавителем Android
    // (AcousticEchoCanceler на сессии записи) или без; vr_e<k> / vr_d<k> / vr_q<k> — фраза k из
    // AEC_PHRASES: только эхо, человек из колонок стенда поверх неё, только человек. Режим звука и
    // маршрут не трогаются. Пишет files/aec_<cfg>.wav (16 кГц), aec_ref*.wav (что играли) и aec.json
    // (когда начали играть, метки времени записи и дорожки) — разбор на столе (tools/aec_eval.py,
    // tools/barge_eval.py). Слушание на время стенда выключается.
    // Стенд NPU: --es npu 1|0 — переключатель «Распознавание на NPU» (та же фраза на NPU и на процессоре);
    // --es npufree МБ — порог свободной памяти для первой сборки графа (по умолчанию 4000, у MediaTek 3000).
    if (i != null && i.hasExtra("npufree")) { npuFree = Long.parseLong(i.getStringExtra("npufree")) * 1_000_000L; log("⚡ стенд: порог памяти для сборки графа NPU — " + i.getStringExtra("npufree") + " МБ"); }
    // --es npureset 1 — как новая версия: забыть отказ, оборванный подъём, проверку и сохранённый граф (npu_fail,
    // npu_try, npu_ok, npu_ctx) — граф соберётся заново, первые фразы сверятся с процессором
    if (i != null && i.hasExtra("npureset")) { getSharedPreferences("at", MODE_PRIVATE).edit().remove("npu_fail").remove("npu_try").remove("npu_ok").remove("npu_ctx").remove("npu_mem").apply(); log("⚡ стенд: NPU — как на новой версии"); }
    if (i != null && i.hasExtra("npu")) setNpu("1".equals(i.getStringExtra("npu")));
    if (i != null && i.hasExtra("bargedump")) { bargeDump = Integer.parseInt(i.getStringExtra("bargedump")); log("🗣 стенд: запишу совмещение на концах " + bargeDump + " фраз"); }
    // Стенд озвучки (TtsBench, владелец 10.11 — замена Piper с eSpeak под GPL): --es ttsbench ФАЙЛ_ФРАЗ (в каталоге
    // приложения) [--es ttsengines piper,system]; итог — tts_bench/ (bench/tts/tts_bench_device.sh, tts_wer.py).
    if (i != null && i.hasExtra("ttsbench")) { final File f = new File(getExternalFilesDir(null), i.getStringExtra("ttsbench"));
      final String en = i.hasExtra("ttsengines") ? i.getStringExtra("ttsengines") : "piper,system";
      final float rate = i.hasExtra("ttsrate") ? Float.parseFloat(i.getStringExtra("ttsrate")) : 1f;
      new Thread(() -> { try { TtsBench.run(this, eng, f, en, rate, this::log); } catch (Throwable t) { log("🔊 стенд озвучки: ошибка — " + t); } }, "ttsbench").start(); }
    if (i != null && i.hasExtra("aectest")) { final String cfgs = i.getStringExtra("aectest");
      new Thread(() -> { try { aecStand(cfgs); } catch (Throwable t) { log("🔁 эхо-стенд: ошибка — " + t); } }, "aec").start(); }
    // Стенд: микрофоны (--es mictest mic_st_48,vr_mo_16_bottom,…) — какие микрофоны отдаёт Android и как на два канала
    // записи приходит звук своего динамика (micStand; разбор — tools/mic_probe.py). Слушание на время стенда выключается.
    if (i != null && i.hasExtra("mictest")) { final String cfgs = i.getStringExtra("mictest");
      new Thread(() -> { try { micStand(cfgs); } catch (Throwable t) { log("🎤 стенд микрофонов: ошибка — " + t); } }, "mictest").start(); }
    if (i != null && i.hasExtra("devtest") && !voice()) log("🔇 devtest: озвучка выключена или голосов нет");
    else if (i != null && i.hasExtra("devtest")) {
      new Thread(() -> { try {
        if (eng == null) { log("🔉 движок не готов"); return; }
        split = "device";
        log("🔉 раздельный вывод: португальский в динамик, русский в наушник");
        for (int r = 0; r < 2; r++) {
          for (String lang : new String[]{"ru", "pt"}) {
            int rate = eng.ttsSampleRate(lang); ensureTrack(rate);
            String txt = "ru".equals(lang) ? "Русский. Это должно звучать в наушнике."
                                           : "Português. Isto deve sair no alto-falante.";
            log("🔉 " + lang + " → " + ("pt".equals(lang) ? "динамик" : "наушник"));
            SysTts.Audio ga = eng.speak(lang, txt, chunk -> { writeOut(chunk, chunk.length, lang); return 1; });
            Thread.sleep((long) (ga.getSamples().length * 1000.0 / rate) + 1500);
          }
        }
        log("🔉 проверка раздельного вывода закончена");
      } catch (Throwable t) { log("🔉 ошибка: " + t); } }, "devtest").start();
    }
    if (i != null && i.hasExtra("pantest")) {
      new Thread(() -> { try {
        int rate = 16000; ensureTrack(rate, 2);
        log("🔈 дорожка: каналов " + track.getChannelCount() + " (просили 2), частота " + track.getSampleRate());
        for (int r = 0; r < 3; r++) {
          for (int side = 0; side < 2; side++) {
            log("🔈 тон только в " + (side == 0 ? "ЛЕВОЕ" : "ПРАВОЕ") + " ухо, 3 с");
            int n = rate * 3; float[] out = new float[n * 2];
            for (int k = 0; k < n; k++) {
              double env = Math.min(1, Math.min(k, n - k) / (double) (rate / 10));
              out[2 * k + side] = (float) (0.6 * env * Math.sin(2 * Math.PI * (side == 0 ? 600 : 900) * k / rate));
            }
            synchronized (warmLock) { track.write(out, 0, out.length, AudioTrack.WRITE_BLOCKING); }
            Thread.sleep(3400);
          }
        }
        log("🔈 проверка каналов закончена");
      } catch (Throwable t) { log("🔈 ошибка: " + t); } }, "pantest").start();
    }
    if (i != null && i.hasExtra("eartest") && !voice()) log("🔇 eartest: озвучка выключена или голосов нет");
    else if (i != null && i.hasExtra("eartest")) {
      new Thread(() -> { try {
        if (eng == null) { log("👂 движок не готов"); return; }
        log("👂 проверка ушей, раскладка: " + split + ", усиление выхода " + outGainDb + " дБ");
        String[][] say = {{"ru", "Русский. Это должно звучать в одном наушнике."},
                          {"pt", "Português. Isto deve soar no outro fone."}};
        for (String[] x : say) {
          int rate = eng.ttsSampleRate(x[0]); ensureTrack(rate);
          log("👂 " + x[0] + " → " + ("off".equals(split) ? "оба уха" : ("pt".equals(x[0]) == "pt-left".equals(split) ? "левое" : "правое")));
          SysTts.Audio ga = eng.speak(x[0], x[1], chunk -> { writeOut(chunk, chunk.length, x[0]); return 1; });
          Thread.sleep((long) (ga.getSamples().length * 1000.0 / rate) + 1200);
        }
        log("👂 проверка закончена");
      } catch (Throwable t) { log("👂 ошибка: " + t); } }, "eartest").start();
    }
    if (i != null && i.hasExtra("bttest") && !voice()) log("🔇 bttest: озвучка выключена или голосов нет");
    else if (i != null && i.hasExtra("bttest")) {
      final String phrase = i.getStringExtra("say") == null
          ? "Это проверка наушников. Слышно ли меня в наушнике, пока микрофон продолжает слушать комнату?"
          : i.getStringExtra("say");
      new Thread(() -> { try {
        if (eng == null) { log("🎧 движок не готов"); return; }
        int rate = eng.ttsSampleRate("ru"); ensureTrack(rate);
        AudioDeviceInfo rd = null;
        log("🎧 вывод: " + outName() + " · вход: " + micName());
        // тишина до озвучки — точка отсчёта
        Thread.sleep(1200); double before = probeRms(1000);
        final long[] frames = {0}; final long[] firstWrite = {0};
        long t0 = System.nanoTime();
        SysTts.Audio ga = eng.speak("ru", phrase, chunk -> {
          if (firstWrite[0] == 0) firstWrite[0] = System.nanoTime();
          track.write(chunk, 0, chunk.length, AudioTrack.WRITE_BLOCKING);
          frames[0] += chunk.length;
          return 1; });
        long[] lat = {-1};
        for (int k = 0; k < 60 && lat[0] < 0; k++) { Thread.sleep(50); lat[0] = outLatencyMs(firstWrite[0]); }
        // Вторая фраза сразу за первой: если она звучит заметно раньше, значит первая платила
        // за пробуждение Bluetooth-канала, а не за передачу.
        Thread.sleep((long) (ga.getSamples().length / (double) rate * 1000) + 200);
        final long[] w2 = {0};
        long warmStart = System.nanoTime();
        eng.speak("ru", "Вторая фраза сразу следом.", chunk -> {
          if (w2[0] == 0) w2[0] = System.nanoTime();
          track.write(chunk, 0, chunk.length, AudioTrack.WRITE_BLOCKING); return 1; });
        long[] lat2 = {-1};
        for (int k = 0; k < 60 && lat2[0] < 0; k++) { Thread.sleep(50); lat2[0] = outLatencyMs(w2[0]); }
        log("🎧 задержка вывода: первая фраза " + (lat[0] < 0 ? "?" : lat[0] + " мс")
            + " · вторая сразу следом " + (lat2[0] < 0 ? "?" : lat2[0] + " мс"));
        tsv("btlat", "" + lat[0], "" + lat2[0], outName());
        double sec = ga.getSamples().length / (double) rate;
        long during = System.nanoTime();
        double mid = probeRms((long) (sec * 300));            // слушаем, пока звук ещё идёт
        Thread.sleep((long) (sec * 1000) + 400);
        double after = probeRms(1000);
        log(String.format(Locale.ROOT,
            "🎧 синтез %.1f с за %d мс · задержка вывода %s · микрофон: тишина %.1f dBFS, во время озвучки %.1f, после %.1f → протечка %.1f дБ",
            sec, (during - t0) / 1000000, lat[0] < 0 ? "неизвестна" : lat[0] + " мс",
            db(before), db(mid), db(after), db(mid) - db(before)));
        tsv("bttest", outName(), micName(), "" + lat[0], f1(db(before)), f1(db(mid)), f1(db(after)));
      } catch (Throwable t) { log("🎧 ошибка: " + t); } }, "bttest").start();
    }
    // Стенд: «Переспросить» (RepeatAsk) — включить или выключить, как переключателем в «Экспериментальном», и нажать
    // кнопку под последней репликой без касания: здесь, а не в окне — за погашенным экраном окно от службы отключено.
    if (i != null && i.hasExtra("exprepeat")) {
      boolean on = "1".equals(i.getStringExtra("exprepeat"));
      getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean(RepeatAsk.PREF, on).commit();
      log("🧪 переспросить: " + (on ? "включено" : "выключено"));
      final Listener l = listener; if (l != null) main.post(l::onHistory);
    }
    if (i != null && i.hasExtra("askrepeat") && chats != null && chats.size() > 0) {
      int last = chats.size() - 1; String[] t = chats.turn(last);
      if (t != null && t[0].startsWith("pt")) askRepeat(last, RepeatAsk.phrase(RepeatAsk.words(t[1], WordConf.unpack(t[10]))));
      else log("🧪 переспросить: последняя реплика не собеседника — нечего");
    }
    if (i != null && i.hasExtra("rawsec")) { rawSec = Integer.parseInt(i.getStringExtra("rawsec"));
      synchronized (rawBuf) { rawBuf.clear(); }
      log("💾 пишу сырой поток микрофона " + rawSec + " с");
      // Метка начала записи: без неё запись не привязать к тому, что в это время играл
      // второй телефон, и повторный прогон нечем будет считать.
      tsv("raw_begin", "" + rawSec); }
    if (i != null && i.hasExtra("micsrc")) {
      micSource = i.getStringExtra("micsrc");
      getSharedPreferences("at", MODE_PRIVATE).edit().putString("micsrc", micSource).apply();
      log("🎙 источник входа: " + micSource + " — перезапускаю захват");
      restartCapture();
    }
    if (i != null && i.hasExtra("dualmic")) {
      String v = i.getStringExtra("dualmic");
      if (v.equals("auto") || v.equals("on") || v.equals("off")) {
        dualMode = v; getSharedPreferences("at", MODE_PRIVATE).edit().putString("dualmic", v).apply();
        log("🎙 стенд: два микрофона — " + v + " · перезапускаю захват"); restartCapture();
      }
    }
    if (i != null && i.hasExtra("autolang")) { autoLang = "1".equals(i.getStringExtra("autolang")); log("🌐 направление " + (autoLang ? "по языку реплики" : "закреплено")); }
    if (i != null && (i.hasExtra("gain") || i.hasExtra("micgain") || i.hasExtra("split"))) {
      if (i.hasExtra("gain")) outGainDb = Double.parseDouble(i.getStringExtra("gain"));
      if (i.hasExtra("micgain")) micGainDb = Double.parseDouble(i.getStringExtra("micgain"));
      if (i.hasExtra("split")) { split = i.getStringExtra("split"); if (track != null) { track.stop(); track.release(); track = null; trackRate = 0; } }
      getSharedPreferences("at", MODE_PRIVATE).edit().putFloat("micgain", (float) micGainDb).putFloat("gain", (float) outGainDb).apply();
      log("🔊 усиление: выход " + outGainDb + " дБ · микрофон " + micGainDb + " дБ · уши: " + split);
      tsv("gaincfg", "" + outGainDb, "" + micGainDb, split);
    }
    // Стенд: чувствительность на время прогона — в настройки не пишется и живёт до перезапуска;
    // limiter=0 — прежний срез по ±0,99. Нужны для перебора на записях комнаты.
    if (i != null && i.hasExtra("micauto")) {
      micAuto = "1".equals(i.getStringExtra("micauto"));
      getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("micauto", micAuto).apply();
      log("🎚 чувствительность: " + (micAuto ? "авто, речь к " + (int) TARGET_DB + " dBFS" : "вручную, " + micGainDb + " дБ"));
    }
    if (i != null && i.hasExtra("micautodb")) { autoDb = clampAuto(Double.parseDouble(i.getStringExtra("micautodb"))); saveAuto(); log(String.format(Locale.ROOT, "🎚 авто-чувствительность: %+.1f дБ", autoDb)); }
    if (i != null && i.hasExtra("micgaintest")) { gainTest = Double.parseDouble(i.getStringExtra("micgaintest")); log("🎚 чувствительность на прогон: " + gainTest + " дБ"); }
    if (i != null && i.hasExtra("limiter")) { limiterOn = !"0".equals(i.getStringExtra("limiter")); log("🎚 " + (limiterOn ? "ограничитель" : "прежний срез по ±0,99")); }
    if (i != null && (i.hasExtra("micgaintest") || i.hasExtra("limiter"))) tsv("gaintest", "" + micGain(), limiterOn ? "limit" : "cut");
    if (i != null && i.hasExtra("warm")) { keepWarm = "1".equals(i.getStringExtra("warm")); log(keepWarm ? "🔥 подогрев вывода включён" : "🔥 подогрев выключен"); }
    if (i != null && i.hasExtra("duplex")) { duplex = "1".equals(i.getStringExtra("duplex")); log(duplex ? "🎧 дуплекс: микрофон не глушим при выводе в наушник" : "🎧 дуплекс выключен"); }
    if (i != null && i.hasExtra("pad")) { padMs = Integer.parseInt(i.getStringExtra("pad")); log("🔇 тишина перед распознаванием: " + padMs + " мс"); }
    if (i != null && i.hasExtra("newchat")) newChat(i.getStringExtra("newchat"));
    if (i != null && i.hasExtra("openchat")) openChat(Long.parseLong(i.getStringExtra("openchat")));
    // Обычный запуск из лаунчера сбрасывает стендовые режимы. Иначе они доживают до настоящего
    // использования: молчаливый режим от replay_air.sh дожил до похода в магазин, и 237 переводов
    // из 307 не прозвучали.
    if (i != null && i.getBooleanExtra("fromUi", false) && !i.hasExtra("silent") && !i.hasExtra("fixdir")) {
      if (silent) log("↺ стендовый молчаливый режим сброшен: озвучка включена");
      silent = false;
      if (feedOnly) log("↺ стенд: микрофон снова слышен");
      feedOnly = false;
      // Направление не обнуляем, а пересчитываем из кнопок слушания. Раньше здесь стояло
      // fixedDir = null: приложение, открытое нажатием на собственное уведомление, молча
      // превращало «Слушать RU» в «слушаю оба языка» — кнопка при этом продолжала гореть одна.
      fixedDir = (listenPt && listenRu) || (!listenPt && !listenRu) ? null : (listenPt ? "pt2ru" : "ru2pt");
      autoLang = listenPt && listenRu;
    }
    if (i != null && i.hasExtra("silent")) { silent = "1".equals(i.getStringExtra("silent")); log(silent ? "🔈 молчаливый режим: перевод без озвучки" : "🔈 озвучка включена"); }
    if (i != null && i.hasExtra("fixdir")) { String d = i.getStringExtra("fixdir"); fixedDir = d == null || d.isEmpty() || "off".equals(d) ? null : d; log("направление " + (fixedDir == null ? "по реплике" : "закреплено: " + fixedDir)); }
    // Роль «говорящего» в замере через воздух: проигрывает эталоны в динамик, сам ничего не слушает.
    // Моделей не требует — только APK, поэтому вторым устройством годится любой телефон.
    if (i != null && i.hasExtra("playdir")) {
      final String d = i.getStringExtra("playdir");
      final int gap = i.getStringExtra("gap") == null ? 4000 : Integer.parseInt(i.getStringExtra("gap"));
      final int rounds = i.getStringExtra("rounds") == null ? 1 : Integer.parseInt(i.getStringExtra("rounds"));
      final double norm = i.getStringExtra("norm") == null ? -20 : Double.parseDouble(i.getStringExtra("norm"));
      new Thread(() -> playDir(d, gap, rounds, norm), "player").start();
    }
    // Прогон изнутри приложения: снаружи его не запустить, потому что «am start» будит экран
    // и выводит активность вперёд, разрушая само проверяемое условие.
    if (i != null && i.hasExtra("better")) improveNow();
    // Стенд: можно ли сейчас «Улучшить» (как решает экран, без кнопки на экране) — test_better_device.sh.
    if (i != null && i.hasExtra("betterstate")) log("🧪 «Улучшить»: " + (eng == null ? "движок не готов" : (cloudBusy ? "занята — облако работает" : lastImproved() ? "погашена" : "можно") + " · способ: " + improveMode()));
    // Стенд: сохранённые настройки, к которым скрипт вернёт приложение после проверки (test_*_device.sh).
    // Из настроек, а не из полей: до загрузки движков поля ещё не прочитаны.
    if (i != null && i.hasExtra("settings")) { android.content.SharedPreferences p = getSharedPreferences("at", MODE_PRIVATE);
      log("🧪 настройки: разбор " + p.getInt("refine_every", 3) + " · облако " + p.getInt("cloud_every", 0) + " · чтение вслух " + p.getInt("read_guard", 1)
          + " · слушаю " + (p.getBoolean("lpt", false) ? "pt" : "") + (p.getBoolean("lru", false) ? "ru" : "") + " · облако точнее " + (p.getBoolean("cloud_quality", true) ? 1 : 0) + " · перевод точнее " + (p.getBoolean("mt_quality", true) ? 1 : 0)
          + " · озвучка " + VoiceOut.KEYS[Math.max(0, Math.min(3, p.getInt("voicewhat", VoiceOut.AUTO)))] + " · два микрофона " + p.getString("dualmic", "auto")
          + String.format(Locale.ROOT, " · скорость ru %.1f pt %.1f", TtsVoices.speed(p.getFloat("tts_speed_ru", 1f)), TtsVoices.speed(p.getFloat("tts_speed_pt", 1f)))
          + " · до озвучки " + RefineVoice.parse(p.getString("refine_voice", RefineVoice.PT))); }
    if (i != null && i.hasExtra("refineevery")) setRefineEvery(Integer.parseInt(i.getStringExtra("refineevery")));
    if (i != null && i.hasExtra("cloudevery")) setCloudEvery(Integer.parseInt(i.getStringExtra("cloudevery")));
    if (i != null && i.hasExtra("consent")) { getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("cloud_consent", "1".equals(i.getStringExtra("consent"))).apply(); log("☁ согласие на отправку разговора: " + cloudConsent()); }
    // Стендовая правка реплики без экрана: «<индекс>|<текст>» — исходник, «<индекс>|<текст>|pin» — перевод.
    if (i != null && i.hasExtra("edittext")) { String[] p = i.getStringExtra("edittext").split("\\|", 2); if (p.length == 2) reTranslate(Integer.parseInt(p[0].trim()), p[1]); }
    if (i != null && i.hasExtra("edittrans")) { final String[] p = i.getStringExtra("edittrans").split("\\|", 3); if (p.length >= 2) worker.submit(() -> fixTranslation(Integer.parseInt(p[0].trim()), p[1], p.length > 2 && p[2].contains("pin"))); }
    // Стенд: память разговора, как будто вписанная человеком; «off» — вернуть её автоматике.
    if (i != null && i.hasExtra("memo")) { String m = i.getStringExtra("memo"); setMemoByUser(m == null || "off".equals(m) ? "" : m.replace("\\n", " ")); }
    // Стенд: режим облака и порядок моделей в обоих режимах — с подсчётами, без ключа.
    if (i != null && i.hasExtra("cloudprefer")) setCloudQuality("quality".equals(i.getStringExtra("cloudprefer")));
    // Стенд: «Перевод: быстрее / точнее» без экрана — «--es mtprefer quality|speed».
    if (i != null && i.hasExtra("mtprefer")) setMtQuality(!"speed".equals(i.getStringExtra("mtprefer")));
    if (i != null && i.hasExtra("refinevoice")) setRefineVoice(i.getStringExtra("refinevoice"));
    if (i != null && i.hasExtra("cloudroute") && cloud != null && cloud.ready) {
      boolean was = cloud.preferQuality;
      for (boolean q : new boolean[]{false, true}) {
        cloud.preferQuality = q; String[] o = cloud.order(); StringBuilder b = new StringBuilder();
        for (int k = 0; k < Math.min(8, o.length); k++) { Cloud.M m = cloud.metaOf(o[k]);
          b.append("\n   ").append(k + 1).append(". ").append(o[k].replace(":free", "")).append(" · ответов ").append(m.ok).append(", отказов ").append(m.fail)
           .append(m.ms > 0 ? String.format(Locale.ROOT, ", %.1f с", m.ms / 1000.0) : "").append(Cloud.sizeB(o[k]) > 0 ? String.format(Locale.ROOT, " · %.0f млрд", Cloud.sizeB(o[k])) : ""); }
        log("☁ порядок «" + (q ? "точнее" : "быстрее") + "» из " + o.length + ":" + b);
      }
      cloud.preferQuality = was;
    }
    if (i != null && i.hasExtra("clearterms")) { int n = chats == null ? 0 : chats.clearTerms(); log("🗑 подсказки разговора убраны: " + n); }
    if (i != null && i.hasExtra("translit")) { StringBuilder b = new StringBuilder(); for (String w : i.getStringExtra("translit").split("\\s+")) b.append(w).append('=').append(Translit.say(w)).append(' '); log("🔤 " + b.toString().trim()); }
    if (i != null && i.hasExtra("soak")) {
      final String d = i.getStringExtra("soak");
      final String dir = i.getStringExtra("dir") == null ? "pt2ru" : i.getStringExtra("dir");
      final int gap = i.getStringExtra("gap") == null ? 9000 : Integer.parseInt(i.getStringExtra("gap"));
      final int rounds = i.getStringExtra("rounds") == null ? 1 : Integer.parseInt(i.getStringExtra("rounds"));
      worker.submit(() -> {
        File[] fs = new File(d).listFiles((x, n) -> n.endsWith(".wav"));
        if (fs == null) { log("соак: нет файлов в " + d); return; }
        java.util.Arrays.sort(fs);
        log("▶ соак: " + fs.length + " файлов × " + rounds + " кругов, пауза " + gap + " мс");
        for (int r = 0; r < rounds; r++) for (File f : fs) {
          try { WaveReader wr = new WaveReader(f.getAbsolutePath()); tsv("soak", f.getName()); segDb = db(rms(wr.getSamples(), wr.getSamples().length)); segNoiseDb = Double.NaN; segAt = System.currentTimeMillis();
            process(dir, wr.getSamples(), wr.getSampleRate()); } catch (Throwable t) { log("соак: " + t); }
          try { Thread.sleep(gap); } catch (InterruptedException e) { return; }
        }
        log("■ соак завершён");
      });
    }
    if (i != null && i.hasExtra("denoisewav")) { final String in = i.getStringExtra("denoisewav"), out = i.getStringExtra("out");
      worker.submit(() -> { try {
        java.io.File f = new java.io.File(in);
        java.io.File[] list = f.isDirectory() ? f.listFiles((d, n) -> n.endsWith(".wav")) : new java.io.File[]{f};
        new java.io.File(out).mkdirs();
        long t = System.nanoTime(); int n = 0; double sec = 0;
        for (java.io.File x : list) { WaveReader wr = new WaveReader(x.getAbsolutePath());
          sec += wr.getSamples().length / (double) wr.getSampleRate();
          float[] c = eng.denoise(wr.getSamples(), wr.getSampleRate());
          if (new DenoisedAudio(c, eng.denoiser == null ? wr.getSampleRate() : eng.denoiser.getSampleRate()).save(new java.io.File(out, x.getName()).getAbsolutePath())) n++; }
        long ms = (System.nanoTime() - t) / 1000000;
        log("🔇 очищено " + n + "/" + list.length + " за " + ms + " мс (RTF " + String.format("%.3f", ms / 1000.0 / sec) + ") → " + out);
      } catch (Throwable t) { log("🔇 ошибка: " + t); } }); }
    if (i != null && i.hasExtra("spkmatrix")) { final String d = i.getStringExtra("spkmatrix");
      worker.submit(() -> { try {
        java.io.File[] fs = new java.io.File(d).listFiles((x, n) -> n.endsWith(".wav"));
        if (fs == null || spk == null || !spk.ready) { log("🎤 матрица: нет файлов или модели"); return; }
        java.util.Arrays.sort(fs);
        float[][] e = new float[fs.length][];
        StringBuilder b = new StringBuilder("🎤 косинусная матрица:\n");
        for (int k = 0; k < fs.length; k++) { WaveReader w = new WaveReader(fs[k].getAbsolutePath());
          e[k] = Speaker.unit(spk.embed(w.getSamples(), w.getSampleRate()));
          b.append(String.format("  %d=%s (%.1f с, %d Гц)%n", k, fs[k].getName(), w.getSamples().length / (double) w.getSampleRate(), w.getSampleRate())); }
        for (int x = 0; x < fs.length; x++) { b.append("  ").append(x).append(':');
          for (int y = 0; y < fs.length; y++) b.append(String.format(" %.2f", Speaker.cos(e[x], e[y]))); b.append('\n'); }
        log(b.toString()); } catch (Throwable t) { log("🎤 матрица: " + t); } }); }
    // --es ptt 1 — как фраза кнопкой FALAR: язык по сказанному и голос в голоса разговора (Voices),
    // без касания экрана; иначе — как сегмент слушания с закреплённым направлением.
    if (i != null && i.hasExtra("testwav")) { final String wav = i.getStringExtra("testwav"), dir = i.getStringExtra("dir") == null ? "pt2ru" : i.getStringExtra("dir");
      final boolean asPtt = "1".equals(i.getStringExtra("ptt"));
      worker.submit(() -> { try { WaveReader wr = new WaveReader(wav); final float[] smp = wr.getSamples(); final int sr = wr.getSampleRate();
        if (asPtt) process(dir, smp, sr, true, voicesOn() ? new Who(spkExec.submit(() -> spk.embed(smp, sr)), false) : null);
        else process(dir, smp, sr); } catch (Throwable t) { log("Ошибка теста: " + t); } }); }
    return START_STICKY;
  }
  @Override public IBinder onBind(Intent i) { return binder; }
  /** Экран закрыли, микрофон не слушает — через минуту сервис останавливается и отдаёт модели.
   *  Минута, а не сразу: загрузка обратно занимает около 15 секунд, и вернуться в приложение
   *  спустя полминуты не должно стоить этого ожидания. Если слушает — работает дальше: это
   *  переводчик в кармане, и остановить его можно кнопкой «Стоп» в уведомлении. */
  static final long IDLE_STOP_MS = 60_000, IDLE_STOP_SCREEN_OFF_MS = 600_000;
  /** Виден ли экран приложения. Держится по onStart/onStop экрана, а не по его уничтожению: с
   *  Android 12 «назад» на главном экране приложение не закрывает, а сворачивает, и экран не
   *  уничтожается почти никогда — выгрузка, завязанная на это, не наступала. */
  volatile boolean uiVisible = false;
  public void setUiVisible(boolean v) { uiVisible = v; if (v) main.removeCallbacks(idleStop); else scheduleIdleStop(); }
  final Runnable idleStop = () -> {
    if (uiVisible || vadMode || (store != null && store.running()) || updateBusy || cloudBusy) return;
    log("💤 приложение свёрнуто, микрофон выключен — останавливаюсь и отдаю память");
    tsv("idle_stop");
    exitAfterStop = true;
    stopForeground(true); stopSelf();
  };
  /** Завершить процесс после остановки. Освобождённые модели распределитель памяти системе не
   *  возвращает: на Redmi после выгрузки оставалось 186 МБ в памяти и ещё 543 МБ нативной кучи в
   *  сжатой подкачке, а попросить распределитель отдать их из Java нельзя. Всё состояние уже на
   *  диске, экрана нет — процессу незачем жить. Только для ухода по бездействию и смахивания, не
   *  для кнопки «Стоп»: экран в этот момент может быть открыт. */
  volatile boolean exitAfterStop = false;
  /** Свернули — минута; погас экран — десять минут: пауза между фразами с погасшим экраном не
   *  должна стоить пятнадцати секунд перезагрузки моделей. Слушает — не выгружаемся вовсе. */
  void scheduleIdleStop() {
    main.removeCallbacks(idleStop);
    if (uiVisible || vadMode) return;
    boolean screenOn = true;
    try { screenOn = getSystemService(PowerManager.class).isInteractive(); } catch (Throwable ignore) {}
    main.postDelayed(idleStop, screenOn ? IDLE_STOP_MS : IDLE_STOP_SCREEN_OFF_MS);
  }
  public void setListener(Listener l) {
    // Во время загрузки — onEarly: кнопки тусклые, но работают; onReady придёт в конце loadAll.
    listener = l; if (l != null && eng != null && !loading) main.post(l::onReady); else if (l != null && loading) main.post(l::onEarly);
    setUiVisible(l != null);
    // Экран мог подключиться после проверки моделей при старте — отдаём ему итог сразу.
    if (l != null && store != null) { ModelStore.State st = store.state(); main.post(() -> l.onModels(st)); }
    if (l != null) { String u = updateState; main.post(() -> l.onUpdate(u)); }
    if (l != null && lastStatus != null) { String st = lastStatus; main.post(() -> l.onStatus(st)); }
    pushBusy();
  }

  // ---- что приложение делает прямо сейчас: полоса на экране разговора
  /** Виды работы по важности: живой перевод, уточнитель, облако, модели. Экран показывает
   *  главную из идущих — живой перевод важнее фонового уточнения, уточнение важнее облака.
   *  Раньше снаружи не было видно ничего: сырой перевод появлялся, а потом через десяток секунд
   *  молча менялся на уточнённый — или не менялся, и было не понять, ждать ли. */
  static final String[] BUSY_ORDER = {"load", "live", "refine", "cloud", "models"};
  final Map<String, Object[]> busyNow = new java.util.concurrent.ConcurrentHashMap<>();   // вид → {подпись, сделано, всего}
  void busy(String kind, String what, int done, int total) {
    if ("live".equals(kind)) liveAt = System.currentTimeMillis();   // для затишья (quietFor): и начало, и конец
    if (what == null) { if (busyNow.remove(kind) == null) return; }
    else busyNow.put(kind, new Object[]{what, done, total});
    // В машинный журнал: по нему видно, сколько длится каждая стадия, и стенд сверяет порядок.
    if (!"models".equals(kind)) tsv("busy", kind, what == null ? "-" : what, "" + done, "" + total);
    pushBusy();
  }
  void pushBusy() {
    final Listener l = listener; if (l == null) return;
    Object[] top = null; String kind = null;
    for (String k : BUSY_ORDER) { top = busyNow.get(k); if (top != null) { kind = k; break; } }
    final Object[] t = top; final String kd = kind;
    main.post(() -> { if (t == null) l.onBusy(null, null, 0, 0); else l.onBusy(kd, (String) t[0], (Integer) t[1], (Integer) t[2]); });
  }
  /** Что слушаем. Ни одна кнопка не нажата — микрофон отпускается совсем: приложение не должно
   *  держать вход и гореть точкой записи, когда его не просили слушать.
   *  Обе нажаты — направление выбирается по языку каждой реплики. Одна — только её язык,
   *  остальное отбивается проверкой языка, как и раньше. */
  public void setListen(boolean pt, boolean ru) {
    listenPt = pt; listenRu = ru;
    autoLang = pt && ru;
    fixedDir = (pt && ru) || (!pt && !ru) ? null : (pt ? "pt2ru" : "ru2pt");
    boolean on = pt || ru;
    getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("lpt", pt).putBoolean("lru", ru).apply();
    setVad(on);
    if (!on) cardsSoon(true);                  // разговор кончился — «Слова» пересчитаются в затишье
    log(!on ? "⏹ не слушаю, микрофон отпущен"
            : (pt && ru ? "▶ слушаю оба языка, направление по реплике"
                        : "▶ слушаю только " + (pt ? "португальский" : "русский")));
  }
  public void setVad(boolean on) { vadMode = on; if (!on) scheduleIdleStop();
    getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("vad", on).apply();   // START_STICKY поднимает сервис с vadMode=false
    vadReset = true;                                    // сделает поток нарезки перед следующим кадром
    if (on) listenLiveReset = true;
    if (on && !capturing) { capturing = true; startCapture(); energyTick(); }
    else if (!on) { energyTick(); capturing = false; }    // поток сам выйдет и отпустит микрофон
    notify(L.t(on ? "Слушаю…" : "Микрофон выключен")); }
  /** Последняя секунда слушания (кадры до усиления) — подпор удержания: модели нужен настоящий звук комнаты перед
   *  фразой, а удержание начиналось с нажатия, без него (results/2026-10-08-asr-review.md: на корпусе без подпора
   *  WER 4,0 / 4,0 %, с секундой комнаты 2,5 / 2,2). */
  final ArrayDeque<float[]> ring = new ArrayDeque<>(); volatile long ringAt = 0;
  void ringPut(float[] c) { synchronized (ring) { ring.addLast(c.clone()); while (ring.size() > 31) ring.removeFirst(); ringAt = System.currentTimeMillis(); } }
  /** Сколько отсчётов удержания пришло из подпора — они не речь человека. */
  volatile int pttPreN = 0;
  /** Озвучка на паузе из-за удержания: с какого момента (0 — не на паузе). */
  long holdPausedAt = 0;
  public void pttStart(String dir) {
    long now = System.currentTimeMillis();
    // Подпор — только если микрофон слушал только что; у записи стенда (micfile) подпора нет, она начинается с нуля сама.
    synchronized (pttBuf) { pttBuf.clear(); pttPreN = 0;
      if (micFile == null) synchronized (ring) { if (now - ringAt < 2000) for (float[] c : ring) { pttBuf.add(c); pttPreN += c.length; } } }
    holdPause(now);                                   // озвучка на паузе: иначе в запись попадает голос приложения
    // Фон комнаты от слушания — начало своего фона удержания; у записи стенда фон свой, не комнаты.
    micFilePos = 0; pttRoomDb = micFile != null ? Double.NaN : room();
    pttLive.reset(); pttLive.seed(pttRoomDb); liveQ = -1; liveSpeech = false; levelDb = -120;
    pttDir = dir; recording = true;
    // Удержание принимает любой язык: на время записи снимаем закрепление от кнопок.
    pttFixed = fixedDir; pttAuto = autoLang; fixedDir = null; autoLang = true;
    ensureCapture();                                  // удержание само открывает микрофон
    log("● запись " + dir + (pttPreN > 0 ? String.format(Locale.ROOT, " · подпор %.1f с из слушания", pttPreN / 16000.0) : ""));
  }
  /** Нажали FALAR, пока звучит перевод: дорожка на паузу (владелец 08.10: «озвучку на паузу надо»). */
  void holdPause(long now) {
    AudioTrack tr = track;
    if (tr == null || !(writingSpeech || now < playEndMs)) return;
    try { tr.pause(); } catch (Throwable e) { return; }
    holdPausedAt = now;
    tsHold = tsD; tsD = Double.NaN; phraseFrame0 = Math.max(phraseFrame0, lastFt);   // как у паузы перебивания: метки дорожки на паузе стоят
    log("🔊 озвучка на паузе: нажата FALAR");
  }
  /** Отпустили FALAR. Говорили — недоигранное вон, как при подтверждённом перебивании: собеседник уже слушает ответ;
   *  только тыкнули — озвучка продолжается с того же места. */
  void holdRelease(boolean spoke) {
    if (holdPausedAt == 0) return;
    long now = System.currentTimeMillis(), d = now - holdPausedAt; holdPausedAt = 0;
    AudioTrack tr = track;
    if (spoke) {
      bargeStop = true;
      try { if (tr != null) { tr.pause(); tr.flush(); } } catch (Throwable e) {}
      muteUntil = now; playEndMs = now; spokenPtEnd = Math.min(spokenPtEnd, now);
      bargeExec.submit(() -> { synchronized (tts) { if (bargeStop && !writingSpeech) hush(); } });
      log("🔊 озвучка снята: сказали фразу кнопкой");
    } else {
      try { if (tr != null) tr.play(); } catch (Throwable e) {}
      if (writingSpeech) pausedMs += d; else { playEndMs += d; if (muteUntil != Long.MAX_VALUE && muteUntil > now - d) muteUntil += d; }
      log(String.format(Locale.ROOT, "🔊 озвучка продолжается после паузы %d мс", d));
    }
  }
  public void pttStop() {
    recording = false;
    fixedDir = pttFixed; autoLang = pttAuto;          // вернуть режим, заданный кнопками
    if (!micWanted()) stopCapture();                  // отпустили — микрофон снова закрыт
    final float[] raw; synchronized (pttBuf) { int n = 0; for (float[] c : pttBuf) n += c.length; raw = new float[n]; int o = 0; for (float[] c : pttBuf) { System.arraycopy(c, 0, raw, o, c.length); o += c.length; } }
    final String d = pttDir;
    final int held = raw.length - pttPreN;            // без подпора из слушания
    holdRelease(held >= 8000);                        // полсекунды — говорили; меньше — тык
    if (held < 1600) { log("● отпустили сразу — записи нет"); return; }   // пустой звук ронял распознаватель исключением
    if (Telemetry.collect && !standNow()) tele.hold();
    // Подпора из слушания не было (микрофон открылся по нажатию): перед фразой — её же самые тихие 300 мс, настоящий
    // звук этой комнаты вместо резкого старта (на корпусе: 4,0 / 4,0 → 3,0 / 2,7 %; секунда слушания даёт 2,5 / 2,2).
    final float[] all = pttPreN > 0 ? raw : Gain.withLead(raw, 16000 * 3 / 10);
    // Чувствительность с ограничителем — на всю фразу разом, тем же Gain, что у прослушивания;
    // в авто — ровно столько, чтобы речь этой фразы легла на TARGET_DB.
    final Gain g = new Gain(16000); g.limit = limiterOn; final double bg = pttRoomDb;
    if (autoOn()) { double sp = Gain.speechFloor(all, bg)[0]; g.db = Double.isNaN(sp) ? 0 : clampAuto(TARGET_DB - sp); } else g.db = micGain();
    final Gain.Stats st = new Gain.Stats(); g.apply(all, all.length, st);
    // «Скажите сами»: звук — не реплика, а попытка сказать фразу карточки (Practice)
    final String pt = practiceTarget; final PracticeDone pcb = practiceCb; practiceTarget = null; practiceCb = null;
    if (pt != null) { worker.submit(() -> practiceRun(pt, all, pcb)); return; }
    // Фраза кнопкой — голос того, кто её сказал (Voices): отпечаток считается рядом с распознаванием,
    // а в голоса разговора ложится, когда реплика принята. Тот же звук после усиления, что слышит и
    // слушание: слепок и сегменты сравниваются в одном тракте.
    // Удержание всегда определяет язык по сказанному. Раньше здесь вызывался вариант, берущий
    // режим из полей: при выключенных кнопках слушания autoLang=false, направление оставалось
    // ru2pt, и сказанное по-португальски отбивал языковой фильтр — «не похоже на русский».
    if (isEarly()) {                                  // удержали во время загрузки: распознаём сразу, переводим за ней
      final Inbox in = inbox; final File saved = in == null ? null : in.put("ptt", System.currentTimeMillis(), d, all);
      // голос — уже после загрузки: отпечатка до неё нет, а фраза кнопкой должна лечь в голоса разговора
      submitHeard(d, all, saved, h -> { Who w = voicesOn() ? new Who(spkExec.submit(() -> spk.embed(all, 16000)), false) : null;
        hear(Gain.speechFloor(all, bg + g.db), st, g.db); segDb = db(rms(all, all.length)); segNoiseDb = segFloorDb; process(d, all, 16000, true, w, h); });
      return;
    }
    final Who who = voicesOn() ? new Who(spkExec.submit(() -> spk.embed(all, 16000)), false) : null;
    submitPhrase(() -> { hear(Gain.speechFloor(all, bg + g.db), st, g.db); segDb = db(rms(all, all.length)); segNoiseDb = segFloorDb; process(d, all, 16000, true, who); });
  }

  /** Удержание, каждый кадр: уровень для кольца (с учётом ручного усиления) и как слышно (liveQ) —
   *  по речи с начала удержания: её уровню, с которым она дойдёт до распознавания (в авто — после
   *  подстройки к TARGET_DB), и запасу над фоном. */
  void level(float[] c, int n, double gainDb) {
    float peak = 0; for (int k = 0; k < n; k++) peak = Math.max(peak, Math.abs(c[k]));
    double r = db(rms(c, n));
    levelDb = (float) Math.max(Math.min(0, r + gainDb), levelDb - 1.5); levelOver = peak >= Gain.OVER; levelAt = System.currentTimeMillis();
    pttLive.frame(r);
    double s = pttLive.speechDb();
    liveQ = (float) pttLive.q(autoOn() ? s + clampAuto(TARGET_DB - s) : s + gainDb);
    liveSpeech = pttLive.voiced();
  }

  /** Как слышно фразу: речь и фон по ней самой (sf — Gain.speechFloor), перегруз входа и работа
   *  ограничителя — в машинный журнал at.tsv и строкой в журнал. На экране слов нет: там цвет. */
  void hear(double[] sf, Gain.Stats st, double gainDb) {
    segGainDb = gainDb; segSpeechDb = sf[0]; segFloorDb = sf[1];
    segOverPct = st.overPct(); segLimPct = st.limitedPct(); segCutPct = st.cutPct();
    Hearing h = Hearing.of(sf[0], sf[1], segOverPct, gainDb, autoOn());
    log("🎚 " + h.text + (Double.isNaN(sf[0]) ? "" : String.format(Locale.ROOT, " · речь %.0f, фон %.0f dBFS, усиление %+.0f дБ%s",
        sf[0], sf[1], gainDb, segLimPct > 0 ? String.format(Locale.ROOT, ", ограничитель %.2f %%", segLimPct) : "")));
  }
  volatile String pttFixed = null; volatile boolean pttAuto = true;
  /** Отпечатки голоса — своим потоком с фоновым приоритетом и одним ядром ORT (Speaker), рядом с
   *  распознаванием: перевод главнее (владелец 01.10: «флоу скорости не должен нас покидать»). Журнал
   *  испытания владельца 01.10 (два человека, 26 реплик, 5 облачных пересмотров): слушание ждало
   *  отпечаток 0 мс на каждой фразе, отпечаток — 0,3–1,4 с. Поток один, задачи — по очереди: голос фразы
   *  кнопкой (enrollLater) ждёт свой отпечаток, поставленный в очередь раньше, и дождётся его. */
  final ExecutorService spkExec = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignore) {}
    r.run(); }, "voiceprint"));
  /** Сколько слушание ждёт отпечаток после распознавания. Обычно он готов раньше (на стенде ждал 0 мс);
   *  не успел — фраза переводится без номера голоса, а не теряется: разговор важнее фильтра. */
  static final long PRINT_WAIT_MS = 15_000;
  /** Отпечаток фразы, который считается рядом с распознаванием. listen — сегмент слушания: решение
   *  «голос разговора или чужой» принимается после распознавания и до перевода (processText);
   *  иначе — фраза кнопкой FALAR: её голос ложится в разговор уже после того, как перевод на экране и
   *  звучит (enrollLater), — шум, отбитый проверкой языка, голосом не становится. */
  static final class Who {
    final java.util.concurrent.Future<float[]> print; final boolean listen; final long t0 = System.nanoTime();
    /** Звук сегмента слушания — для окон, если в нём двое подряд. */
    final float[] seg;
    /** Голос уже решён: кусок сегмента, разрезанного по голосам (splitSeg). */
    final String n;
    /** Слушание: речь над фоном, дБ (segDb − segNoiseDb на момент нарезки); NaN — фон неизвестен. */
    final double snr;
    Who(java.util.concurrent.Future<float[]> print, boolean listen) { this(print, listen, null, Double.NaN); }
    Who(java.util.concurrent.Future<float[]> print, boolean listen, float[] seg, double snr) { this.print = print; this.listen = listen; this.seg = seg; n = null; this.snr = snr; }
    Who(String n) { print = null; listen = true; seg = null; this.n = n; snr = Double.NaN; }
    /** Речь чёткая: незнакомый голос всё равно переводится (Voices.CLEAR_DB, владелец 05.11). */
    boolean clear() { return snr >= Voices.CLEAR_DB; }
  }
  /** Голоса разговора работают: модуль включён, модель поднята, разговоры открыты. */
  boolean voicesOn() { Speaker s = spk; return s != null && s.ready && chats != null; }
  /** Строка журнала о голосе фразы: новый он или узнан, и с каким косинусом. */
  static String voiceNote(Voices.Voice v, Voices.Match m, boolean isNew) {
    if (isNew) return "новый голос: " + Voices.label(v) + " (" + v.lang + ")"
        + (m.v == null ? "" : String.format(Locale.ROOT, " · ближе всех «%s» — %.2f", Voices.label(m.v), m.score));
    return String.format(Locale.ROOT, "голос узнан: %s · %.2f · фраз в слепке %d", Voices.label(v), m.score, v.k);
  }
  /** Правка разговора по одной реплике. После неё рабочая история пересобирается из разговора:
   *  иначе выброшенная фраза осталась бы в контексте уточнителя и в подсказках — то есть ровно
   *  там, ради чего её и выбрасывали. */
  public boolean dropTurn(int idx) {
    if (chats == null) return false;
    boolean wasLast = idx == chats.size() - 1;
    if (!chats.deleteTurn(idx)) return false;
    if (wasLast) forgetLast();         // «запомнить» и повтор озвучки не должны цепляться за удалённую фразу
    sayQ.clear();                      // иначе удалённая реплика всё равно прозвучит из очереди
    rebuildHistory(); log("✂ реплика " + (idx + 1) + " удалена из разговора");
    return true;
  }
  /** Удаление разговора — через службу, потому что удалить файл мало. Рабочая история, очередь
   *  озвучки и «последняя реплика» для пина живут в памяти: без их сброса удалённые реплики
   *  продолжали уходить в контекстный уточнитель, в облако и в закрепление — при том что диалог
   *  удаления обещает «Удаление окончательное». */
  public boolean dropChat(long id) {
    if (chats == null || !chats.delete(id)) return false;
    if (chats.current != id) { /* удалили не тот, в котором сидим — память трогать незачем */ }
    sayQ.clear(); rebuildHistory();
    lastSrc = null; lastDst = null; lastDir = null; lastDoubt = null;
    return true;
  }
  /** Последняя реплика ушла из разговора: указатели для пина и очереди озвучки больше не её. */
  void forgetLast() { lastSrc = null; lastDst = null; lastMaskedSrc = null; lastMaskedDst = null; lastSlots = new ArrayList<>(); lastAt = 0; lastDoubt = null; }
  public boolean moveTurn(int idx, long to) {
    if (chats == null) return false;
    boolean wasLast = idx == chats.size() - 1;
    if (!chats.moveTurn(idx, to)) return false;
    if (wasLast) forgetLast();
    rebuildHistory(); log("↗ реплика " + (idx + 1) + " перенесена в разговор " + to);
    return true;
  }
  void rebuildHistory() {
    synchronized (history) {
      history.clear(); turnNo = 0;
      for (String[] t : chats.tail(12)) history.add(new Turn(++turnNo, t[0], t[1], t[2], Long.parseLong(t[3])));
    }
  }
  /** Смена разговора: счётчики интервалов и отметка локального разбора относятся к разговору. */
  void resetPassCounters() { sinceLocal = 0; sinceCloud = 0; cloudBackoff = 1; cloudSkipLogged = false; lastLocalAt = 0; lastAt = 0; lastCloudAt = 0; }

  /** Забыть голоса текущего разговора: слепок — биометрия человека, и стереть его можно всегда. */
  public int forgetVoices() {
    int n = chats == null ? 0 : chats.clearVoices();
    log("🎤 голоса разговора забыты: " + n + " — слушание снова ждёт фразу кнопкой FALAR");
    Listener l = listener; if (l != null) main.post(l::onHistory);
    return n;
  }
  /** Имя голоса от человека: автоматика его больше не меняет; пустое — снова «собеседник N». */
  public boolean nameVoice(int n, String name) {
    if (chats == null || !chats.nameVoice(n, name, "user")) return false;
    log("🎤 собеседник " + n + (name == null || name.trim().isEmpty() ? " — снова без имени" : " — «" + name.trim() + "»"));
    Listener l = listener; if (l != null) main.post(l::onHistory);
    return true;
  }
  /** Добавить своё слово: «Copacabana Palace» или «Copacabana Palace = Копакабана Палас». */
  public String addWord(String raw) {
    if (words == null || raw == null || raw.trim().isEmpty()) return "пусто";
    String[] p = raw.split("\\s*=\\s*", 2);
    String a = p[0].trim(), b = p.length > 1 ? p[1].trim() : "";
    boolean aRu = a.matches(".*[А-Яа-яЁё].*");
    String pt = aRu ? b : a, ru = aRu ? a : b;
    words.add(pt, ru);
    WordList.Entry e = words.entries.get(words.entries.size() - 1);
    String m = "📝 добавлено: " + e.pt + " ↔ " + e.ru + " · " + words.stats();
    log(m); return m;
  }
  /** Нарезка по очищенному звуку. По умолчанию auto — «только при шуме» (DenoiseGate, владелец 02.10):
   *  фон комнаты не ниже −48 dBFS две секунды (на 3 дБ громче — полсекунды) — шумодав GTCRN включается и
   *  детектор речи слышит очищенный звук; ниже на 3 дБ десять секунд — выключается; фон-музыка шумодав не
   *  включает. Ступени: 1 — только порог (как до 03.10, по умолчанию −44); 2 — порог −48, музыка, быстрое
   *  включение; 3 — то же, а в тишине детектор слышит дешёвый фильтр Винера (Wiener): там silero v4 не
   *  признаёт речью голоса отдельных людей. Распознавание — всегда по исходному куску.
   *  Стенд --es vaddenoise: raw — как раньше, без шумодава (так меряют базу); dn — детектор, порог по энергии
   *  и его фон по очищенному; dn_sil — детектор по очищенному, порог по исходному; auto[:T] — ступень по
   *  умолчанию со своим порогом; auto1|auto2|auto3[:T] — ступень явно, для сравнения. Стенд не сохраняется:
   *  перезапуск — снова auto. Замеры — results/2026-10-02-vad-denoise.md, results/2026-10-03-noise-detect.md. */
  static final int VADDN_LEVEL = 3;
  volatile String vadDn = "auto"; volatile double vadDnGate = DenoiseGate.DEFAULT_T; volatile int vadDnLevel = VADDN_LEVEL;
  String vadDnLine() {
    String m = vadDn;
    if (m.equals("auto") && !mod(Modules.DENOISE)) return "🔇 нарезка по исходному звуку: модуль «Шумоподавление» выключен";
    return "🔇 нарезка " + (m.equals("raw") ? "по исходному звуку" : m.equals("auto")
        ? String.format(Locale.ROOT, "по очищенному только при шуме: фон не ниже %.0f dBFS%s (распознавание — по исходному)", vadDnGate,
            vadDnLevel == 1 ? ", первая версия — только порог" : vadDnLevel == 2 ? ", кроме музыки" : ", кроме музыки; в тишине — фильтр Винера")
        : "по очищенному: " + m + " (распознавание — по исходному)");
  }
  public void setVadDenoise(String v) {
    String m = v == null ? "raw" : v.trim();
    if (m.equals("0") || m.equals("off")) m = "raw";
    if (m.startsWith("auto")) {
      char c = m.length() > 4 ? m.charAt(4) : ':';
      int level = c >= '1' && c <= '3' ? c - '0' : VADDN_LEVEL;
      String rest = m.substring(c >= '1' && c <= '3' ? 5 : 4);
      double t = level == 1 ? -44 : DenoiseGate.DEFAULT_T;
      if (rest.startsWith(":")) { try { t = Double.parseDouble(rest.substring(1)); } catch (NumberFormatException e) { log("🔇 нарезка: порог «" + rest.substring(1) + "» не число"); return; } }
      else if (!rest.isEmpty()) { log("🔇 нарезка: не знаю «" + v + "» — raw, dn, dn_sil, auto[1|2|3][:порог]"); return; }
      vadDnGate = t; vadDnLevel = level; m = "auto";
    }
    if (!m.equals("raw") && !m.equals("dn") && !m.equals("dn_sil") && !m.equals("auto")) { log("🔇 нарезка: не знаю «" + v + "» — raw, dn, dn_sil, auto[1|2|3][:порог]"); return; }
    vadDn = m; log(vadDnLine());
    tsv("vaddn", m.equals("auto") ? "auto" + vadDnLevel : m, m.equals("auto") ? "" + vadDnGate : "");
  }
  public void setDenoise(boolean on) { if (eng != null) { eng.denoiseOn = on && eng.denoiser != null; log("🔇 шумоподавитель " + (eng.denoiseOn ? "включён" : "выключен")); } }
  /** Знаков на токен — на образцах обоих языков, берётся меньшее: русский дробится мельче.
   *  Бюджет контекста считается от этого числа, а не от догадки. */
  static final String CPT_PT = "Olha, o carro chegou ontem com um barulho estranho na frente, e quando a gente levantou vimos que a correia dentada estava muito gasta. Se ela arrebentar com o motor ligado, o conserto fica muito mais caro, entao a recomendacao e trocar agora mesmo.";
  static final String CPT_RU = "Хорошо, я понял про ремень. Скажите, а насколько это срочно? У меня в субботу поездка за город, почти четыреста километров в одну сторону, и мне совсем не хочется, чтобы машина встала посреди трассы.";
  void measureCpt(Llm l) {
    try {
      double pt = Brief.measured(CPT_PT.length(), l.tokens(CPT_PT)), ru = Brief.measured(CPT_RU.length(), l.tokens(CPT_RU));
      llmCpt = Math.min(pt, ru);
      log(String.format(Locale.ROOT, "🧠 токенизатор: %.2f знака на токен по-португальски, %.2f по-русски — фон до %d знаков",
          pt, ru, Math.min(Brief.FRESH_CHARS, Brief.budget(llmCpt, 0, 0, 0))));
    } catch (Throwable e) { log("🧠 токенизатор не ответил, считаю с запасом: " + e); }
  }
  /** Фон для уточнителя: реплики из рабочей истории, кроме разбираемой, на языке исходника,
   *  от старых к новым. Отбор по бюджету — в Brief. */
  List<String> backgroundLines(Turn[] h, int idx) {
    String src = h[idx].dir.substring(0, 2); List<String> r = new ArrayList<>();
    for (int i = 0; i < h.length; i++) { if (i == idx) continue; String text = h[i].dir.substring(0, 2).equals(src) ? h[i].asr : (h[i].refined != null ? h[i].refined : h[i].mt); if (text != null && !text.isEmpty()) r.add(text); }
    return r;
  }

  // ---------- модули ----------

  static final String PREF_MODULES = "modules";
  /** Какие модули знала версия, сохранившая выбор: по нему новый модуль включается у обновившегося один раз. */
  static final String PREF_KNOWN = "modules_known";
  /** Включённые модули (Modules). Выбор человека при установке или в «Системе» → «Модули». */
  public volatile Set<String> modules = new LinkedHashSet<>();
  /** Выбор уже сделан (или взят «как было» у обновившегося); до него — умолчания под телефон. */
  public volatile boolean modulesChosen = false;
  public boolean mod(String m) { return modules.contains(m); }
  /** Облако пригодно: модуль включён и ключ есть. */
  public boolean cloudReady() { return mod(Modules.CLOUD) && cloud != null && cloud.ready; }
  /** Голос есть: модуль «Озвучка» включён и голоса подняты. */
  public boolean voice() { Engine e = eng; return mod(Modules.TTS) && e != null && e.hasTts(); }
  /** Удалить файл или каталог целиком; сколько байт освободилось. */
  static long rmTree(File f) {
    if (!f.exists()) return 0;
    long n = 0; File[] k = f.isDirectory() ? f.listFiles() : null;
    if (k != null) for (File c : k) n += rmTree(c);
    else n += f.length();
    f.delete();
    return n;
  }
  /** Голоса озвучки, выбранные человеком («Настройки» → «Голоса»): имя голоса синтеза телефона по языку. */
  java.util.Map<String, String> chosenVoices() {
    SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE); java.util.Map<String, String> m = new java.util.HashMap<>();
    for (String l : SysTts.LANGS) { String v = sp.getString("tts_voice_" + l, null); if (v != null) m.put(l, v); }
    return m;
  }
  /** Скорость речи по языку, заданная человеком («Настройки» → «Скорость речи»). */
  java.util.Map<String, Float> chosenSpeeds() {
    SharedPreferences sp = getSharedPreferences("at", MODE_PRIVATE); java.util.Map<String, Float> m = new java.util.HashMap<>();
    for (String l : SysTts.LANGS) if (sp.contains("tts_speed_" + l)) m.put(l, TtsVoices.speed(sp.getFloat("tts_speed_" + l, 1f)));
    return m;
  }
  /** Скорость речи языка: у поднятого синтеза — та, с которой он говорит; до загрузки — из настроек. */
  public float ttsSpeed(String lang) {
    SysTts s = sysTts();
    return s != null ? s.speed(lang) : TtsVoices.speed(getSharedPreferences("at", MODE_PRIVATE).getFloat("tts_speed_" + lang, 1f));
  }
  /** Номер последней смены скорости: пробную фразу говорит только последняя — ползунок двигали несколько раз подряд. */
  final java.util.concurrent.atomic.AtomicInteger speedSeq = new java.util.concurrent.atomic.AtomicInteger();
  /** Сменить скорость речи языка («Скорость речи», 0,5–2×) и произнести пробную фразу с ней. Действует с ближайшей
   *  фразы; озвученное раньше из кэша фраз (Phrasebook) сбрасывается — оно звучало бы с прежней скоростью. */
  public void setTtsSpeed(String lang, float x) {
    final float v = TtsVoices.speed(x);
    getSharedPreferences("at", MODE_PRIVATE).edit().putFloat("tts_speed_" + lang, v).apply();
    SysTts s0 = sysTts(); if (s0 != null) s0.setSpeed(lang, v);
    final int my = speedSeq.incrementAndGet();
    worker.submit(() -> {
      if (my != speedSeq.get()) return;                  // ползунок двинули ещё раз — пробную фразу скажет последняя смена
      SysTts s = sysTts();
      if (s == null) { log("🔊 скорость " + lang + ": " + TtsVoices.speedLabel(v) + " — с загрузкой синтеза"); return; }
      s.setSpeed(lang, v); voiceTag();
      double sec = 0;
      try { sec = speakOut(lang, sample(lang)); } catch (Throwable t) { log("🔊 " + t); }
      log(String.format(Locale.ROOT, "🔊 скорость %s: %s (синтезу %d %%) · пробная фраза %.2f с звука", lang, TtsVoices.speedLabel(v),
          (int) (TtsVoices.engineRate(s.engine, v) * 100), sec));
      Listener l = listener; if (l != null) main.post(l::onModules);
    });
  }
  /** Пробная фраза голоса и скорости — её произносит выбранный голос или новая скорость. */
  static String sample(String lang) { return "ru".equals(lang) ? "Здравствуйте! Так звучит перевод." : "Olá! É assim que soa a tradução."; }
  /** Синтез телефона, если поднят. */
  public SysTts sysTts() { Engine e = eng; return e == null ? null : e.sys; }
  /** Сменить голос языка и произнести им пробную фразу (выбор в «Голосах»). */
  public void setTtsVoice(String lang, String name) {
    getSharedPreferences("at", MODE_PRIVATE).edit().putString("tts_voice_" + lang, name).apply();
    worker.submit(() -> {
      SysTts s = sysTts(); if (s == null) return;
      synchronized (tts) { s.setVoice(lang, name); }
      voiceTag(); log("🔊 голос " + lang + ": " + s.voiceName(lang));
      try { speakOut(lang, sample(lang)); } catch (Throwable t) { log("🔊 " + t); }
      Listener l = listener; if (l != null) main.post(l::onModules);
    });
  }
  /** Голоса языка нет на телефоне: перевод на экране, подсказка — раз за запуск на язык. */
  final java.util.Set<String> noVoiceSaid = java.util.concurrent.ConcurrentHashMap.newKeySet();
  void noVoice(String lang) {
    if (!noVoiceSaid.add(lang)) return;
    SysTts s = sysTts();
    String why = s == null ? L.t("синтез речи телефона не поднялся") : s.missing.getOrDefault(lang, "");
    hint(L.f("🔇 нет голоса для языка %s (%s) — «Настройки» → «Голоса»", "ru".equals(lang) ? L.t("русский") : L.t("португальский"), L.t(why)));
    log("🔇 голоса " + lang + " нет: " + why + " — перевод только на экране");
  }
  /** Кэш озвученных фраз — под нынешние голоса: звук прежнего голоса (или Piper до 0.38) из кэша не играет. */
  void voiceTag() {
    SysTts s = sysTts(); Phrasebook p = pb;
    if (p != null && s != null) p.audioVoice(s.engine + "|" + s.voiceName("ru") + "|" + s.voiceName("pt")
        + String.format(Locale.ROOT, "|%.1f|%.1f", s.speed("ru"), s.speed("pt")));
  }
  /** Голоса ещё грузятся (loadTtsLate): перевод не ждёт их, а встаёт в очередь озвучки. */
  boolean ttsSoon() { return ttsLoading && mod(Modules.TTS) && eng != null; }
  long totalRam() {
    try { ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo(); getSystemService(ActivityManager.class).getMemoryInfo(mi); return mi.totalMem; }
    catch (Throwable t) { return 0; }
  }
  String modulesLine() {
    StringBuilder b = new StringBuilder();
    for (String m : Modules.CHOICE) if (mod(m)) b.append(b.length() > 0 ? ", " : "").append(Modules.title(m));
    return b.length() == 0 ? "только перевод речи" : b.toString();
  }
  /** Что докачивается — по модулям: «📷 Чтение снимков 17,8 МБ, 🔊 Озвучка перевода 134,8 МБ». */
  String whatFetch(List<ModelStore.Item> items) {
    Map<String, Long> by = new LinkedHashMap<>();
    for (ModelStore.Item it : items) by.merge(it.module, it.size, Long::sum);
    StringBuilder b = new StringBuilder();
    for (Map.Entry<String, Long> e : by.entrySet()) b.append(b.length() > 0 ? ", " : "").append(Modules.title(e.getKey())).append(' ').append(ModelStore.mb(e.getValue())).append(" МБ");
    return b.toString();
  }
  void setModules(Set<String> s, String why) {
    modules = new LinkedHashSet<>(s); store.modules = storeModules(); modulesChosen = true; autoFetchTried = false;
    getSharedPreferences("at", MODE_PRIVATE).edit().putString(PREF_MODULES, Modules.join(modules)).putString(PREF_KNOWN, String.join(",", Modules.CHOICE)).apply();
    log("🧩 модули (" + why + "): " + modulesLine());
    worker.submit(store::summarize);                   // сверка может читать файлы — не на экранном потоке
  }

  /** Экран первого запуска: выбранные модули — и одной загрузкой обязательное и их файлы. */
  public void setupModules(Set<String> chosen) {
    setModules(chosen, "выбор при установке");
    worker.submit(() -> {                              // план сверяет лежащее — не на экранном потоке
      List<ModelStore.Item> need = store.need(modules);
      if (need.isEmpty()) { loadAll(); return; }
      boolean ok = store.start(need, "core");
      log(ok ? "⬇ загрузка при установке: " + ModelStore.mb(sizeOf(need)) + " МБ — " + need.size() + " файлов" : "⬇ загрузка уже идёт");
    });
  }
  static long sizeOf(List<ModelStore.Item> l) { long b = 0; for (ModelStore.Item it : l) b += it.size; return b; }

  /** Включить или выключить модуль. Выключение только прячет модуль и отдаёт его память — файлы
   *  остаются (удаляются отдельно: removeUnusedModels). Включение подключает то, что уже скачано,
   *  и сразу докачивает недостающее. */
  public void setModule(String m, boolean on) {
    if (!Modules.CHOICE.contains(m) || mod(m) == on) return;
    Set<String> s = new LinkedHashSet<>(modules); if (on) s.add(m); else s.remove(m);
    setModules(s, (on ? "включён " : "выключен ") + Modules.title(m));
    worker.submit(() -> {
      try {
        if (on) {
          activate(m);
          List<ModelStore.Item> a = store.autos();
          if (!a.isEmpty() && !store.running()) { autoFetchTried = true; log("📦 докачиваю: " + whatFetch(a)); downloadModels(a, ModelStore.AUTO); }
        } else deactivate(m);
      } catch (Throwable t) { log("🧩 " + Modules.title(m) + ": " + t); }
      ModelStore.State st = store.state(); Listener l = listener;
      if (l != null) main.post(() -> { l.onModels(st); l.onModules(); });
    });
  }
  /** Подключить модуль, чьи файлы уже на месте. Облако и снимки — только проверка mod() на месте. */
  void activate(String m) {
    if (eng == null) return;
    switch (m) {
      case Modules.TTS: if (!eng.hasTts() && eng.loadTts()) { voiceTag(); log("🔊 озвучка подключена"); } break;
      case Modules.SPEAKER: if (spk == null || !spk.ready) { spk = new Speaker(modelsDir, true); if (spk.ready) log("🎤 отпечаток голоса подключён · голосов в разговоре: " + (chats == null ? 0 : chats.voices.size())); } break;
      case Modules.CORPUS: if (pb != null && pb.minedCount == 0 && new File(modelsDir, "phrasebook_tatoeba.tsv").exists()) pb.loadMined(new File(modelsDir, "phrasebook_tatoeba.tsv")); break;
      case Modules.DENOISE: log(vadDnLine()); break;
      case Modules.LLM:   // уточнитель на месте — контекст включается, если человек не выключал его сам
        if (contextMode || !hasLlm()) break;           // уже включён — второй строки в журнале не нужно
        if (!getSharedPreferences("at", MODE_PRIVATE).contains("ctx")) { log("🧠 уточнитель на месте — включаю контекст"); setContext(true, false); }
        else if (getSharedPreferences("at", MODE_PRIVATE).getBoolean("ctx", false)) setContext(true, false);
        break;
      default: break;
    }
  }
  /** Отдать память модуля: голоса, уточнитель, отпечаток голоса, корпус. Выбор человека
   *  о контексте («ctx») не трогается: включат модуль обратно — вернётся как был. */
  void deactivate(String m) {
    switch (m) {
      case Modules.TTS: sayQ.clear(); synchronized (tts) { if (eng != null) eng.releaseTts(); } log("🔇 озвучка выключена: перевод только на экране"); break;
      case Modules.LLM: contextMode = false; unloadLlm("модуль выключен"); break;
      case Modules.SPEAKER: { Speaker o = spk; spk = new Speaker(modelsDir, false); if (o != null) spkExec.submit(o::release); break; }
      case Modules.DENOISE: log(vadDnLine()); break;   // поток нарезки сам отпустит шумодав на следующем кадре
      case Modules.CORPUS: if (pb != null) pb.dropMined(); break;
      default: break;
    }
  }
  /** Сколько занимают на телефоне файлы выключенных модулей, байт. */
  public long unusedBytes() {
    long b = 0;
    for (String m : Modules.CHOICE) if (!mod(m)) for (ModelStore.Item it : store.items) if (m.equals(it.module)) b += onDisk(it);
    return b;
  }
  long onDisk(ModelStore.Item it) {
    if (!it.archive) { File f = new File(modelsDir, it.path); return f.isFile() ? f.length() : 0; }
    long b = 0; for (String[] c : it.check) { File f = new File(modelsDir, c[0]); if (f.isFile()) b += f.length(); } return b;
  }
  /** «Удалить неиспользуемые модели»: файлы выключенных модулей. Отдельной кнопкой, а не при
   *  выключении — решение владельца 28.09: выключенный модуль включается обратно без загрузки. */
  public void removeUnusedModels() {
    worker.submit(() -> {
      if (store.running()) { log("🧩 идёт загрузка моделей — удаление после неё"); return; }
      long freed = 0;
      for (String m : Modules.CHOICE) if (!mod(m)) freed += store.remove(m);
      log("🧩 удалены модели выключенных модулей: освобождено " + ModelStore.mb(freed) + " МБ");
      ModelStore.State st = store.state(); Listener l = listener;
      if (l != null) main.post(() -> { l.onModels(st); l.onModules(); });
    });
  }

  /** Файл уточнителя на месте. */
  public boolean hasLlm() {
    if (!mod(Modules.LLM)) return false;                  // модуль выключен — уточнителя для приложения нет
    File[] gg = new File(getExternalFilesDir(null), "models/llm").listFiles((d, n) -> n.endsWith(".gguf"));
    return gg != null && gg.length > 0;
  }
  public void setContext(boolean on) { setContext(on, true); }
  /** remember=false — включение по умолчанию, а не выбор человека: в настройках ничего не пишем,
   *  чтобы «само включилось» не превратилось в «человек включил» и выключение осталось за ним. */
  public void setContext(boolean on, boolean remember) {
    if (remember) getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("ctx", on).apply();
    if (on && !hasLlm()) { contextMode = false; log(mod(Modules.LLM) ? "🧠 контекст выключен: файла уточнителя ещё нет — он докачивается сам" : "🧠 контекст выключен: модуль «Уточнитель» выключен («Система» → «Модули»)"); return; }
    contextMode = on;
    if (!on) { unloadLlm("контекст выключен"); log("🧠 контекст выключен"); return; }
    log("🧠 контекст включён — уточнитель поднимается на время разбора и уходит через " + LLM_IDLE_MS / 1000 + " с простоя");
  }

  /** Уточнитель по требованию. Держать его постоянно на телефоне с 8 ГБ нельзя: приложение с ним
   *  занимает 3,6 ГБ, и через 5–35 с после загрузки система каждый раз присылала критический сигнал
   *  памяти — при загрузке и обычной, и отображением файла (results/2026-09-28-memory.md). Так
   *  «тихо падали»: система убивала процессы без всякой ошибки. Теперь сервер поднимается перед
   *  проходом разбора, серия проходов подряд пользуется им же, а через 45 с простоя он выгружается. */
  static final long LLM_IDLE_MS = 45_000;
  /** Сколько памяти нужно сверх системного порога, чтобы поднять сервер: 1,25–1,5 ГБ по замеру. */
  static final long LLM_NEED = 1500L << 20;
  /** Порог в работе. Меняется только стендом (--es llmneed <МБ>) и живёт до перезапуска: чтобы
   *  проверить разбор на телефоне, где ядро и уточнитель вместе не помещаются. */
  volatile long llmNeed = LLM_NEED;
  final Runnable llmIdleUnload = () -> { if (!refineRunning && liveBusy.get() == 0) unloadLlm("простой " + LLM_IDLE_MS / 1000 + " с"); };
  void unloadLlm(String why) {
    main.removeCallbacks(llmIdleUnload);
    resumeLlm(true);                                   // на паузе сервер не услышал бы и просьбу завершиться
    liveLoadSaid = false;
    Llm l = llm; llm = null;
    if (l != null) { llmWorker.submit(l::stop); log("🧠 уточнитель выгружен: " + why); tsv("llm_unload", why); }
  }
  /** Хватит ли памяти поднять сервер, не загнав телефон в критическое состояние. Цифры системы
   *  пишутся в журнал при каждом решении: порог выведен из замера, и его нужно видеть. */
  boolean roomForLlm() {
    try {
      ActivityManager am = getSystemService(ActivityManager.class);
      ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo(); am.getMemoryInfo(mi);
      long spare = mi.availMem - mi.threshold;
      boolean ok = !mi.lowMemory && spare > llmNeed;
      tsv("llm_room", "" + (mi.availMem >> 20), "" + (mi.threshold >> 20), mi.lowMemory ? "low" : "", ok ? "ok" : "no");
      if (!ok) log("🧠 разбор отложен: свободно " + (mi.availMem >> 20) + " МБ при пороге системы " + (mi.threshold >> 20) + " МБ — уточнителю нужно ещё " + (llmNeed >> 20) + " МБ сверху");
      return ok;
    } catch (Throwable e) { return true; }
  }
  /** Поднять сервер, если его нет. Только на llmWorker. false — не поднят (нет памяти, файла, ошибка). */
  boolean ensureLlm() {
    if (!mod(Modules.LLM)) return false;
    if (llm != null && llm.ready) return true;
    if (!roomForLlm()) return false;
    try {
      File ld = new File(getExternalFilesDir(null), "models/llm"); File[] gg = ld.listFiles((d, n) -> n.endsWith(".gguf")); if (gg == null || gg.length == 0) { log("🧠 уточнителя нет — скачайте его в «Системе»"); return false; }
      File pick = gg[0]; for (File f : gg) if (f.getName().toLowerCase().contains("hy-mt")) pick = f;
      List<Integer> stray = Llm.strays();
      if (!stray.isEmpty()) {
        for (int pid : stray) android.os.Process.killProcess(pid);
        log("🧠 убил оставшийся от прошлого запуска llama-server (" + stray.size() + ") — он держал память и порт");
        Thread.sleep(500);
      }
      log("🧠 поднимаю уточнитель: " + pick.getName() + " …"); long t = System.nanoTime();
      Llm l = new Llm(getApplicationInfo().nativeLibraryDir, pick.getAbsolutePath(), new File(getExternalFilesDir(null), "llama-server.log").getAbsolutePath());
      l.loadMode = getSharedPreferences("at", MODE_PRIVATE).getString("llm_load", "mmap");
      if (!l.start(4)) { log("🧠 уточнитель не поднялся — подробности в llama-server.log"); return false; }
      llm = l; llmLoadedAt = android.os.SystemClock.elapsedRealtime(); log("🧠 LLM готов за " + (System.nanoTime() - t) / 1000000 + " мс");
      measureCpt(l);
      return true;
    } catch (Throwable e) { Log.e(TAG, "llm", e); log("🧠 ошибка LLM: " + e); return false; }
  }
  /** Состояние контекста при запуске. Раньше оно нигде не сохранялось, и переключатель каждый
   *  раз начинался выключенным — снаружи это выглядело как «само отключается». Выбор человека
   *  запоминается; если выбора не было, контекст включён, когда уточнитель скачан. */
  void restoreContext() {
    android.content.SharedPreferences pr = getSharedPreferences("at", MODE_PRIVATE);
    boolean has = hasLlm();
    if (!pr.contains("ctx")) {
      if (has) { log("🧠 уточнитель на месте — контекст включён"); setContext(true, false); }
      return;
    }
    boolean want = pr.getBoolean("ctx", false);
    if (want && !has) { log("🧠 контекст был включён, но уточнителя нет — выключен"); contextMode = false; return; }
    if (want) setContext(true, false);
  }
  static final String SYS = "You are a professional interpreter for a conversation between Brazilian Portuguese and Russian speakers. Each numbered turn shows the speaker's language in brackets, the raw speech-recognition transcript (it may contain recognition errors) and a quick draft translation. Using the whole dialogue as context, produce the best translation of the LAST turn (Portuguese turns into Russian, Russian turns into Brazilian Portuguese), correcting obvious recognition errors from context. Also re-translate the PREVIOUS turn if the later context changes its meaning; otherwise keep it. Answer with exactly two lines and nothing else:\nPREV: <translation of the previous turn>\nLAST: <translation of the last turn>";
  /** После каждой реплики: считаем реплики с последнего разбора и запускаем локальный или облачный
   *  проход по интервалам из настроек. 0 — только по кнопке. Облако без сети пропускается без
   *  штрафа и догонит разговор, когда сеть вернётся: счётчик не сбрасывается. */
  void scheduleRefine() {
    sinceLocal++; sinceCloud++;
    if (contextMode && refineEvery > 0 && sinceLocal >= refineEvery) { sinceLocal = 0; kickLocal(); }
    if (cloudEvery > 0 && sinceCloud >= cloudEvery * cloudBackoff) {
      if (!cloudReady() || !cloudConsent()) {
        if (!cloudSkipLogged) { cloudSkipLogged = true; log("☁ автоматический пересмотр пропущен: " + (!mod(Modules.CLOUD) ? "модуль «Облако» выключен" : !cloudReady() ? "нет ключа" : "нет согласия на отправку разговора")); }
      } else if (!online()) {
        if (!cloudSkipLogged) { cloudSkipLogged = true; log("☁ автоматический пересмотр пропущен: нет сети — догонит, когда сеть вернётся"); }
      } else { cloudSkipLogged = false; sinceCloud = 0; cloudReview(false); }
    }
  }
  void kickLocal() {
    if (!contextMode) return;
    refinePending = true; if (!refineRunning) llmWorker.submit(this::refineLoop);   // сервер поднимет сам проход
  }
  static String langName(String code) { return code.equals("ru") ? "Russian" : "Portuguese (Brazil)"; }
  /** Контекст на языке исходника реплики t: pt-реплики как есть, ru-реплики — их перевод (и наоборот). */
  String background(Turn[] h, int idx, int from, int to) {
    String src = h[idx].dir.substring(0, 2); StringBuilder b = new StringBuilder();
    for (int i = from; i < to; i++) { if (i == idx) continue; String text = h[i].dir.substring(0, 2).equals(src) ? h[i].asr : (h[i].refined != null ? h[i].refined : h[i].mt); if (text != null && !text.isEmpty()) b.append(text).append('\n'); }
    return b.toString().trim();
  }
  String hyPrompt(String bg, String source, String tgt, String terms) {
    return (terms.isEmpty() ? "" : "Reference the following translations:\n" + terms + "\n") + "[Background Information]\n" + bg + "\nPlease translate the following text into " + langName(tgt) + ", taking the provided background information into consideration\n[Source Text]\n" + source;
  }
  /** Пары для terminology intervention: сначала свои слова, затем закреплённые пользователем.
   *  Сравнение нормализованное и по границам слов: пин хранится с сырым текстом, а parakeet теперь
   *  ставит русскому финальную точку, и простая подстрока перестаёт находиться. */
  /** Новый разговор — с другим человеком. Прежний остаётся на диске и открывается обратно;
   *  из него уходим, поэтому его переводы улучшаем задним числом. */
  public void newChat(String who) {
    if (chats == null) return;
    long left = chats.newChat(who);
    // Отложенная озвучка принадлежит прежнему разговору: произнести её новому собеседнику —
    // это отдать ему чужую реплику.
    int dropped = sayQ.size(); sayQ.clear();
    if (dropped > 0) log("🔊 отброшено из очереди озвучки: " + dropped);
    history.clear(); turnNo = 0; resetPassCounters();
    vadReset = true;                                    // сделает поток нарезки перед следующим кадром
    log("＋ новый разговор" + (who == null || who.isEmpty() ? "" : " с «" + who + "»"));
    status(L.t("Новый разговор"));
    if (left != 0) llmWorker.submit(() -> refineSession(left));
  }

  /** Открыть прежний разговор и продолжить его: возвращаем реплики в рабочую историю, чтобы
   *  уточнитель и подсказки видели прежний контекст, а не начинали с чистого листа. */
  public void openChat(long id) {
    if (chats == null) return;
    long left = chats.open(id);
    sayQ.clear();
    rebuildHistory(); resetPassCounters();
    vadReset = true;                                    // сделает поток нарезки перед следующим кадром
    log("↩ разговор " + id + " продолжен, восстановлено реплик: " + history.size()
        + (chats.name.isEmpty() ? "" : " · «" + chats.name + "»"));
    if (left != 0) llmWorker.submit(() -> refineSession(left));
  }

  /** Назвать разговор по содержанию. Список без названий бесполезен: по первой фразе человека
   *  не узнать. Считает бесплатная модель OpenRouter — локальная для этого не нужна, а сеть
   *  здесь необязательна: не вышло, останется имя, введённое руками. */
  public void describeChat(long id) {
    if (chats == null || !cloudReady()) return;
    org.json.JSONObject o = chats.load(id);
    if (o == null) return;
    if (!o.optString("name", "").isEmpty() && o.optBoolean("named", false)) return;   // имя уже задано человеком
    if (!o.optString("topic", "").isEmpty()) return;   // тема от пересмотра уже стала названием (или не имела права стать)
    org.json.JSONArray t = o.optJSONArray("turns");
    if (t == null || t.length() < 2) return;
    // Называем один раз и переименовываем, только если разговор с тех пор вырос вдвое. Иначе
    // каждый выход перезаписывает название: на устройстве «Преобразование автодома» сменилось
    // на «Разговор о проекте» — то же содержание, название хуже.
    if (!o.optString("name", "").isEmpty() && t.length() < 2 * o.optInt("nameTurns", 0)) return;
    StringBuilder b = new StringBuilder();
    for (int k = 0; k < Math.min(t.length(), 14); k++) {
      org.json.JSONObject x = t.optJSONObject(k);
      if (x == null || x.has("photo")) continue;        // снимок — не диалог, и согласия на его отправку не было
      b.append(x.optString("src", "")).append(" / ").append(x.optString("dst", "")).append('\n');
      if (b.length() > 1500) break;
    }
    String name = cloud.title(b.toString());
    if (name == null || name.isEmpty()) { log("☁ название разговора не вышло: " + cloud.lastError); return; }
    try {
      o.put("name", name); o.put("nameTurns", t.length());
      if (!chats.saveRefined(id, o, false)) { log("☁ разговор " + id + " исчез, пока его называли — название отброшено"); return; }
    } catch (Throwable e) { return; }
    log("☁ разговор " + id + " назван: «" + name + "» · " + cloud.lastUsed + " · реплик " + t.length());
  }

  /** Добавить ключ OpenRouter: он проверяется у OpenRouter и встаёт запасным, если рабочий ключ уже
   *  есть. Пустая строка убирает все ключи. */
  public String setCloudKey(String k) {
    if (cloud == null) return L.t("движок не готов");
    String r = cloud.configure(k);
    log("☁ " + r); return r;
  }
  /** Убрать один ключ — кнопкой у самого ключа в «Облаке». */
  public String removeCloudKey(String k) {
    if (cloud == null) return L.t("движок не готов");
    String r = cloud.removeKey(k);
    log("☁ " + r); return r;
  }

  /** Проход улучшения по разговору, из которого ушли. Смысл: первая реплика переводилась вслепую,
   *  а теперь разговор дочитан целиком — видно, о чём шла речь. Идёт в фоне и никуда не спешит;
   *  результат подхватится, когда к этому человеку вернутся. */
  void refineSession(long id) {
    if (!contextMode || !ensureLlm()) { log("🧠 улучшение разговора " + id + " пропущено: уточнитель не поднят"); describeChat(id); return; }
    org.json.JSONObject o = chats.load(id);
    if (o == null) return;
    org.json.JSONArray t = o.optJSONArray("turns");
    if (t == null || t.length() == 0) return;
    long t0 = System.nanoTime(); int changed = 0, rejected = 0;
    StringBuilder whole = new StringBuilder();
    for (int k = 0; k < t.length(); k++) {
      org.json.JSONObject x = t.optJSONObject(k);
      if (x != null) whole.append(x.optString("src", "")).append('\n');
    }
    String ctx = whole.length() > 1200 ? whole.substring(whole.length() - 1200) : whole.toString();
    // Всё, что старше последних 1200 знаков, уточнитель знает только из памяти разговора.
    List<String[]> rows = new ArrayList<>();
    for (int k = 0; k < t.length(); k++) { org.json.JSONObject x = t.optJSONObject(k); if (x != null) rows.add(Chats.row(x, k)); }
    String mb = Memo.block(Memo.who(rows), o.optString("memo", ""), o.optString("topic", ""), Memo.CAP);
    if (!mb.isEmpty()) ctx = mb + "\n" + ctx;
    for (int k = 0; k < t.length() && running; k++) {
      busy("refine", L.k("улучшаю прошлый разговор"), k, t.length());
      org.json.JSONObject x = t.optJSONObject(k);
      if (x == null) continue;
      String src = x.optString("src", ""), was = x.optString("dst", ""), dirn = x.optString("dir", "pt2ru");
      if (src.isEmpty()) continue;
      try {
        String out = llm.chat(null, hyPrompt(ctx, src, dirn.substring(3), terms(dirn, src)), 200).trim();
        if (out.isEmpty() || out.equals(was)) continue;
        String cur = x.optString("fixed", ""), why = Brief.swallowed(out, src, cur.isEmpty() ? was : cur, seen(t, k, mb));
        if (why != null) { rejected++; log("🔁 разговор " + id + ", реплика " + (k + 1) + ": ответ отброшен — " + why + ": " + out); continue; }
        x.put("fixed", out); changed++;
      } catch (Throwable e) { log("🧠 улучшение оборвалось на реплике " + k + ": " + e); break; }
    }
    busy("refine", null, 0, 0);
    if (!chats.saveRefined(id, o, changed > 0)) {
      log("🧠 разговор " + id + " удалён, пока шло улучшение — результат отброшен"); return;
    }
    describeChat(id);
    log("🧠 разговор " + id + " улучшен: правок " + changed + " из " + t.length() + (rejected > 0 ? ", отброшено " + rejected : "")
        + " за " + (System.nanoTime() - t0) / 1000000000 + " с");
  }

  String terms(String dir, String text) {
    StringBuilder b = new StringBuilder(); int n = 0;
    String src = dir.substring(0, 2), tgt = dir.substring(3);
    String low = " " + Phrasebook.norm(text) + " ";
    if (words != null) for (WordList.Entry e : words.entries) {
      String a = e.side(src), c = e.side(tgt);
      if (a == null || a.isEmpty() || c == null || c.isEmpty()) continue;
      if (low.contains(" " + Phrasebook.norm(a) + " ") && n++ < 5) b.append(a).append(" translates to ").append(c).append('\n');
    }
    Map<String, JSONObject> m = pb.user.get(dir);
    if (m != null) for (JSONObject o : m.values()) {
      String a = o.optString("src");
      if (!a.isEmpty() && low.contains(" " + Phrasebook.norm(a) + " ") && n++ < 5)
        b.append(a).append(" translates to ").append(o.optString("dst")).append('\n');
    }
    // Глоссарий разговора (пары от облака или инструктивной модели): единственный их потребитель —
    // подсказка LLM; до OPUS-MT они не доходят, а через список своих слов подставлялись бы без склонения.
    if (chats != null) for (String[] t : chats.terms()) {
      String a = src.equals("pt") ? t[0] : t[1], c = src.equals("pt") ? t[1] : t[0];
      if (!a.isEmpty() && !c.isEmpty() && low.contains(" " + Phrasebook.norm(a) + " ") && n++ < 8)
        b.append(a).append(" translates to ").append(c).append('\n');
    }
    // Глоссарий прошлых разговоров — в оставшиеся места, пары своего разговора важнее. Новый разговор начинается
    // с пустого глоссария, а термины у одних и тех же людей повторяются: на разговорах владельца это дало
    // pt→ru +0,018 COMET на фразах с такими терминами (results/2026-11-01-mt-cloud-memory.md, шаг 2).
    StringBuilder past = new StringBuilder();
    if (chats != null && n < 8) {
      Set<String> own = new HashSet<>();
      for (String[] t : chats.terms()) own.add(Phrasebook.norm(t[0]));
      for (String[] p : Chats.matching(chats.pastTerms(), src, text, own, 8 - n)) {
        b.append(p[0]).append(" translates to ").append(p[1]).append('\n');
        past.append(past.length() == 0 ? "" : "; ").append(p[0]).append(" → ").append(p[1]);
      }
    }
    lastPastTerms = past.toString();
    return b.toString();
  }
  /** Пары прошлых разговоров в последней подсказке — для журнала уточнителя. */
  volatile String lastPastTerms = "";
  /** Тема для подсказки: от облака, а без неё — механическая выжимка из частых слов разговора. */
  String topicLine() {
    if (chats == null) return "";
    if (!chats.topic.isEmpty()) return chats.topic;
    return learn == null ? "" : learn.keywords(chats.dialog(), 6);
  }
  /** Память разговора для фона уточнителя: кто говорит (по грамматике исходных реплик), ключевые
   *  детали (от облака или человека) и тема. Всё, что старше свежего куска, уточнитель знает
   *  только отсюда. Считается раз на проход разбора. */
  volatile String lastMemoLogged = "";
  String memoBlock(String topic) {
    if (chats == null) return topic.isEmpty() ? "" : "Tema: " + topic;
    return Memo.block(Memo.who(chats.dialog()), chats.memo, topic, Memo.CAP);
  }
  public String whoLine() { return chats == null ? "" : Memo.who(chats.dialog(), true); }
  /** Кто говорил — для облака: имя голоса и его номер или «speaker N»; без голоса — пусто. */
  String cloudWho(String w) {
    if (Voices.OWNER.equals(w)) return "phone owner";
    if (w == null || !w.matches("\\d{1,4}")) return "";
    Voices.Voice v = chats == null ? null : chats.voices.get(w);
    return v != null && !v.name.isEmpty() ? v.name + ", speaker " + w : "speaker " + w;
  }
  /** Память, вписанная человеком: автоматика её больше не перезаписывает. Пустая — вернуть автоматике. */
  public boolean setMemoByUser(String text) {
    if (chats == null) return false;
    boolean ok = chats.setMemo(text, Chats.BY_USER);
    String t = text == null ? "" : text.trim();
    log(t.isEmpty() ? "🧠 память разговора возвращена автоматике" : "🧠 память разговора записана вами (" + t.length() + " зн.) — облако и уточнитель её не перезапишут");
    return ok;
  }
  /** Строка снимка: направление целиком ([ru→pt]), чтобы модель правила черновик после «=>», а не исходник —
   *  с пометкой одного языка она чинила распознавание вместо перевода. */
  static String line(int n, String dir, String who, String src, String draft) {
    String sl = dir.substring(0, 2).toUpperCase(Locale.ROOT), tl = dir.substring(3).toUpperCase(Locale.ROOT);
    return n + ". " + sl + (who == null || who.isEmpty() ? "" : " (" + who + ")") + ": " + src + "\n   " + tl + " draft: " + draft + "\n";
  }
  static int indexOf(Turn[] h, Turn t) { for (int i = 0; i < h.length; i++) if (h[i] == t) return i; return -1; }
  /** Вопрос уточнителю Hy-MT о реплике: подсказка (фон, термины) — один раз для прохода и для уточнения до озвучки. */
  static final class Prep { Turn tn; Turn[] h; String tgt, terms, tp, bg, past; }
  static final class Fix { String out, why; long ms; }
  /** null — реплики нет в истории; bg == null — реплика длиннее окна уточнителя. */
  Prep prep(Turn[] h, Turn tn, String memo) {
    int idx = indexOf(h, tn); if (idx < 0) return null;
    Prep p = new Prep(); p.tn = tn; p.h = h; p.tgt = tn.dir.substring(3);
    p.terms = terms(tn.dir, tn.asr); p.past = lastPastTerms; p.tp = memo.isEmpty() ? "" : memo + "\n";
    // Бюджет из окна модели: без него длинные реплики переполняли окно, сервер отказывал,
    // и уточнитель замолкал навсегда. Старое — в памяти разговора, свежее — в пределах бюджета.
    int budget = Brief.budget(llmCpt, tn.asr.length(), p.terms.length(), p.tp.length());
    if (budget < 0) return p;
    List<String> fresh = Brief.fit(backgroundLines(h, idx), Math.min(budget, Brief.FRESH_CHARS));
    p.bg = p.tp + String.join("\n", fresh);
    return p;
  }
  /** Ответ уточнителя на подготовленный вопрос: why — почему ответ отброшен (Brief.swallowed), иначе null. */
  Fix ask(Prep p) throws Exception {
    Llm l = llm; if (l == null) throw new java.io.IOException("уточнитель выгружен");
    long t = System.nanoTime();
    String out = l.chat(null, hyPrompt(p.bg, p.tn.asr, p.tgt, p.terms), 200).trim();
    Fix f = new Fix(); f.ms = (System.nanoTime() - t) / 1000000;
    if (p.tgt.equals("pt")) out = TextRules.toBrazilian(out);
    f.out = out; f.why = Brief.swallowed(out, p.tn.asr, p.tn.refined != null ? p.tn.refined : p.tn.mt, seen(p.h, p.tn, p.tp));
    return f;
  }

  /** Уточнение до озвучки (RefineVoice, владелец 10.11): при «Точнее» реплика выбранного языка — сразу уточнителю, с
   *  тем же фоном, что у прохода разбора; голос ждёт ответ не дольше RefineVoice.CAP_MS (liveSay). Уточнитель не
   *  поднят — поднимается, а реплика звучит переводом фразы. Ответ ложится в реплику (applyFix), как правка прохода,
   *  когда реплика записана (markSaved): кто из двух придёт позже, тот и кладёт. */
  boolean startLive(Turn tn) {
    Llm l = llm;
    if (l == null || !l.ready) {
      if (!liveLoadSaid) { liveLoadSaid = true; log("🧠 до озвучки: уточнитель не поднят — эта реплика звучит переводом фразы, поднимаю его"); }
      kickLlmLoad(); return false;
    }
    if (!l.model.toLowerCase().contains("hy-mt")) return false;   // инструктивная модель правит пачкой, не по реплике
    final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    tn.liveT0 = System.currentTimeMillis(); tn.live = done;
    liveBusy.incrementAndGet(); main.removeCallbacks(llmIdleUnload);
    liveExec.submit(() -> {
      try {
        Turn[] h; synchronized (history) { h = history.toArray(new Turn[0]); }
        Prep pp = prep(h, tn, memoBlock(topicLine()));
        if (pp == null || pp.bg == null) log("🔁 #" + tn.n + " до озвучки: " + (pp == null ? "реплики нет в истории" : "длиннее окна уточнителя") + " — звучит перевод фразы");
        else {
          Fix f = ask(pp);
          if (f.why != null) log("🔁 #" + tn.n + " до озвучки: ответ отброшен (" + f.ms + " мс) — " + f.why + ": " + f.out);
          else if (Phrasebook.norm(f.out).equals(Phrasebook.norm(tn.mt))) log("🔁 #" + tn.n + " до озвучки: контекст не изменил перевод (" + f.ms + " мс)");
          else { tn.liveOut = f.out; log("🔁 #" + tn.n + " до озвучки (" + f.ms + " мс, фон " + pp.bg.length() + " зн.): " + f.out); }
        }
      } catch (Throwable e) { log("🔁 #" + tn.n + " до озвучки: уточнитель не ответил — " + e.getMessage()); }
      finally {
        done.countDown();
        markLive(tn);
        if (liveBusy.decrementAndGet() == 0 && !refineRunning && llm != null) { main.removeCallbacks(llmIdleUnload); main.postDelayed(llmIdleUnload, LLM_IDLE_MS); }
      }
    });
    return true;
  }
  /** Что произнести: ответ уточнителя, если он успел до предела (RefineVoice.left от готового перевода), иначе mt.
   *  wait[0] — сколько голос ждал, мс (-1 — не ждал). */
  String liveSay(Turn tn, String mt, long[] wait) {
    java.util.concurrent.CountDownLatch d = tn == null ? null : tn.live;
    if (d == null) { wait[0] = -1; return mt; }
    long t = System.currentTimeMillis();
    try { d.await(RefineVoice.left(tn.liveT0, t), java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    wait[0] = System.currentTimeMillis() - t;
    String o = tn.liveOut;
    return o != null ? o : mt;
  }
  /** Хвост строки реплики: что вышло с уточнением до озвучки. */
  static String liveTag(Turn tn, long w) {
    if (w < 0 || tn == null || tn.live == null) return "";
    if (tn.liveOut != null) return " · уточнено до озвучки, голос ждал " + w + " мс";
    return tn.live.getCount() > 0 ? " · уточнитель не успел за " + RefineVoice.CAP_MS / 1000 + " с — звучит перевод фразы (голос ждал " + w + " мс)" : " · уточнитель оставил перевод (голос ждал " + w + " мс)";
  }
  /** Реплика записана в разговор: ответ уточнителя, пришедший раньше, — в неё. */
  void markSaved(Turn tn) { String o; synchronized (tn) { tn.saved = true; o = tn.liveOut; } if (o != null) applyFix(tn, o, Chats.BY_LLM); }
  /** Ответ уточнителя пришёл: реплика уже записана — в неё, иначе его положит markSaved. */
  void markLive(Turn tn) { String o; synchronized (tn) { o = tn.saved ? tn.liveOut : null; } if (o != null) applyFix(tn, o, Chats.BY_LLM); }
  /** Поднять уточнитель заранее (для уточнения до озвучки) — на llmWorker, если он не занят проходом. */
  void kickLlmLoad() {
    if (llmLoading || refineRunning || !mod(Modules.LLM)) return;
    llmLoading = true;
    llmWorker.submit(() -> {
      try { if (ensureLlm()) { liveLoadSaid = false; main.removeCallbacks(llmIdleUnload); main.postDelayed(llmIdleUnload, LLM_IDLE_MS); } }
      finally { llmLoading = false; }
    });
  }

  /** Голос первым (владелец 10.11): пока синтез готовит первый звук, процесс уточнителя стоит (SIGSTOP) и продолжает с
   *  первым куском (SIGCONT). Рядом с работающим уточнителем синтез Google отдавал первый звук через 0,9–1,1 с вместо
   *  0,04 (test_voice V3 10.11: «🔁 #2 по контексту (2580 мс)» ровно под репликой). Только если сервер сейчас считает. */
  final Object llmPauseLock = new Object(); int llmPausedPid = 0; long llmPausedAt = 0;
  boolean pauseLlm() {
    Llm l = llm;
    if (l == null || !l.ready || l.pid <= 0 || !refineRunning && liveBusy.get() == 0) return false;
    synchronized (llmPauseLock) {
      if (llmPausedPid != 0) return false;
      try { android.os.Process.sendSignal(l.pid, 19); llmPausedPid = l.pid; llmPausedAt = System.currentTimeMillis(); return true; }
      catch (Throwable e) { return false; }
    }
  }
  void resumeLlm(boolean was) {
    if (!was) return;
    int pid; long ms;
    synchronized (llmPauseLock) {
      if (llmPausedPid == 0) return;
      pid = llmPausedPid; llmPausedPid = 0; ms = System.currentTimeMillis() - llmPausedAt;
      try { android.os.Process.sendSignal(pid, 18); } catch (Throwable ignore) {}
    }
    log("🧠 уточнитель уступил голосу " + ms + " мс");
  }
  /** Локальный проход по контексту: реплики с прошлого разбора, не больше пяти, каждая с контекстом
   *  остальных — позже сказанное уточняет раньше сказанное, а вызовов вдвое меньше, чем при
   *  разборе каждой реплики отдельно. Hy-MT — переводная модель: ей по реплике на запрос с
   *  [Background Information]; инструктивная модель получает ту же разметку, что облако
   *  (TOPIC/FIX/TERMS), и тогда пары терминов извлекаются офлайн. */
  void refineLoop() {
    refineRunning = true;
    main.removeCallbacks(llmIdleUnload);
    try {
      // Памяти нет — проход отложен до следующей реплики. Флаг ожидания снимаем, иначе finally
      // перезапускал бы проход по кругу, пока память не освободится.
      if (llm == null || !llm.ready) busy("refine", L.k("поднимаю уточнитель…"), 0, 0);
      if (!ensureLlm()) { refinePending = false; return; }
      while (refinePending) { refinePending = false;
      Turn[] h; synchronized (history) { h = history.toArray(new Turn[0]); } if (h.length == 0) return;
      final long chatId = chats == null ? 0 : chats.current;   // тема и пары должны лечь в тот разговор, который разбирали
      List<Turn> todo = new ArrayList<>();
      for (Turn t : h) if (t.at > lastLocalAt) todo.add(t);
      if (lastLocalAt == 0 && todo.size() > 2) todo = new ArrayList<>(todo.subList(todo.size() - 2, todo.size()));   // первый проход: как раньше, две последние
      if (todo.size() > 5) todo = new ArrayList<>(todo.subList(todo.size() - 5, todo.size()));
      // Правленное человеком не разбираем вовсе: менять его всё равно нельзя, а разбор — это
      // 10–20 секунд процессора и поднятый уточнитель.
      if (chats != null) todo.removeIf(t -> chats.humanAt(t.at));
      // Уточнённые до озвучки (RefineVoice) — уже разобраны тем же уточнителем с тем же контекстом.
      todo.removeIf(t -> t.live != null);
      if (todo.isEmpty()) continue;
      boolean hy = llm.model.toLowerCase().contains("hy-mt");
      String topic = topicLine(), memo = memoBlock(topic);
      // Что уточнитель знает о разговоре сверх свежих реплик — в журнал, когда это меняется: иначе
      // не понять, почему перевод вышел таким, а смотреть «Память разговора» посреди разговора некогда.
      if (!memo.equals(lastMemoLogged)) { lastMemoLogged = memo; log("🧠 память для уточнителя: " + (memo.isEmpty() ? "пусто" : memo.replace('\n', ' ')) + " (" + memo.length() + " зн.)"); }
      int changed = 0, pairs = 0, rejected = 0; long t0 = System.nanoTime(); int from = Math.max(0, h.length - 8);
      if (hy) {
        int k = 0;
        for (Turn tn : todo) {
          // Уточнение до озвучки (RefineVoice) — первым: его ждёт голос. Сервер у них один (один слот), и вопрос
          // прохода, заданный рядом, стоял бы перед ним в очереди.
          while (liveBusy.get() > 0) Thread.sleep(50);
          busy("refine", L.k("уточняю перевод"), k++, todo.size());
          Prep pp = prep(h, tn, memo); if (pp == null) continue;
          if (!pp.past.isEmpty()) log("📚 #" + tn.n + " термины прошлых разговоров: " + pp.past);
          if (pp.bg == null) { log("🔁 #" + tn.n + " длиннее окна уточнителя (" + tn.asr.length() + " знаков) — оставляю перевод как есть"); continue; }
          try {
            Fix f = ask(pp);
            if (f.why != null) { rejected++; log("🔁 #" + tn.n + " ответ отброшен (" + f.ms + " мс, фон " + pp.bg.length() + " зн.) — " + f.why + ": " + f.out); }
            else if (applyFix(tn, f.out, Chats.BY_LLM)) { changed++; log("🔁 #" + tn.n + " по контексту (" + f.ms + " мс, фон " + pp.bg.length() + " зн.): " + f.out); }
            else log("🔁 #" + tn.n + " контекст не изменил перевод (" + f.ms + " мс, фон " + pp.bg.length() + " зн.)");
          } catch (Exception e) {
            // Одна неудачная реплика не обрывает проход: раньше исключение выбрасывало весь цикл,
            // метка «разобрано до» не сдвигалась, и следующий проход падал на том же месте.
            log("🔁 #" + tn.n + " уточнитель не ответил: " + e.getMessage());
          }
        }
      } else {
        busy("refine", L.k("уточняю перевод…"), 0, 0);
        StringBuilder u = new StringBuilder(); Map<Integer, Turn> byN = new HashMap<>();
        // Та же защита окна для общей модели: реплики с конца, пока влезают в бюджет.
        String had = chats == null ? "" : chats.memo;
        int budget = Math.min(Brief.budget(llmCpt, 0, 0, topic.length() + had.length() + Cloud.REVIEW_SYS.length()), Brief.FRESH_CHARS * 2);
        int start = h.length, used = 0;
        while (start > 0) { Turn x = h[start - 1]; int len = x.asr.length() + (x.refined != null ? x.refined : x.mt).length() + 20; if (used + len > budget && start < h.length) break; used += len; start--; }
        from = Math.max(from, start);
        for (int i = from; i < h.length; i++) { int n = i - from + 1; byN.put(n, h[i]); u.append(line(n, h[i].dir, null, h[i].asr, h[i].refined != null ? h[i].refined : h[i].mt)); }
        long t = System.nanoTime();
        String out = llm.chat(Cloud.REVIEW_SYS, (topic.isEmpty() ? "" : "Topic so far: " + topic + "\n") + (had.isEmpty() ? "" : "Memo so far: " + had + "\n") + "Transcript:\n" + u, 500);
        long ms = (System.nanoTime() - t) / 1000000;
        Cloud.Review r = Cloud.Review.parse(out);
        for (Map.Entry<Integer, String> e : r.fixes.entrySet()) {
          Turn tn = byN.get(e.getKey()); if (tn == null || !todo.contains(tn)) continue;
          String fx = e.getValue(); if (tn.dir.endsWith("pt")) fx = TextRules.toBrazilian(fx);
          String why = Brief.swallowed(fx, tn.asr, tn.refined != null ? tn.refined : tn.mt, seen(h, tn, memo));
          if (why != null) { rejected++; log("🔁 #" + tn.n + " ответ отброшен — " + why + ": " + fx); continue; }
          if (applyFix(tn, fx, Chats.BY_LLM)) { changed++; log("🔁 #" + tn.n + " по контексту: " + fx); }
        }
        if (chats != null && chats.current == chatId) {
          if (!r.terms.isEmpty()) pairs = chats.addTerms(r.terms, Chats.BY_LLM);
          if (!r.topic.isEmpty() && chats.topic.isEmpty()) { chats.setTopic(r.topic); chats.nameFromTopic(r.topic); }
          if (!r.memo.isEmpty() && chats.setMemo(r.memo, Chats.BY_LLM)) log("🧠 память разговора обновлена моделью (" + r.memo.length() + " зн.)");
        } else if (!r.terms.isEmpty() || !r.topic.isEmpty() || !r.memo.isEmpty()) log("🧠 разговор сменился, пока шёл разбор — тема, память и пары отброшены");
        if (r.fixes.isEmpty() && r.topic.isEmpty()) log("🧠 ответ модели не разобран (" + ms + " мс): " + (out == null ? "" : out.replace('\n', ' ')));
      }
      if (chats == null || chats.current == chatId) lastLocalAt = todo.get(todo.size() - 1).at;
      long ms = (System.nanoTime() - t0) / 1000000;
      String tp = chats == null || chats.topic.isEmpty() ? (topic.isEmpty() ? "нет" : "по словам: " + topic) : chats.topic;
      log("🧠 разбор контекста: реплик " + todo.size() + ", правок " + changed + (rejected > 0 ? ", отброшено " + rejected : "") + (hy ? ", пары не извлекаются: переводная модель" : ", пар " + pairs) + " · тема: " + tp
          + " · память " + memo.length() + " зн." + (chats == null || chats.memo.isEmpty() ? "" : Chats.BY_USER.equals(chats.memoBy) ? " (ваша)" : " (" + chats.memoBy + ")") + " (" + ms + " мс)");
      tsv("local_pass", "" + todo.size(), "" + changed, "" + pairs, "" + ms, "" + rejected);
      // Итог разбора — в журнале (строка ниже); на экране его видно по самим репликам (✓), шапку не трогаем.
    } } catch (Throwable e) { Log.e(TAG, "refine", e); log("🔁 ошибка уточнения: " + e); }
    finally {
      refineRunning = false; busy("refine", null, 0, 0);
      if (refinePending) llmWorker.submit(this::refineLoop);   // запрос, пришедший между проверкой и выходом, не теряется
      else if (llm != null) { main.removeCallbacks(llmIdleUnload); main.postDelayed(llmIdleUnload, LLM_IDLE_MS); }
    }
  }

  /** Что уточнитель видел рядом с репликой tn: исходники и переводы других реплик истории и память
   *  разговора. По этим текстам Brief.swallowed узнаёт в ответе кусок чужой реплики — до applyFix,
   *  чтобы такой ответ не лёг ни в реплику, ни в выученное. Правки облака и человека идут мимо. */
  static List<String> seen(Turn[] h, Turn tn, String memo) {
    List<String> r = new ArrayList<>();
    if (memo != null && !memo.isEmpty()) r.add(memo);
    for (Turn t : h) if (t != tn) { r.add(t.asr); r.add(t.mt); if (t.refined != null) r.add(t.refined); }
    return r;
  }
  /** То же для разговора с диска (refineSession): у прочих реплик — исходник, перевод и правка. */
  static List<String> seen(org.json.JSONArray turns, int k, String memo) {
    List<String> r = new ArrayList<>();
    if (memo != null && !memo.isEmpty()) r.add(memo);
    for (int i = 0; i < turns.length(); i++) {
      org.json.JSONObject x = turns.optJSONObject(i);
      if (x != null && i != k) { r.add(x.optString("src", "")); r.add(x.optString("dst", "")); r.add(x.optString("fixed", "")); }
    }
    return r;
  }

  /** Правка в реплику (по метке), в рабочую историю и в ярус выученного. false — перевод тот же,
   *  реплика удалена или поправлена человеком. */
  boolean applyFix(final Turn tn, final String out, String by) {
    if (out == null || out.isEmpty()) return false;
    String cur = tn.refined != null ? tn.refined : tn.mt;
    if (Phrasebook.norm(out).equals(Phrasebook.norm(cur))) return false;
    if (chats != null && !chats.fixByAt(tn.at, out, by)) return false;
    tn.refined = out;
    int lf = learnFix(tn.dir, tn.asr, out, by);
    if (lf == 1) log("📖 выученное: перевод заменён (" + by + ")"); else if (lf < 0) log("📖 в выученное не пошла: маска не нашлась в правке");
    final Listener l = listener;
    boolean last = chats != null && tn.at == chats.lastAt();
    if (last) { if (tn.at == lastAt) lastDst = out; if (l != null) main.post(() -> l.onTurn(tn.dir, tn.asr, out, true)); }
    else if (l != null) main.post(l::onHistory);
    return true;
  }
  /** Исправленный перевод — в выученную запись той же фразы. Ключ — маскированный текст; правка
   *  с числами и именами кладётся, только если их значения нашлись в ней и вернулись в плейсхолдеры. */
  /** 1 — легла, 0 — записи нет или перевод тот же, -1 — маска не нашлась в правке. Журнал — у вызывающего, сводкой. */
  int learnFix(String dir, String src, String fixed, String by) {
    if (pb == null) return 0;
    TextRules.Masked mk = maskOf(dir, src);
    String f = fixed;
    if (!mk.slots.isEmpty()) { f = remask(fixed, mk.slots, dir.substring(3)); if (f == null) return -1; }
    return pb.fix(dir, mk.text, f, by) == 1 ? 1 : 0;
  }
  /** Маскирование реплики тем же путём, что в translateOnce: свои слова, потом числа и адреса. */
  TextRules.Masked maskOf(String dir, String src) {
    String sl = dir.substring(0, 2), tl = dir.substring(3);
    List<String[]> slots = new ArrayList<>(); List<WordList.Hit> wh = new ArrayList<>();
    String pre = TextRules.fixAsr(src, sl);
    if (words != null) pre = words.apply(pre, sl, tl, slots, wh).masked;
    return TextRules.mask(pre, sl, slots);
  }
  /** Обратное маскирование: подставленные значения слотов возвращаются в плейсхолдеры.
   *  null — хотя бы одно значение в тексте не нашлось. */
  static String remask(String text, List<String[]> slots, String tgt) {
    String t = text;
    // Длинные значения раньше коротких («15» раньше «5»), только по границам слов и только если
    // значение в тексте одно: иначе «5» нашлось бы внутри «15» или внутри уже вставленного «XQ1».
    List<String[]> order = new ArrayList<>(slots);
    Collections.sort(order, (a, b) -> TextRules.render(b[1], b[2], tgt).length() - TextRules.render(a[1], a[2], tgt).length());
    for (String[] sl : order) {
      String r = TextRules.render(sl[1], sl[2], tgt);
      if (r.isEmpty()) return null;
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}])" + java.util.regex.Pattern.quote(r) + "(?![\\p{L}\\p{N}])").matcher(t);
      if (!m.find()) return null;
      int at = m.start(); if (m.find()) return null;               // значение встречается дважды — куда ставить слот, неизвестно
      t = t.substring(0, at) + sl[0] + t.substring(at + r.length());
    }
    return t;
  }

  /** Что сделает кнопка «Улучшить»: "cloud", "local" или причина, почему ничего. Одна кнопка значит
   *  «улучшить сейчас»: есть ключ и сеть — облако; иначе локальный проход при включённом контексте. */
  public String improveMode() {
    if (eng == null) return L.k("движок ещё загружается");        // интент со стенда приходит раньше, чем поднялись модели
    if (cloudReady() && online()) return "cloud";
    if (contextMode && hasLlm()) return "local";
    if (!mod(Modules.CLOUD) && !mod(Modules.LLM)) return L.k("модули «Облако» и «Уточнитель» выключены");
    if (!cloudReady()) return mod(Modules.CLOUD) ? L.k("нет ключа OpenRouter, а контекст 🧠 выключен") : L.k("контекст 🧠 выключен, а облако — выключенный модуль");
    return L.k("нет сети, а контекст 🧠 выключен");
  }
  /** Последняя реплика уже обработана тем, чем «Улучшить» обработала бы её сейчас, — тогда кнопка
   *  гаснет (владелец 01.10: «надо тушить кнопку улучшить, если данная фраза уже была обработана»).
   *  Облако: оно уже пересматривало разговор до этой реплики или правило её. Уточнитель: он её уже
   *  разбирал или она уже улучшена. Само правило — Screen.improved (настольный тест ScreenTest);
   *  здесь — откуда что взять. Способ спрашивается последним: в нём проверка сети. */
  public boolean lastImproved() {
    Chats c = chats; if (c == null || c.size() == 0) return true;
    String[] t = c.turn(c.size() - 1);
    if (t == null || Chats.PHOTO.equals(t[8])) return true;
    long at; try { at = Long.parseLong(t[6]); } catch (Exception e) { return false; }
    boolean human = c.humanAt(at);
    return Screen.improved(t, human, human ? "" : improveMode(), lastCloudChat == c.current, lastCloudAt, lastLocalAt);
  }
  public boolean cloudConsent() { return getSharedPreferences("at", MODE_PRIVATE).getBoolean("cloud_consent", false); }
  public void setRefineEvery(int n) {
    refineEvery = Math.max(0, n); getSharedPreferences("at", MODE_PRIVATE).edit().putInt("refine_every", refineEvery).apply();
    log("🧠 разбор контекста: " + (refineEvery == 0 ? "только по кнопке" : "каждые " + refineEvery + " реплик"));
  }
  /** «Перевод: быстрее / точнее». Точнее — перебор вариантов (Engine.mtBeam = 4): на Redmi на 0,04–0,05 с
   *  дольше на фразу, COMET +0,003…0,004 (results/2026-10-03-mt-beam.md); быстрее — первый вариант, как
   *  в прежних версиях. По умолчанию — точнее (владелец 03.10). Действует со следующего перевода. */
  public boolean mtQuality() { return Engine.mtBeam > 1; }
  public void setMtQuality(boolean on) {
    getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("mt_quality", on).apply();
    Engine.mtBeam = on ? Engine.MT_BEAM_QUALITY : 1;
    log("🔤 перевод: " + (on ? "точнее — перебор " + Engine.MT_BEAM_QUALITY + " вариантов" + (mod(Modules.LLM) ? ", до озвучки уточняется " + RefineVoice.label(refineVoice) : "")
        : "быстрее — первый вариант, уточнитель только фоном"));
  }
  /** «Уточнять до озвучки»: какой язык при «Точнее» ждёт уточнитель (RefineVoice.PT / RU / BOTH). */
  public void setRefineVoice(String k) {
    refineVoice = RefineVoice.parse(k);
    getSharedPreferences("at", MODE_PRIVATE).edit().putString("refine_voice", refineVoice).apply();
    log("🧠 до озвучки уточняется: " + RefineVoice.label(refineVoice) + (mtQuality() ? "" : " — при «Точнее»; сейчас «Быстрее», голос сразу"));
  }
  public boolean cloudQuality() { return cloud != null && cloud.preferQuality; }
  /** «Облако: быстрее / точнее» — порядок, в котором перебираются бесплатные модели (Cloud.score). */
  public void setCloudQuality(boolean on) {
    getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("cloud_quality", on).apply();
    if (cloud == null) return;
    cloud.preferQuality = on;
    log("☁ облако: " + (on ? "точнее — сначала крупные модели" : "быстрее — сначала быстрые") + (cloud.ready ? ", первой пойдёт " + cloud.next().replace(":free", "") : ""));
  }
  public void setCloudEvery(int n) {
    cloudEvery = Math.max(0, n); cloudBackoff = 1; cloudSkipLogged = false; getSharedPreferences("at", MODE_PRIVATE).edit().putInt("cloud_every", cloudEvery).apply();
    log("☁ пересмотр разговора в облаке: " + (cloudEvery == 0 ? "только по кнопке" : "каждые " + cloudEvery + " реплик"));
  }
  public void improveNow() {
    String m = improveMode();
    if (m.equals("cloud")) { sinceCloud = 0; cloudBackoff = 1; cloudReview(true); }
    else if (m.equals("local")) { sinceLocal = 0; kickLocal(); }
    else { log("улучшить нельзя: " + m); hint(L.f("улучшить нельзя: %s", L.t(m))); }
  }
  /** Сеть проверяется здесь, а не неудачным запросом: иначе каждое нажатие в самолёте ждёт таймаут. */
  public boolean online() {
    try {
      ConnectivityManager cm = getSystemService(ConnectivityManager.class);
      Network n = cm.getActiveNetwork(); if (n == null) return false;
      NetworkCapabilities c = cm.getNetworkCapabilities(n);
      return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    } catch (Throwable e) { return true; }
  }
  void hint(String s) { Listener l = listener; if (l != null) main.post(() -> l.onHint(s)); }

  // ---- модели по манифесту ----------------------------------------------------------------
  /** Сеть годится для загрузки: есть интернет и либо она без учёта трафика (Wi-Fi), либо
   *  человек разрешил «и по мобильной сети». Учёт трафика берём у системы: платный Wi-Fi
   *  или раздача с телефона тоже считаются лимитными. */
  boolean netAllowed() {
    try {
      ConnectivityManager cm = getSystemService(ConnectivityManager.class);
      Network n = cm.getActiveNetwork(); if (n == null) return false;
      NetworkCapabilities c = cm.getNetworkCapabilities(n);
      if (c == null || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) || !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false;
      return anyNet() || c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    } catch (Throwable e) { return false; }
  }
  public boolean anyNet() { return getSharedPreferences("at", MODE_PRIVATE).getBoolean("models_any_net", false); }
  public void setAnyNet(boolean on) {
    getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("models_any_net", on).apply();
    log(on ? "⬇ загрузка моделей разрешена и по мобильной сети" : "⬇ загрузка моделей только по Wi-Fi");
  }
  /** Ход загрузки из потока хранилища: экрану, в уведомление (не чаще раза в секунду), и по
   *  завершении — движки, если теперь есть всё обязательное, или подключение необязательного. */
  void onStoreState(ModelStore.State st) {
    Listener l = listener; if (l != null) main.post(() -> l.onModels(st));
    if (st.busy() && st.total > 0) busy("models", ("upgrade".equals(st.tier) ? L.k("облегчаю перевод") : ModelStore.AUTO.equals(st.tier) ? L.k("докачиваю модули") : L.k("качаю модели")) + " · " + (int) (st.done * 100 / st.total) + " %",
        (int) (st.done * 100 / st.total), 100);
    else if (!st.busy()) busy("models", null, 0, 0);
    long now = System.currentTimeMillis();
    boolean phaseChanged = !st.phase.equals(lastModelPhase);
    if (st.busy() && (phaseChanged || now - lastModelNotif >= 1000)) { lastModelNotif = now; notify(ModelStore.describe(st)); }
    if (phaseChanged && (ModelStore.DONE.equals(st.phase) || ModelStore.ERROR.equals(st.phase) || ModelStore.PAUSED.equals(st.phase))) {
      notify(ModelStore.describe(st));
      if (eng == null) worker.submit(() -> { if (store.check("core").complete()) { status(L.t("Модели скачаны, загружаю движки…")); loadAll(); } else status(st.message); });
      else if (ModelStore.DONE.equals(st.phase) && "upgrade".equals(st.tier)) log("📦 перевод станет легче со следующего запуска приложения: память освобождается только вместе с процессом");
      else if (ModelStore.DONE.equals(st.phase) && ModelStore.AUTO.equals(st.tier)) {
        log("📦 модули докачаны: " + modulesLine());
        // подключить пришедшее; облегчение перевода могло ждать, пока шла эта загрузка
        worker.submit(() -> { reloadOptional(); maybeAutoUpgrade(""); Listener l2 = listener; if (l2 != null) main.post(l2::onModules); });
      }
      else if (ModelStore.DONE.equals(st.phase)) worker.submit(this::reloadOptional);
    }
    lastModelPhase = st.phase;
  }
  public boolean downloadModels(String tier) {
    if (store == null) return false;
    boolean ok = store.start(tier);
    log(ok ? "⬇ загрузка моделей: " + tier + (store.baseOverride != null ? " (стенд: " + store.baseOverride + ")" : "") : "⬇ загрузка уже идёт");
    return ok;
  }
  public boolean downloadModels(List<ModelStore.Item> items) { return downloadModels(items, "optional"); }
  public boolean downloadModels(List<ModelStore.Item> items, String tier) {
    if (store == null || items.isEmpty()) return false;
    boolean ok = store.start(items, tier);
    log(ok ? "⬇ загрузка: " + items : "⬇ загрузка уже идёт");
    return ok;
  }
  /** Облегчение перевода — само, без кнопки: после загрузки движков и при появлении подходящей сети
   *  (по умолчанию — Wi-Fi), если места хватает. Одна попытка на запуск; не вышло — кнопка остаётся. */
  volatile boolean autoUpgradeTried = false;
  synchronized void maybeAutoUpgrade(String why) {
    if (store == null) return;
    maybeAutoFetch();
    ModelStore.State st = store.state();
    String no = ModelStore.autoUpgradeBlock(st, store.running(), autoUpgradeTried, netAllowed(), store.usable(), store.spareBytes);
    if (no != null) {
      // В журнал — только то, что человеку стоит знать: нехватку места. «Нет сети» — обычное дело, ждём её.
      if (no.startsWith("мало места") && !autoUpgradeTried) { autoUpgradeTried = true; log("📦 облегчение перевода отложено: " + no); }
      return;
    }
    autoUpgradeTried = true;
    log("📦 облегчаю перевод в фоне: " + ModelStore.mb(st.upgradeBytes) + " МБ" + why + " — заработает со следующего запуска");
    downloadUpgrade();
  }
  volatile boolean autoFetchTried = false;
  /** Файлы включённых модулей, которых нет (обновились — снимки; включили модуль, а сети не было):
   *  докачать самому, как облегчение перевода, — по разрешённой сети, при запасе места, раз за
   *  запуск (смена модулей даёт новую попытку). Идёт раньше облегчения: это возможность, а не экономия. */
  synchronized void maybeAutoFetch() {
    ModelStore.State st = store.state();
    String no = ModelStore.autoFetchBlock(st, store.running(), autoFetchTried, netAllowed(), store.usable(), store.spareBytes);
    if (no != null) {
      if (no.startsWith("мало места") && !autoFetchTried) { autoFetchTried = true; log("📦 чтение снимков отложено: " + no); }
      return;
    }
    autoFetchTried = true;
    List<ModelStore.Item> a = store.autos();
    log("📦 докачиваю в фоне: " + whatFetch(a));
    downloadModels(a, ModelStore.AUTO);
  }
  /** «Облегчить перевод»: скачать новые файлы, которые заменяют прежние; прежние удалятся после сверки. */
  public boolean downloadUpgrade() {
    if (store == null) return false;
    List<ModelStore.Item> up = store.upgrades();
    if (up.isEmpty()) { log("📦 облегчать нечего: новые файлы уже на месте"); return false; }
    return downloadModels(up, "upgrade");
  }
  public void cancelModels() { if (store != null && store.running()) { store.cancel(); log("⬇ остановка загрузки"); } }
  /** Кнопка «проверить файлы моделей»: всё хэшируется заново, итог в журнал и на экран. */
  public void verifyModels() {
    if (store == null || store.running()) return;
    new Thread(() -> {
      long t = System.nanoTime();
      ModelStore.Plan p = store.verifyNow("all");
      long ms = (System.nanoTime() - t) / 1000000;
      log("📦 проверка файлов: на месте " + p.have + ", не сошлось или нет " + p.need.size() + (p.need.isEmpty() ? "" : " " + p.need) + " · " + ms + " мс, " + ModelStore.mb(store.hashedBytes) + " МБ прочитано");
      tsv("models_verify", "" + p.have, "" + p.need.size(), "" + ms);
    }, "models-verify").start();
  }
  /** Необязательное докачано при работающих движках: подключаем то, что грузится из файлов при
   *  старте. Уточнитель (LLM) поднимается сам по тумблеру, шумоподавитель — только с перезапуском. */
  void reloadOptional() {
    if (eng == null) return;
    try {
      for (String m : modules) activate(m);
      if (words != null && new File(modelsDir, "common_words.txt").exists()) { words.loadCommon(); log("📝 " + words.stats()); }
      if (chats != null) learn = new Learn(chats, modelsDir, getExternalFilesDir(null));
      if (new File(modelsDir, "denoiser").isDirectory() && eng.denoiser == null) log("🔇 шумоподавитель скачан — подключится после перезапуска приложения");
      if (eng.npu == null) startNpu();                 // модели NPU докачались — граф собирается, пока распознаёт процессор
      status(L.f("Готово. %s", pb.stats()));
    } catch (Throwable t) { log("подключение скачанного: " + t); }
  }
  /** Сеть пришла или ушла — кнопка «Улучшить» и причина в подсказке обновляются сразу, а не со следующей
   *  реплики: на устройстве после выхода из режима полёта кнопка оставалась серой до нового события. */
  void watchNetwork() {
    try {
      ConnectivityManager cm = getSystemService(ConnectivityManager.class);
      cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) { hint(null); }
        @Override public void onLost(Network n) { hint(null); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { hint(null); if (eng != null) maybeAutoUpgrade(""); }
      });
    } catch (Throwable e) { log("сеть: слежение не включилось: " + e); }
  }

  // ---- обновление приложения --------------------------------------------------------------
  static final long UPDATE_EVERY = 24L * 3600 * 1000;
  static final String ACT_INSTALLED = "dev.agenttranslator.INSTALLED";

  /** Облегчённая сборка — та, в которой нет llama.cpp. Обновлять её полной нельзя: человек
   *  выбрал 22 МБ вместо 83 осознанно, и молча утянуть остальное было бы подменой выбора. */
  boolean slimBuild() { return !new File(getApplicationInfo().nativeLibraryDir, "libllama-server.so").exists(); }
  /** Сборка с NPU (build.sh NPU=1 и/или MTK=1): в APK библиотеки Qualcomm или дополнение NeuroPilot. По ней же
   *  обновление берёт сборку с NPU (Updates.parse) — выпуск собирает их с обоими. */
  boolean npuBuild() { return new File(getApplicationInfo().nativeLibraryDir, "libQnnHtp.so").exists() || mtkBuild(); }
  /** В сборке — дополнение NeuroPilot для NPU MediaTek (build.sh MTK=1). */
  boolean mtkBuild() { return new File(getApplicationInfo().nativeLibraryDir, Npu.MTK_EP).exists(); }
  public int myCode() {
    try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception e) { return 0; }
  }
  public String myName() {
    try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
  }
  void upd(String s) { updateState = s; Listener l = listener; if (l != null) main.post(() -> l.onUpdate(s)); }
  /** Конец работы: сначала снять занятость, потом повторить состояние. Иначе последнее сообщение
   *  уходит на экран, пока признак ещё стоит, и кнопка проверки остаётся серой навсегда —
   *  ровно это и случилось после первой же неудачной проверки. */
  void updDone() { updateBusy = false; upd(updateState); }
  /** Причина словами. На экран не должен попадать текст исключения: «java.io.IOException: HTTP 404»
   *  человеку ничего не говорит и выглядит поломкой приложения, а не отсутствием файла. Подробность
   *  остаётся в журнале. */
  /** Отказ установщика словами. Его собственные тексты английские и не для человека, а самый
   *  частый из них — про подпись — означает тупик: поверх сборки, подписанной другим ключом,
   *  обновление не встанет никогда, сколько ни нажимай. Об этом надо сказать прямо. */
  static String installWhy(String m) {
    if (m == null) return L.t("причина не названа");
    if (m.contains("signatures do not match")) return L.t("это приложение подписано другим ключом, чем выпуск. Поверх него обновление не встанет: снимите приложение и поставьте заново со страницы (разговоры и настройки при этом пропадут)");
    if (m.contains("INSUFFICIENT_STORAGE")) return L.t("не хватает места на телефоне");
    if (m.contains("ABORTED")) return L.t("установка отменена");
    return m;
  }
  static String why(Throwable t) {
    String m = t.getMessage() == null ? "" : t.getMessage();
    if (t instanceof IllegalArgumentException) return m;                 // это уже наш русский текст
    if (m.contains("HTTP 404")) return L.t("в последнем выпуске нет описания версии");
    if (m.startsWith("HTTP")) return L.f("GitHub ответил: %s", m);
    if (t instanceof java.net.UnknownHostException) return L.t("нет связи с github.com");
    if (t instanceof java.net.SocketTimeoutException) return L.t("GitHub не ответил вовремя");
    if (t instanceof java.io.IOException) return L.t("связь прервалась");
    return L.t("не получилось");
  }
  void maybeCheckUpdates() {
    long last = getSharedPreferences("at", MODE_PRIVATE).getLong("update_check", 0);
    // Найденное обновление переживает перезапуск сервиса: иначе строка состояния обнулялась,
    // а кнопка «обновить» оставалась — экран говорил две разные вещи одновременно.
    if (System.currentTimeMillis() - last < UPDATE_EVERY) { upd(update == null ? "" : Updates.describe(myCode(), update)); return; }
    checkUpdates(false);
  }
  // ---- Телеметрия по согласию человека (Telemetry, bot/handlers/telemetry.js): раз в сутки — пакет статистики
  // в топик «Телеметрия» группы разработчика, по кнопке в меню реплики — её звук. Без «да» не уходит ничего.
  // Накопленное за период — из настроек в onCreate: в инициализаторе поля у службы ещё нет контекста.
  final Telemetry.Counters tele = new Telemetry.Counters(System.currentTimeMillis());
  volatile String teleBase = null;                       // стенд: --es telemetrybase http://127.0.0.1:…
  volatile boolean teleGate, teleWiener, teleMusic, teleBusy;
  String prefOrNull(String k) { try { return getSharedPreferences("at", MODE_PRIVATE).getString(k, null); } catch (Throwable e) { return null; } }
  File teleDir() { return new File(getFilesDir(), "telemetry"); }
  void saveTele() { try { getSharedPreferences("at", MODE_PRIVATE).edit().putString("tele_counters", tele.save()).apply(); } catch (Throwable e) { } }
  public String telemetry() { return getSharedPreferences("at", MODE_PRIVATE).getString("telemetry", Telemetry.ASK); }

  /** Согласие на статистику — из окна согласия, переключателя в настройках или стенда. «Да» начинает период
   *  с чистого листа (до согласия ничего не копилось), «нет» стирает накопленное и записанные сбои. */
  public void setTelemetry(String v) {
    SharedPreferences p = getSharedPreferences("at", MODE_PRIVATE);
    boolean was = Telemetry.YES.equals(p.getString("telemetry", Telemetry.ASK)), yes = Telemetry.YES.equals(v);
    SharedPreferences.Editor e = p.edit().putString("telemetry", v);
    if (yes && !was) { tele.take(System.currentTimeMillis()); e.putLong("tele_exit_at", System.currentTimeMillis()); }   // tele_sent не трогаем: в первый раз он и так 0
    if (!yes) { tele.take(System.currentTimeMillis()); File[] fs = teleDir().listFiles(); if (fs != null) for (File f : fs) f.delete(); }
    e.putString("tele_counters", tele.save()).apply();
    Telemetry.collect = yes;
    log(yes ? "📊 статистика разработчику: отправляю раз в сутки" : Telemetry.NO.equals(v) ? "📊 статистика разработчику: не отправляю" : "📊 статистика разработчику: спрошу");
  }
  String teleLine() {
    return "согласие «" + telemetry() + "», с прошлой отправки " + (getSharedPreferences("at", MODE_PRIVATE).getLong("tele_sent", 0) == 0 ? "не отправлялось"
        : (System.currentTimeMillis() - getSharedPreferences("at", MODE_PRIVATE).getLong("tele_sent", 0)) / 60000 + " мин") + ", сбоев в очереди " + Telemetry.crashFiles(teleDir()).size()
        + ", счётчики " + tele.save();
  }

  /** Пакет статистики — раз в сутки, когда есть сеть; force — стенд. Счётчики забираются; не ушло — возвращаются. */
  void maybeSendTelemetry(boolean force) {
    final SharedPreferences p = getSharedPreferences("at", MODE_PRIVATE);
    if (!Telemetry.YES.equals(p.getString("telemetry", Telemetry.ASK)) || teleBusy) return;
    if (!force && System.currentTimeMillis() - p.getLong("tele_sent", 0) < Telemetry.EVERY) return;
    if (!online()) { if (force) log("📊 нет сети — статистика уйдёт позже"); return; }
    teleBusy = true;
    new Thread(() -> {
      long now = System.currentTimeMillis();
      Telemetry.Counters taken = tele.take(now);
      List<File> files = Telemetry.crashFiles(teleDir());
      try {
        JSONArray cr = Telemetry.crashes(files);
        long exitAt = exits(cr, p.getLong("tele_exit_at", now));
        String body = Telemetry.packet(teleApp(), teleDevice(), taken.json(now, loadMsTotal()), cr);
        Telemetry.post((teleBase != null ? teleBase : Telemetry.BASE) + "/t", body, "Falar/" + myName());
        for (File f : files) f.delete();
        p.edit().putLong("tele_sent", now).putLong("tele_exit_at", exitAt).putString("tele_counters", tele.save()).apply();
        log("📊 статистика ушла разработчику: " + body.length() + " байт, фраз " + (taken.pt + taken.ru) + ", сбоев " + cr.length());
      } catch (Throwable e) {
        tele.merge(taken); saveTele();
        log("📊 статистику отправить не вышло: " + why(e));
      } finally { teleBusy = false; }
    }, "telemetry").start();
  }

  /** Сбои, которых не видит свой обработчик (Android 11+): в библиотеке, зависание, нехватка памяти — после since. */
  long exits(JSONArray cr, long since) {
    long last = since;
    if (Build.VERSION.SDK_INT < 30) return last;
    try {
      for (ApplicationExitInfo x : getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(getPackageName(), 0, 16)) {
        String k = Telemetry.exitKind(x.getReason());
        if (k == null || x.getTimestamp() <= since || cr.length() >= Telemetry.MAX_CRASHES) continue;
        if (x.getProcessName() != null && x.getProcessName().endsWith(":npu")) continue;   // NPU — своей записью (teleNpu)
        String d = x.getDescription() == null ? "" : Telemetry.cut(x.getDescription(), 120);
        cr.put(new JSONObject().put("at", x.getTimestamp() / 1000).put("kind", k).put("what", d).put("pss_mb", x.getPss() / 1024)
            .put("state", Telemetry.importanceState(x.getImportance())));
        last = Math.max(last, x.getTimestamp());
      }
    } catch (Throwable e) { log("📊 причины прошлых выходов не прочитались: " + e); }
    return last;
  }

  /** Сборка: версия, полная или облегчённая, язык надписей, включённые модули. */
  JSONObject teleApp() throws JSONException {
    JSONArray m = new JSONArray();
    for (String x : modules) m.put(x);
    return new JSONObject().put("name", myName()).put("code", myCode()).put("slim", slimBuild()).put("npu", npuBuild()).put("ui", L.lang).put("modules", m);
  }

  /** Телефон без номера и имени владельца: модель, процессор, Android и прошивка, память, обработка звука. */
  JSONObject teleDevice() throws JSONException {
    JSONObject d = new JSONObject().put("maker", Build.MANUFACTURER).put("model", Build.MODEL).put("android", Build.VERSION.RELEASE)
        .put("sdk", Build.VERSION.SDK_INT).put("build", Telemetry.cut(String.valueOf(Build.DISPLAY), 80))
        .put("ram_gb", Math.round(totalRam() / 1e9)).put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "")
        .put("cores", Runtime.getRuntime().availableProcessors()).put("lang", Locale.getDefault().getLanguage());
    if (Build.VERSION.SDK_INT >= 31) d.put("soc", (Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL).trim());
    JSONObject fx = new JSONObject();
    try { fx.put("ns", android.media.audiofx.NoiseSuppressor.isAvailable()).put("agc", android.media.audiofx.AutomaticGainControl.isAvailable())
        .put("aec", android.media.audiofx.AcousticEchoCanceler.isAvailable()); } catch (Throwable e) { }
    return d.put("fx", fx);
  }

  /** Последняя загрузка моделей, мс: настройка load_ms — «распознавание,перевод,озвучка,прочее». */
  long loadMsTotal() {
    long sum = 0;
    for (String x : String.valueOf(prefOrNull("load_ms")).split(",")) { try { sum += Long.parseLong(x.trim()); } catch (NumberFormatException e) { } }
    return sum;
  }

  /** Звук реплики idx — разработчику, по кнопке и с отметкой согласия человека на записи. said — как сказано на
   *  самом деле (человек мог поправить). done на главном потоке: номер записи (> 0) или причина неудачи. */
  public void donateAudio(final int idx, final String said, final java.util.function.BiConsumer<Long, String> done) {
    new Thread(() -> {
      long n = 0; String why = null;
      try {
        String[] t = chats == null ? null : chats.turn(idx);
        File f = chats == null ? null : chats.audioOf(idx);
        String mime = f == null ? null : Telemetry.mimeOf(f.getName());
        if (t == null || f == null || mime == null) throw new java.io.IOException(L.t("у этой реплики нет звука"));
        if (f.length() > Telemetry.MAX_AUDIO) throw new java.io.IOException(L.t("запись слишком длинная"));
        long durMs = 0;
        try { MediaMetadataRetriever mr = new MediaMetadataRetriever(); mr.setDataSource(f.getAbsolutePath());
          durMs = Long.parseLong(mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)); mr.release(); } catch (Throwable e) { }
        if (durMs <= 0 && f.getName().endsWith(".wav")) durMs = (f.length() - 44) / 32;   // 16 кГц, моно, 16 бит
        byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
        String body = Telemetry.audio(teleApp(), new JSONObject().put("maker", Build.MANUFACTURER).put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE), t[0].startsWith("pt") ? "pt" : "ru", durMs, t[1], said, mime, b);
        n = Telemetry.number(Telemetry.post((teleBase != null ? teleBase : Telemetry.BASE) + "/audio", body, "Falar/" + myName()));
        if (n <= 0) throw new java.io.IOException(L.t("бот не дал номер записи"));
        log("📊 звук реплики " + (idx + 1) + " ушёл разработчику: № " + n + ", " + b.length / 1024 + " КБ");
      } catch (Throwable e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        why = m.startsWith("HTTP 429") ? L.t("на сегодня записей хватит — попробуйте завтра")
            : m.startsWith("HTTP ") ? L.t("бот не принял запись") + " (" + m.replaceAll("^HTTP (\\d+).*", "$1") + ")"
            : e instanceof java.net.UnknownHostException || e instanceof java.net.SocketTimeoutException || e instanceof java.net.ConnectException
              ? L.t("нет связи — попробуйте позже")
            : e instanceof java.io.IOException && !m.isEmpty() ? m : why(e);
        log("📊 звук реплики не ушёл: " + (m.isEmpty() ? String.valueOf(e) : m));
      }
      final long fn = n; final String fw = why;
      main.post(() -> done.accept(fn, fw));
    }, "donate").start();
  }

  /** Проверка новой версии. Раз в сутки сама, по кнопке — когда попросят. Ошибку не прячем:
   *  «обновлений нет» и «проверить не вышло» — разные вещи, и молчание вместо второго означало
   *  бы, что приложение навсегда перестало обновляться, а снаружи это незаметно. */
  public void checkUpdates(final boolean manual) {
    if (updateBusy) return;
    updateBusy = true; upd(L.t("Проверяю…"));
    new Thread(() -> {
      try {
        if (!online()) { upd(L.t("нет сети — проверю позже")); return; }
        String base = updateBase == null || updateBase.isEmpty() ? Updates.LATEST : updateBase;
        Updates.Info i = Updates.parse(get(base), slimBuild(), npuBuild());
        getSharedPreferences("at", MODE_PRIVATE).edit().putLong("update_check", System.currentTimeMillis()).apply();
        int my = myCode();
        if (Updates.newer(my, i)) {
          update = i;
          String m = Updates.describe(my, i);
          upd(m + (i.notes.isEmpty() ? "" : "\n" + i.notes));
          log("⬆ " + m + (i.notes.isEmpty() ? "" : " — " + i.notes));
          notify(L.f("%s — «Настройки», кнопка обновления", m));
        } else {
          update = null; upd(L.t("установлена последняя версия"));
          if (manual) log("⬆ обновлений нет, установлена " + myName());
        }
      } catch (Throwable t) {
        upd(L.f("проверить не вышло — %s", why(t)));
        log("⬆ проверка обновления не вышла: " + t);
      } finally { updDone(); }
    }, "update-check").start();
  }
  String get(String url) throws java.io.IOException {
    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
    c.setConnectTimeout(10000); c.setReadTimeout(15000); c.setInstanceFollowRedirects(true);
    c.setRequestProperty("User-Agent", "Falar/" + myName());
    try {
      int code = c.getResponseCode();
      if (code != 200) throw new java.io.IOException("HTTP " + code);
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
      try (java.io.InputStream in = c.getInputStream()) { byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) bo.write(b, 0, n); }
      return new String(bo.toByteArray(), "UTF-8");
    } finally { c.disconnect(); }
  }
  /** Скачать и отдать системному установщику. Сумма считается на лету и сверяется до установки:
   *  обновление — самый прямой способ подсунуть человеку чужое приложение, и полагаться на то,
   *  что по дороге ничего не подменили, тут нельзя. */
  public void installUpdate() {
    final Updates.Info i = update;
    if (i == null || updateBusy) return;
    updateBusy = true;
    new Thread(() -> {
      File dir = new File(getExternalFilesDir(null), "update"); dir.mkdirs();
      File[] old = dir.listFiles(); if (old != null) for (File x : old) x.delete();   // недокачанное с прошлого раза
      File f = new File(dir, i.apk);
      try {
        String base = updateBase == null || updateBase.isEmpty() ? Updates.LATEST : updateBase;
        upd(L.f("Скачиваю %s…", i.name));
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(i.url(base)).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Falar/" + myName());
        long done = 0;
        try {
          if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
          try (java.io.InputStream in = c.getInputStream(); java.io.OutputStream o = new java.io.BufferedOutputStream(new java.io.FileOutputStream(f), 1 << 18)) {
            byte[] b = new byte[1 << 16]; int n; long tick = 0;
            while ((n = in.read(b)) > 0) {
              o.write(b, 0, n); md.update(b, 0, n); done += n;
              if (done - tick > (1 << 21)) { tick = done; upd(L.f("Скачиваю %s: %d %%", i.name, i.size > 0 ? done * 100 / i.size : 0)); }
            }
          }
        } finally { c.disconnect(); }
        if (done != i.size) throw new java.io.IOException("размер не сошёлся: " + done + " вместо " + i.size);
        String got = ModelStore.hex(md.digest());
        if (!got.equalsIgnoreCase(i.sha256)) { f.delete(); upd(L.t("Файл не сошёлся по контрольной сумме — не ставлю")); log("⬆ контрольная сумма обновления не сошлась, файл выброшен"); return; }
        upd(L.f("Устанавливаю %s…", i.name)); log("⬆ обновление скачано и сверено, отдаю установщику");
        install(f);
        f.delete();          // установщик уже скопировал файл в свою сессию: 83 МБ незачем держать
      } catch (Throwable t) {
        f.delete(); upd(L.f("обновление не скачалось — %s", why(t))); log("⬆ обновление не скачалось: " + t);
      } finally { updDone(); }
    }, "update-install").start();
  }
  void install(File apk) throws java.io.IOException {
    android.content.pm.PackageInstaller pi = getPackageManager().getPackageInstaller();
    android.content.pm.PackageInstaller.SessionParams p =
        new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
    p.setAppPackageName(getPackageName());
    int id = pi.createSession(p);
    android.content.pm.PackageInstaller.Session ses = pi.openSession(id);
    try {
      try (java.io.OutputStream o = ses.openWrite("falar", 0, apk.length()); java.io.InputStream in = new java.io.FileInputStream(apk)) {
        byte[] b = new byte[1 << 16]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n);
        ses.fsync(o);
      }
      PendingIntent pe = PendingIntent.getService(this, 7, new Intent(this, TranslatorService.class).setAction(ACT_INSTALLED),
          PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
      ses.commit(pe.getIntentSender());
    } finally { ses.close(); }
  }

  static final int CLOUD_BUDGET = 6000;
  /** Пересмотр всего разговора бесплатной облачной моделью: по кнопке или по интервалу. В снимок
   *  идёт разговор с конца в пределах бюджета знаков; номера реплик — по порядку в снимке, а
   *  применяются правки по меткам `at`, потому что за время запроса реплики могли удалиться. */
  void cloudReview(final boolean manual) {
    if (!cloudReady()) { log(mod(Modules.CLOUD) ? "☁ выключено: нет ключа OpenRouter (models/openrouter.json)" : "☁ модуль «Облако» выключен"); return; }
    if (chats == null || chats.size() == 0) { log("☁ нечего уточнять"); hint(L.t("нечего уточнять")); return; }
    if (!cloudConsent()) { log("☁ нет согласия на отправку разговора"); hint(L.t("нужно согласие на отправку разговора в облако")); return; }
    if (cloudBusy) { log("☁ запрос уже в работе"); return; }
    cloudBusy = true; busy("cloud", L.k("пересматриваю разговор в облаке…"), 0, 0);   // ход — на экране в реплике, подсказка в шапке его повторяла бы
    final long chatId = chats.current;
    cloudWorker.submit(() -> {
      try {
        List<String[]> all = chats.dialog();             // снимки — не диалог и без согласия на их отправку
        List<String[]> rows = new ArrayList<>(); int chars = 0;
        for (int k = all.size() - 1; k >= 0; k--) {
          String[] r = all.get(k); String ln = line(0, r[0], cloudWho(r[7]), r[1], r[2]);
          if (chars + ln.length() > CLOUD_BUDGET && !rows.isEmpty()) break;
          chars += ln.length(); rows.add(0, r);
        }
        StringBuilder tr = new StringBuilder(); Map<Integer, String[]> byN = new HashMap<>();
        for (int n = 1; n <= rows.size(); n++) { String[] r = rows.get(n - 1); byN.put(n, r); tr.append(line(n, r[0], cloudWho(r[7]), r[1], r[2])); }
        String topic = topicLine();
        StringBuilder gl = new StringBuilder();
        for (String[] t : chats.terms()) { if (gl.length() > 0) gl.append("; "); gl.append(t[0]).append('=').append(t[1]); }
        long t0 = System.nanoTime();
        String out = cloud.review(tr.toString(), topic, gl.toString(), chats.memo);
        long ms = (System.nanoTime() - t0) / 1000000;
        String trail = String.join(" · ", new ArrayList<>(cloud.trail));
        if (!trail.isEmpty()) { log("☁ след перебора: " + trail); tsv("cloud_trail", trail); }
        if (out == null) {
          log("☁ не вышло за " + ms + " мс: " + cloud.lastError);
          hint(L.t(cloud.rateLimited ? "улучшить не вышло — лимит запросов на сегодня" : cloud.lastFail == Cloud.F_NET ? "улучшить не вышло — нет связи" : "улучшить не вышло"));
          tsv("cloud_review_fail", "" + rows.size(), "" + chars, "" + ms, cloud.lastError);
          if (!manual && (cloud.rateLimited || cloud.lastFail == Cloud.F_NET)) { cloudBackoff = Math.min(8, cloudBackoff * 2); log("☁ интервал пересмотра удвоен: " + (cloudEvery * cloudBackoff) + " реплик до следующего ручного нажатия"); }
          return;
        }
        if (chats.current != chatId) { log("☁ разговор сменился, пока шёл пересмотр — ответ отброшен"); return; }
        if (!rows.isEmpty()) { lastCloudAt = Long.parseLong(rows.get(rows.size() - 1)[6]); lastCloudChat = chatId; }
        final Cloud.Review r = Cloud.Review.parse(out);
        int fixed = 0, learned = 0, masked = 0; String lastFix = null; final long chatLast = chats.lastAt(); StringBuilder wrongLang = new StringBuilder();
        Turn[] h; synchronized (history) { h = history.toArray(new Turn[0]); }
        for (Map.Entry<Integer, String> e : r.fixes.entrySet()) {
          String[] row = byN.get(e.getKey()); if (row == null) continue;
          long at = Long.parseLong(row[6]); String dir = row[0]; String fx = e.getValue();
          // Правка должна быть на языке цели реплики: кириллица для pt-реплик, латиница для ru-реплик.
          // Иначе это перевод не в ту сторону или эхо инструкции — на устройстве модели присылали и то, и другое.
          boolean cyr = fx.matches("(?s).*\\p{IsCyrillic}.*");
          if (dir.endsWith("ru") != cyr) { wrongLang.append(wrongLang.length() > 0 ? ", " : "").append(e.getKey()); continue; }
          if (dir.endsWith("pt")) fx = TextRules.toBrazilian(fx);
          if (Phrasebook.norm(fx).equals(Phrasebook.norm(row[2]))) continue;
          if (!chats.fixByAt(at, fx, Chats.BY_CLOUD)) continue;
          fixed++;
          for (Turn t : h) if (t.at == at) t.refined = fx;
          int lf = learnFix(dir, row[1], fx, Chats.BY_CLOUD); if (lf == 1) learned++; else if (lf < 0) masked++;
          if (at == chatLast) { lastFix = fx; if (at == lastAt) lastDst = fx; }
        }
        boolean named = false;
        if (!r.topic.isEmpty()) { chats.setTopic(r.topic); named = chats.nameFromTopic(r.topic); }
        // Память переписывается целиком: облако получило прежнюю и дополнило её новыми репликами.
        // Вписанную человеком не трогаем — только говорим, что ответ был.
        String memoNote = r.memo.isEmpty() ? "" : chats.setMemo(r.memo, Chats.BY_CLOUD) ? " · память обновлена (" + r.memo.length() + " зн.)"
            : Chats.BY_USER.equals(chats.memoBy) ? " · память ваша, не тронута" : "";
        int pairs = r.terms.isEmpty() ? 0 : chats.addTerms(r.terms, Chats.BY_CLOUD);
        // Собеседники: что каждый говорит и имя, если назвался. Имя, вписанное человеком, не трогаем.
        int spkN = 0;
        if (!r.speakers.isEmpty()) {
          Map<Integer, String> says = new LinkedHashMap<>();
          for (Map.Entry<Integer, String[]> e : r.speakers.entrySet()) {
            if (chats.voices.get(e.getKey()) == null) continue;              // номер, которого в разговоре нет
            if (!e.getValue()[0].isEmpty()) chats.nameVoice(e.getKey(), e.getValue()[0], "auto");
            says.put(e.getKey(), e.getValue()[1]);
          }
          spkN = chats.voiceSays(says);
        }
        // Пара из глоссария — перевод слова для изучения: облачная пара знает контекст, одиночный MT нет.
        if (learn != null) for (String[] t : r.terms) { String w = t[0].trim().toLowerCase(Locale.ROOT); if (w.length() >= 3 && w.matches("\\p{L}+") && learn.inCorpus(w)) learn.putWordRu(w, t[1]); }
        if (!r.names.isEmpty()) synchronized (pendingNames) {
          for (String[] nm : r.names) { boolean dup = false; for (String[] pn : pendingNames) if (pn[0].equalsIgnoreCase(nm[0])) dup = true; if (!dup) pendingNames.add(nm); }
        }
        if (fixed == 0 && pairs == 0) log("☁ ответ без применимых правок, первые 300 знаков: " + out.replace('\n', ' ').substring(0, Math.min(300, out.length())));
        String sum = "☁ ушло " + rows.size() + " реплик, " + chars + " знаков · " + cloud.lastUsed + " за " + ms + " мс · правок " + fixed
            + (learned > 0 ? " (в выученное " + learned + ")" : "") + (masked > 0 ? " (с масками мимо " + masked + ")" : "")
            + (wrongLang.length() > 0 ? " · не на языке цели: " + wrongLang : "") + ", пар " + pairs
            + (r.names.isEmpty() ? "" : ", имён " + r.names.size()) + (spkN > 0 ? ", собеседников " + spkN : "") + (r.topic.isEmpty() ? "" : " · тема: " + r.topic) + (named ? " (стала названием)" : "") + memoNote;
        log(sum); tsv("cloud_review", "" + rows.size(), "" + chars, cloud.lastUsed, "" + ms, "" + fixed, "" + pairs, "" + r.names.size(), r.topic, "" + r.memo.length());
        // На экране — только итог для человека: модель, знаки, пары и память — в журнале (строка выше),
        // а не в шапке, которую видит и собеседник (владелец 01.10).
        hint(fixed > 0 ? L.f("улучшено · исправлено фраз: %d", fixed) : L.t("улучшено · исправлять нечего"));
        final String fLastFix = lastFix; final String[] lastRow = all.isEmpty() ? null : all.get(all.size() - 1);
        final Listener l = listener;
        if (l != null) main.post(() -> { l.onHistory(); if (fLastFix != null && lastRow != null) l.onTurn(lastRow[0], lastRow[1], fLastFix, true); if (!r.names.isEmpty()) l.onNames(new ArrayList<>(r.names), manual); });
        if (manual && fLastFix != null && lastRow != null && !silent) { try { speakChosen(lastRow[0].substring(3), fLastFix); } catch (Throwable e) { log("☁ озвучить не вышло: " + e); } }
      } catch (Throwable e) { Log.e(TAG, "cloud", e); log("☁ ошибка пересмотра: " + e); }
      finally { cloudBusy = false; hint(null); busy("cloud", null, 0, 0); }
    });
  }

  /** Правка распознанного исходника реплики владельца (ru2pt): перевод заново, реплика заменяется
   *  на месте с новой меткой. Направление закреплено — правится русская фраза владельца. */
  public void reTranslate(final int idx, final String newSrc) {
    if (chats == null || eng == null || newSrc == null || newSrc.trim().isEmpty()) return;
    worker.submit(() -> { try {
      String[] t = chats.turn(idx); if (t == null) { log("✎ реплики " + (idx + 1) + " нет"); return; }
      final long oldAt = Long.parseLong(t[6]);
      final Once r = translateOnce("ru2pt", newSrc.trim(), false, false);
      long at = chats.replaceTurn(idx, r.asr, r.mt);
      if (at == 0) { log("✎ не удалось заменить реплику " + (idx + 1)); return; }
      if (Telemetry.collect && !standNow()) { tele.edit(t[1], r.asr); saveTele(); }
      final boolean last = idx == chats.size() - 1;
      synchronized (history) { for (Turn h : history) if (h.at == oldAt) h.dropped = true; }   // даже если поток озвучки уже взял её из очереди
      if (last || oldAt == lastAt) {
        sayQ.removeIf(it -> it.length > 4 && it[4] instanceof Turn && ((Turn) it[4]).at == oldAt);   // старый перевод не должен прозвучать
        lastDir = r.dir; lastSrc = r.asr; lastDst = r.mt; lastMaskedSrc = r.maskedSrc; lastMaskedDst = r.maskedMt; lastSlots = r.slots; lastAt = at;
        lastDoubt = null;                          // текст исправил человек — пометки распознавателя к нему не относятся
      }
      rebuildHistory();
      log("✎ реплика " + (idx + 1) + " исправлена: " + r.asr + " → " + r.mt + " · " + r.tag);
      final Listener l = listener;
      if (l != null) main.post(() -> { l.onHistory(); if (last) l.onTurn(r.dir, r.asr, r.mt, false); });
      if (last && !silent) speakTurn(r.dir, r.tgt, r.mt, r.cacheable, null);
    } catch (Throwable e) { log("✎ ошибка правки: " + e); } });
  }
  /** Правка перевода человеком: в реплику как fixed/by=user, по желанию — пин. Пин ложится
   *  маскированным; правка с числами и именами закрепляется, только если их значения нашлись
   *  в ней и вернулись в плейсхолдеры. Возвращает, что вышло. */
  public String fixTranslation(int idx, String fixed, boolean pin) {
    if (chats == null || fixed == null || fixed.trim().isEmpty()) return "пусто";
    String[] t = chats.turn(idx); if (t == null) return "нет реплики";
    final String dir = t[0], src = t[1];
    String fx0 = fixed.trim(); if (dir.endsWith("pt")) fx0 = TextRules.toBrazilian(fx0);
    final String fx = fx0;
    if (!chats.fixTurn(idx, fx, Chats.BY_USER)) return "перевод не изменился";
    final long at = Long.parseLong(t[6]); final boolean last = idx == chats.size() - 1;
    synchronized (history) { for (Turn h : history) if (h.at == at) { h.refined = fx; if (last) h.dropped = true; } }   // произносим сами ниже, а не из очереди
    String msg = "✎ перевод реплики " + (idx + 1) + " исправлен: " + fx;
    if (pin && pb != null) {
      TextRules.Masked mk = maskOf(dir, src);
      String pf = mk.slots.isEmpty() ? fx : remask(fx, mk.slots, dir.substring(3));
      if (pf == null) msg += " · пин не поставлен: числа или имена в правке не совпали с исходником";
      else { pb.pin(dir, mk.text, pf); msg += " · 📌 закреплён · " + pb.stats(); }
    }
    if (last) { lastDst = fx; sayQ.removeIf(it -> it.length > 4 && it[4] instanceof Turn && ((Turn) it[4]).at == at); }
    log(msg);
    final Listener l = listener;
    if (l != null) main.post(() -> { l.onHistory(); if (last) l.onTurn(dir, src, fx, true); });
    if (last && !silent) worker.submit(() -> { try { speakChosen(dir.substring(3), fx); } catch (Throwable e) { log("🔊 " + e); } });
    return msg;
  }
  /** «Переспросить» (RepeatAsk, экспериментально): по реплике idx попросили собеседника повторить — пометка в
   *  разговоре (`again`), строка журнала, счётчик статистики; просьба звучит по-португальски, если есть голос и
   *  это не молчаливый прогон стенда. */
  public void askRepeat(int idx, String phrase) {
    if (chats == null || !chats.markAgain(idx, System.currentTimeMillis())) return;
    if (Telemetry.collect && !standNow()) { tele.again(); saveTele(); }
    log("🔁 попросили повторить: " + phrase + (silent ? " · без озвучки (молчаливый режим)" : ""));
    final Listener l = listener;
    if (l != null) main.post(() -> { l.onHistory(); l.onAsked(); });
    if (eng != null && !silent) worker.submit(() -> { try { speakOut("pt", phrase); } catch (Throwable e) { log("🔊 " + e); } });
  }
  /** Произнести реплику ещё раз: улучшенный перевод, если он есть. */
  public void sayTurn(int idx) {
    if (chats == null || eng == null) return;
    String[] t = chats.turn(idx); if (t == null) return;
    final String tgt = t[0].substring(3), text = t[2];
    worker.submit(() -> { try { speakOut(tgt, text); } catch (Throwable e) { log("🔊 " + e); } });
  }

  /** Метка стенда (Chats, поле `stand`). «stand 1|0» — явный выбор (standSet); стендовые входы (STAND_IN,
   *  «silent 1», «feedonly 1») возвращают решение автоматике и держат метку STAND_MS; обычный запуск
   *  человеком снимает всё — как молчаливый режим. */
  void standFrom(Intent i) {
    long now = System.currentTimeMillis();
    if (i.hasExtra("stand")) {
      boolean on = "1".equals(i.getStringExtra("stand"));
      standSet = on; standUntil = on ? now + STAND_MS : 0;
      log(on ? "🧪 стенд: реплики помечаются стендовыми — «Слова» их не считают" : "↺ стенд: реплики живые (stand 0)");
      return;
    }
    boolean in = "1".equals(i.getStringExtra("silent")) || "1".equals(i.getStringExtra("feedonly"));
    for (String k : STAND_IN) if (i.hasExtra(k)) in = true;
    boolean human = i.getBooleanExtra("fromUi", false) && !i.hasExtra("silent") && !i.hasExtra("fixdir");
    if (in) {
      if (standUntil < now || standSet != null) log("🧪 стенд: реплики помечаются стендовыми — «Слова» их не считают");
      standSet = null; standUntil = now + STAND_MS;
    } else if (human && (standUntil != 0 || standSet != null)) { standSet = null; standUntil = 0; log("↺ стенд: реплики снова живые"); }
  }
  /** Реплика стендовая: явный выбор; без него — стендовый режим (молчаливый, глухой микрофон) или недавняя
   *  стендовая команда. */
  boolean standNow() {
    Boolean s = standSet; long now = System.currentTimeMillis();
    if (s != null) return s && now < standUntil;
    return silent || feedOnly || now < standUntil;
  }

  /** «Хранить звук собеседников» — из настроек и со стенда. Выключение записанное не трогает:
   *  удалить его — отдельная кнопка с вопросом. */
  public void setKeepAudio(boolean on) {
    keepAudio = on;
    getSharedPreferences("at", MODE_PRIVATE).edit().putBoolean("keep_audio", on).apply();
    log(on ? "🎙 звук собеседников хранится в разговоре на телефоне, пока разговор не удалён" : "🎙 звук собеседников больше не пишется; записанное осталось");
  }
  /** Сколько занимает живой звук: {реплик, байт}. */
  public long[] audioSize() { Chats c = chats; return c == null ? new long[]{0, 0} : c.audioSize(); }
  /** «Удалить звук, оставить текст». */
  public long[] dropAllAudio() {
    Chats c = chats; if (c == null) return new long[]{0, 0};
    long[] was = c.dropAllAudio();
    log("🎙 звук удалён: " + was[0] + " реплик, " + ModelStore.mb(was[1]) + " МБ — текст разговоров на месте");
    return was;
  }

  /** Записать звук реплики в фоне: реплика уже в разговоре со ссылкой на файл, а файл появится через
   *  миллисекунды. Реплику удалили, пока он писался, или нажали «Удалить звук» — файл не остаётся
   *  (Chats.claimAudio, audioGen). Не вышло — реплика остаётся без звука, недописанное уберёт уборка. */
  void saveClip(final float[] pcm, final int sr, final File f) {
    final Chats c = chats; final int gen = c.audioGen;
    clipIo.submit(() -> {
      long t = System.nanoTime();
      try {
        f.getParentFile().mkdirs();
        ClipCodec.encode(pcm, sr, f, 0);
        if (c.audioGen != gen || !c.claimAudio(f.getName())) { f.delete(); log("🎙 звук реплики не сохранён: реплику или звук удалили, пока он писался"); return; }
        tsv("clip", f.getName(), String.valueOf(f.length()), String.valueOf((System.nanoTime() - t) / 1000000));
        zipLater();
      } catch (Throwable e) { new File(f.getPath() + ".part").delete(); log("🎙 звук реплики не записался: " + e); }
    });
  }

  /** Сжатие WAV в Opus — в затишье (владелец 03.10: «вав файлы сильно большие, их нужно пережимать перед
   *  хранением» и «отбор — фоном, вне времени активной деятельности»). WAV — только буфер до ближайшей паузы:
   *  в затишье он сжимается и удаляется; между кадрами кодека сжатие уступает живому пути (quietFor), и
   *  заговорили — оно ждёт на границе кадра. Реплика находит сжатый файл по имени без расширения (Clips.find). */
  final java.util.concurrent.atomic.AtomicBoolean zipQueued = new java.util.concurrent.atomic.AtomicBoolean(false);
  void zipLater() {
    if (!Clips.canZip(Build.VERSION.SDK_INT) || chats == null || !zipQueued.compareAndSet(false, true)) return;
    learnIo.submit(this::zipPending);
  }
  void zipPending() {
    try {
      while (running) {
        zipQueued.set(false);                          // WAV, пришедший во время сжатия, поставит задачу снова
        File[] w = chats.audio().listFiles((d, n) -> n.endsWith(".wav"));
        if (w == null || w.length == 0) return;
        Arrays.sort(w, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        int n = 0; long was = 0, now = 0, t = System.nanoTime();
        for (File f : w) {
          if (!awaitQuiet(QUIET_MS)) return;
          long len = f.length(); File z = zipOne(f);
          if (z != null) { n++; was += len; now += z.length(); }
        }
        if (n > 0) log(String.format(Locale.ROOT, "🎙 звук сжат в затишье: %d реплик, %s → %s МБ за %.1f с", n, ModelStore.mb(was), ModelStore.mb(now), (System.nanoTime() - t) / 1e9));
      }
    } catch (InterruptedException e) { zipQueued.set(false); }
  }
  /** Один WAV → Opus. WAV удалили, пока он сжимался (удалили реплику или весь звук), — сжатое не остаётся. */
  File zipOne(File wav) {
    File out = new File(wav.getParentFile(), Clips.base(wav.getName()) + "." + Clips.ZIP_EXT);
    try {
      int[] r = new int[1]; float[] x = ClipCodec.readWav(wav, r);
      long t = System.nanoTime();
      ClipCodec.encode(x, r[0], out, Clips.ZIP_BITRATE, Clips.ZIP_COMPLEXITY, () -> { if (!awaitQuiet(QUIET_MS)) throw new InterruptedException(); });
      if (!wav.exists()) { out.delete(); return null; }
      wav.delete();
      tsv("clipzip", out.getName(), String.valueOf(x.length), String.valueOf(out.length()), String.valueOf((System.nanoTime() - t) / 1000000));
      return out;
    } catch (Throwable e) {
      new File(out.getPath() + ".part").delete();
      if (!(e instanceof java.io.InterruptedIOException)) log("🎙 сжатие звука «" + wav.getName() + "»: " + e);
      return null;
    }
  }

  /** Человек нажал FALAR или «Слушать» на экране: дальше речь живая, метка стенда снимается. Иначе
   *  стенд, бросивший прогон без «stand 0», ещё до 30 минут помечал бы реплики владельца, начавшего
   *  говорить при уже открытом экране (разбор кода 03.10). */
  public void humanTouch() {
    boolean was = standNow();
    standSet = false; standUntil = 0;
    if (was) log("↺ стенд: человек у экрана — реплики снова живые");
  }

  /** «Послушать, как сказали»: живой звук реплики idx текущего разговора — тем же путём, что озвучка.
   *  Поэтому микрофон на это время глохнет (иначе слушание распознало бы запись как новую реплику), а
   *  перебивание работает, как на озвучке. Явная просьба: звучит при любом «Что озвучивать». */
  public void playClip(int idx) {
    if (chats == null) return;
    final File f = chats.audioOf(idx); final String[] t = chats.turn(idx);
    if (f == null || t == null) { hint(L.t("🎙 у этой реплики нет записанного звука")); log("🎙 у реплики " + idx + " нет записанного звука"); return; }
    playFile(f, t[1]);
  }
  /** Стенд: одно предложение реплики idx — по её разрезу (Chats.cutsOf, Clips.range), как ▶ у примера. */
  void playClipSent(int idx, int sent) {
    File f = chats.audioOf(idx); String[] t = chats.turn(idx); int[] cu = chats.cutsOf(idx);
    if (f == null || t == null) { log("🎙 у реплики " + idx + " нет записанного звука"); return; }
    int sents = Cards.split(t[1]).length;
    log("🎙 стенд: предложение " + sent + " из " + sents + (cu == null ? " — разреза нет, звучит вся реплика" : " · разрез " + java.util.Arrays.toString(cu) + " мс"));
    playFile(f, t[1], cu, sent, sents);
  }
  /** «Скажите сами» (Practice): та же запись, что у удержания FALAR, но звук — не реплика: распознаётся и
   *  сверяется с фразой карточки, в разговор, в голоса и на диск не ложится. Пока кнопку держат, поднят
   *  recording — фоновая работа «Слов» ждёт (quietFor). */
  public interface PracticeDone { void done(Practice.Result r, float[] voice); }
  volatile String practiceTarget; volatile PracticeDone practiceCb;
  public void practiceStart(String target, PracticeDone cb) {
    practiceTarget = target; practiceCb = cb;
    pttStart("pt2ru");
  }
  void practiceRun(String target, float[] all, PracticeDone cb) {
    busy("live", L.k("распознаю…"), 0, 0);
    try {
      Engine e = eng;
      if (e == null || all.length < 16000 / 3) { log("🎙 скажите сами: " + (e == null ? "движок ещё грузится" : "слишком коротко — держите кнопку, пока говорите")); main.post(() -> cb.done(null, all)); return; }
      long t0 = System.nanoTime(); String asr = e.asr("pt", all, 16000);
      Practice.Result r = Practice.check(target, asr);
      log(String.format(Locale.ROOT, "🎙 скажите сами: распознано %d из %d слов · «%s» · %d мс", r.hits, r.total, asr, (System.nanoTime() - t0) / 1000000));
      main.post(() -> cb.done(r, all));
    } catch (Throwable t) { log("🎙 скажите сами: " + t); main.post(() -> cb.done(null, all)); }
    finally { busy("live", null, 0, 0); }
  }
  /** «▶ вы» — своя попытка из «Скажите сами», тем же путём, что озвучка и живой звук. */
  public void playVoice(float[] x, int rate) { if (x != null && x.length > 0) worker.submit(() -> playSamples(x, rate, null)); }

  /** «▶» у примера в «Словах»: живой звук реплики любого разговора — по имени из реплики, в любом формате
   *  (Clips.find), тем же путём, что «Послушать, как сказали». pt — что сказано: для отсева эха. */
  public void playAudio(String name, String pt) { playAudio(name, pt, null, 0, 1); }
  /** То же — одно предложение реплики: sent из sents по точкам разреза cuts (поле реплики `cuts`); разреза
   *  нет — реплика целиком. */
  public void playAudio(String name, String pt, int[] cuts, int sent, int sents) {
    Chats c = chats; File f = c == null ? null : Clips.find(c.audio(), name);
    if (f == null) { hint(L.t("🎙 звук этой реплики не сохранён")); return; }
    playFile(f, pt, cuts, sent, sents);
  }
  void playFile(final File f, final String pt) { playFile(f, pt, null, 0, 1); }
  void playFile(final File f, final String pt, final int[] cuts, final int sent, final int sents) {
    worker.submit(() -> {
      try {
        int[] r = new int[1]; float[] x0 = ClipCodec.decode(f, r);
        int[] g = Clips.range(cuts, sent, sents, r[0], x0.length);
        playSamples(g == null ? x0 : java.util.Arrays.copyOfRange(x0, g[0], g[1]), r[0], pt);
      } catch (Throwable e) { log("🎙 звук реплики не проигрался: " + e); }
    });
  }
  /** Проиграть звук тем же путём, что озвучка: частота — под дорожку, тихое — громче (Clips), микрофон
   *  глохнет, перебивание работает. pt — что сказано (для отсева эха), null — своя попытка. На worker. */
  void playSamples(float[] x0, int rate0, String pt) {
    {
      try {
        int[] r = {rate0};
        float g = Clips.gain(x0, r[0]);
        double sec = x0.length / (double) r[0];
        synchronized (tts) {
          // Частота — та, на которой дорожка уже играет (или голос озвучки): дорожка другой частоты
          // пересоздаётся, и недоигранный хвост прежнего звука пропадал (разбор кода 03.10).
          Engine e = eng; int rate = trackRate > 0 ? trackRate : e != null && voice() ? e.ttsSampleRate("pt") : r[0];
          float[] x = Clips.resample(x0, r[0], rate);
          if (g != 1f) for (int k = 0; k < x.length; k++) x[k] *= g;
          phraseBegin(rate);
          final boolean dup = btDuplex(); if (!dup) muteUntil = Long.MAX_VALUE;
          long w0 = System.currentTimeMillis(); boolean cut = false;
          try { phraseSounds("pt"); writeOut(x, x.length, "pt"); }
          finally { cut = phraseEnd(); if (!cut) { long until = muteAfter(w0, sec) + pausedMs; playEndMs += pausedMs; if (!dup) muteUntil = until; } }
          // Хвост записи из комнаты — эхо, а не новая реплика (Heard.echo); перебили — эха уже не будет,
          // и перебивший, повторив фразу, не должен уйти «эхом» (как в speakTurn).
          long now = System.currentTimeMillis();
          if (pt != null) { spokenPt = pt; spokenPtEnd = cut ? now : now + (long) (sec * 1000); }
        }
        log(String.format(Locale.ROOT, "🎙 %s: %.1f с%s", pt == null ? "ваша попытка" : "звук реплики", sec, g > 1.01f ? String.format(Locale.ROOT, " · громче на %.0f дБ", 20 * Math.log10(g)) : ""));
      } catch (Throwable e) { log("🎙 звук реплики не проигрался: " + e); }
    }
  }
  /** Фразы стенда эха: 0 — прежняя, по ней записаны первые замеры; дальше по три на язык, разной длины. */
  static final String[][] AEC_PHRASES = {
    {"pt", "Olha, o carro chegou ontem com um barulho estranho na frente, e quando a gente levantou vimos que a correia dentada estava muito gasta."},
    {"pt", "Bom dia! Eu queria saber se ainda tem quarto livre para esta noite."},
    {"pt", "A farmácia fica logo depois da praça, do lado esquerdo, perto do banco."},
    {"pt", "Pode me trazer a conta, por favor? Vou pagar com cartão."},
    {"ru", "Добрый вечер. Мы хотели бы заказать столик на четверых на восемь часов."},
    {"ru", "Скажите, пожалуйста, сколько стоит билет до центра и где его можно купить?"},
    {"ru", "Я забыл телефон в такси, водитель был в синей куртке."},
    {"ru", "Спасибо большое, вы нам очень помогли, мы обязательно придём ещё раз."},
  };
  /** vr_e3 — только эхо фразы 3 (колонки стенда молчат), vr_d3 — человек из колонок поверх неё, vr_q3 — только
   *  человек, телефон молчит; vr_k3 / vr_m3 / vr_n3 — только эхо, но с 1,2 до 2,2 с от начала звука дорожка
   *  приглушена на 20 / 30 / 40 дБ, как при подозрении перебивания: насколько при этом тише эхо в комнате. Прежние имена (vr,
   *  vr_aec, vc, vr_q_1) — фраза 0: «_q» — тишина, иначе играю. */
  static final java.util.regex.Pattern AEC_CFG = java.util.regex.Pattern.compile("(v[rc])(_aec)?_([edqkmn])(\\d+)");

  void aecStand(String cfgs) throws Exception {
    if (eng == null || !voice()) { log("🔁 эхо-стенд: движок или озвучка не готовы"); return; }
    if (listenPt || listenRu) setListen(false, false);
    Thread.sleep(800);
    File dir = getExternalFilesDir(null);
    // Фраза синтезируется один раз: все записи с ней играют одно и то же.
    final Map<Integer, List<float[]>> parts = new HashMap<>(); final Map<Integer, int[]> fmt = new HashMap<>();
    boolean bt = false;
    for (AudioDeviceInfo d : getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
      int t = d.getType(); if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == AudioDeviceInfo.TYPE_BLE_HEADSET) bt = true; }
    AudioManager am = getSystemService(AudioManager.class);
    log("🔁 эхо-стенд: AcousticEchoCanceler " + (android.media.audiofx.AcousticEchoCanceler.isAvailable() ? "есть" : "нет")
        + " · NoiseSuppressor " + (android.media.audiofx.NoiseSuppressor.isAvailable() ? "есть" : "нет")
        + " · громкость " + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        + (bt ? " · подключён Bluetooth — VOICE_COMMUNICATION пропускаю (§5 плана)" : ""));
    JSONObject meta = new JSONObject().put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC)).put("text", AEC_PHRASES[0][1]);
    JSONArray phr = new JSONArray(); for (String[] p : AEC_PHRASES) phr.put(new JSONArray().put(p[0]).put(p[1])); meta.put("phrases", phr);
    for (String cfg : cfgs.split(",")) {
      cfg = cfg.trim(); if (cfg.isEmpty()) continue;
      java.util.regex.Matcher m = AEC_CFG.matcher(cfg); boolean multi = m.matches();
      final boolean vc = cfg.startsWith("vc"), aec = cfg.contains("_aec");
      final char mode = multi ? m.group(3).charAt(0) : cfg.contains("_q") ? 'q' : 'd';
      final int k = multi ? Integer.parseInt(m.group(4)) : 0;
      if (k >= AEC_PHRASES.length) { log("🔁 эхо-стенд: фразы " + k + " нет — " + cfg + " пропускаю"); continue; }
      if (vc && bt) continue;
      if (!parts.containsKey(k)) {
        final List<float[]> ps = new ArrayList<>();
        SysTts.Audio ga = eng.speak(AEC_PHRASES[k][0], AEC_PHRASES[k][1], chunk -> { ps.add(chunk.clone()); return 1; });
        parts.put(k, ps); fmt.put(k, new int[]{ga.getSampleRate(), ga.getSamples().length});
        new DenoisedAudio(ga.getSamples(), ga.getSampleRate()).save(new File(dir, k == 0 ? "aec_ref.wav" : "aec_ref" + k + ".wav").getAbsolutePath());
        log(String.format(Locale.ROOT, "🔁 эхо-стенд: фраза %d · %s · %.1f с, %d Гц", k, AEC_PHRASES[k][0], ga.getSamples().length / (double) ga.getSampleRate(), ga.getSampleRate()));
      }
      final int rate = fmt.get(k)[0], len = fmt.get(k)[1]; final String lang = AEC_PHRASES[k][0];
      int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
      AudioRecord rec = new AudioRecord.Builder().setAudioSource(vc ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.VOICE_RECOGNITION)
          .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
          .setBufferSizeInBytes(Math.max(min, 16000 * 4 * 8)).build();
      for (AudioDeviceInfo d : getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_INPUTS))
        if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) { rec.setPreferredDevice(d); break; }
      android.media.audiofx.AcousticEchoCanceler ec = null; String ecState = "выкл";
      if (aec) try { ec = android.media.audiofx.AcousticEchoCanceler.create(rec.getAudioSessionId());
        if (ec == null) ecState = "не создался"; else { ec.setEnabled(true); ecState = ec.getEnabled() ? "вкл" : "не включился"; } } catch (Throwable t) { ecState = "ошибка " + t.getMessage(); }
      final float[] buf = new float[(int) (16000 * (len / (double) rate + 3.0))];
      final int[] got = {0}; final long[] recStart = {0};
      // Метки времени: «кадр N снят (прозвучал) в момент T», часы CLOCK_MONOTONIC у обеих сторон. По ним
      // видно, можно ли сопоставить звук микрофона с тем, что в тот же миг играло, без взаимной корреляции.
      final JSONArray tsRec = new JSONArray(), tsTrack = new JSONArray();
      rec.startRecording(); recStart[0] = System.nanoTime();
      Thread rt = new Thread(() -> { float[] w = new float[512]; AudioTimestamp ts = new AudioTimestamp(); int next = 0;
        while (got[0] < buf.length) { int n = rec.read(w, 0, Math.min(512, buf.length - got[0]), AudioRecord.READ_BLOCKING); if (n <= 0) break; System.arraycopy(w, 0, buf, got[0], n); got[0] += n;
          if (got[0] >= next) { next = got[0] + 1600;
            try { if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
              synchronized (tsRec) { tsRec.put(new JSONArray().put(ts.framePosition).put(ts.nanoTime).put(got[0])); } } catch (Throwable e) {} } } }, "aecrec");
      rt.start();
      Thread.sleep(700);
      long playAt; double playOff; long head0;
      // Метка для стенда на ПК: «играю» и «тишина» — колонки начинают фразу человека, «эхо» — молчат.
      log("🔁 эхо-стенд: " + (mode == 'q' ? "тишина " : mode == 'd' ? "играю " : "эхо ") + cfg);
      final long[] duckNs = {0, 0};
      final boolean[] done = {false};
      Thread tt = null;
      synchronized (tts) {
        ensureTrack(rate);
        head0 = track.getPlaybackHeadPosition() & 0xffffffffL;      // дорожка простаивала: всё прежнее доиграло
        final AudioTrack tr = track;
        if (mode != 'q') { tt = new Thread(() -> { AudioTimestamp ats = new AudioTimestamp();
            while (!done[0]) { try { if (tr.getTimestamp(ats)) synchronized (tsTrack) { tsTrack.put(new JSONArray().put(ats.framePosition).put(ats.nanoTime)); } } catch (Throwable e) {}
              try { Thread.sleep(100); } catch (InterruptedException e) { return; } } }, "aects"); tt.start(); }
        playAt = System.nanoTime(); playOff = got[0];
        if (mode == 'k' || mode == 'm' || mode == 'n') {
          final long pa = playAt; final float v = mode == 'k' ? 0.1f : mode == 'm' ? 0.0316f : 0.01f;
          new Thread(() -> { try {
            Thread.sleep(Math.max(0, (pa + 1_200_000_000L - System.nanoTime()) / 1_000_000L)); tr.setVolume(v); duckNs[0] = System.nanoTime();
            Thread.sleep(1000); tr.setVolume(1f); duckNs[1] = System.nanoTime(); } catch (Throwable e) {} }, "aecduck").start();
        }
        if (mode != 'q') for (float[] c : parts.get(k)) writeOut(c, c.length, lang);
      }
      long left = playAt + (long) (len * 1e9 / rate) + 300_000_000L - System.nanoTime();
      if (left > 0) Thread.sleep(left / 1_000_000L);
      done[0] = true; if (tt != null) tt.join(1000);
      rt.join(15000);
      rec.stop(); rec.release(); if (ec != null) try { ec.release(); } catch (Throwable ignore) {}
      new DenoisedAudio(Arrays.copyOf(buf, got[0]), 16000).save(new File(dir, "aec_" + cfg + ".wav").getAbsolutePath());
      meta.put(cfg, new JSONObject().put("phrase", k).put("lang", lang).put("ref", k == 0 ? "aec_ref.wav" : "aec_ref" + k + ".wav").put("ref_rate", rate)
          .put("mode", String.valueOf(mode)).put("play_sample", playOff).put("play_ms_after_start", (playAt - recStart[0]) / 1e6).put("aec", ecState).put("samples", got[0])
          .put("rec_start_nano", recStart[0]).put("play_nano", playAt).put("track_head0", head0).put("ts_rec", tsRec).put("ts_track", tsTrack)
          .put("duck_on_nano", duckNs[0]).put("duck_off_nano", duckNs[1]).put("duck", mode == 'k' ? 0.1 : mode == 'm' ? 0.0316 : mode == 'n' ? 0.01 : 1.0));
      try { if (track != null) track.setVolume(1f); } catch (Throwable e) {}
      log("🔁 эхо-стенд: " + cfg + " · эхоподавитель " + ecState + String.format(Locale.ROOT, " · записано %.1f с · меток записи %d, дорожки %d", got[0] / 16000.0, tsRec.length(), tsTrack.length()));
      Thread.sleep(800);
    }
    java.nio.file.Files.write(new File(dir, "aec.json").toPath(), meta.toString(1).getBytes("UTF-8"));
    log("🔁 эхо-стенд: готово");
  }
  /** Стенд микрофонов — шаг 1 проверки второго микрофона (владелец 15.10: «можно ли использовать второй микрофон для
   *  улучшения качества звука», «микрофон надо как-то автоопределять»): сколько микрофонов знает Android и что сообщает о
   *  каждом (AudioManager.getMicrophones — расположение, каналы; производители заполняют это по-разному), и как на два
   *  канала записи приходит шум своего динамика — по нему микрофоны различаются и без сведений системы (MicPair).
   *  Конфигурация — источник_каналы_частота[_микрофон]: vr — VOICE_RECOGNITION, как у слушания; mic — MIC; cam — CAMCORDER;
   *  unp — UNPROCESSED; mo / st — один или два канала; 16 / 48 — кГц; bottom / back — микрофон с этим адресом
   *  (setPreferredDevice). В каждой: 0,8 с фона, затем динамик играет шум обоими каналами, только левым и только правым,
   *  по 0,3 с через 0,8 с. Записи — files/mic_<конфигурация>.wav (16 бит), сводка — files/mic.json. */
  static final java.util.regex.Pattern MIC_CFG = java.util.regex.Pattern.compile("(vr|mic|cam|unp)_(mo|st)_(16|48)(?:_([a-z]+))?");
  static final double MIC_REC_S = 4.0, MIC_PLAY_AT_S = 0.8, MIC_BURST_S = 0.3, MIC_STEP_S = 0.8;

  /** Шум для динамика, стерео: обоими каналами, только левым, только правым — по MIC_BURST_S через MIC_STEP_S, края 10 мс. */
  static float[] micStimulus(int rate) {
    int step = (int) (MIC_STEP_S * rate), len = (int) (MIC_BURST_S * rate), fade = rate / 100;
    float[] x = new float[2 * (2 * step + len + rate / 2)];
    Random r = new Random(20261015);
    for (int k = 0; k < 3; k++)
      for (int i = 0; i < len; i++) {
        double w = Math.min(1.0, Math.min(i, len - 1 - i) / (double) fade);
        float v = (float) ((r.nextFloat() - 0.5) * (0.5 - 0.5 * Math.cos(Math.PI * w)));
        int t = k * step + i;
        if (k != 2) x[2 * t] = v;
        if (k != 1) x[2 * t + 1] = v;
      }
    return x;
  }

  static JSONObject micJson(MicrophoneInfo m) throws JSONException {
    JSONObject o = new JSONObject().put("id", m.getId()).put("desc", m.getDescription()).put("type", m.getType())
        .put("address", m.getAddress()).put("location", m.getLocation()).put("group", m.getGroup())
        .put("index", m.getIndexInTheGroup()).put("directionality", m.getDirectionality());
    MicrophoneInfo.Coordinate3F p = m.getPosition();
    if (p != null && p.x > -Float.MAX_VALUE) o.put("pos", new JSONArray().put((double) p.x).put((double) p.y).put((double) p.z));
    p = m.getOrientation();
    if (p != null && p.x > -Float.MAX_VALUE) o.put("orient", new JSONArray().put((double) p.x).put((double) p.y).put((double) p.z));
    if (m.getSensitivity() > -Float.MAX_VALUE) o.put("sens_dbfs", (double) m.getSensitivity());
    JSONArray cm = new JSONArray();
    try { for (android.util.Pair<Integer, Integer> c : m.getChannelMapping()) cm.put(new JSONArray().put(c.first).put(c.second)); } catch (Throwable ignore) {}
    return o.put("channels", cm);
  }

  static String micName(MicrophoneInfo m) { return m.getAddress() == null || m.getAddress().isEmpty() ? m.getDescription() : m.getAddress(); }

  static void saveWav16(File f, short[] x, int n, int ch, int rate) throws java.io.IOException {
    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + 2 * n).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    b.put("RIFF".getBytes()).putInt(36 + 2 * n).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16).putShort((short) 1)
     .putShort((short) ch).putInt(rate).putInt(rate * ch * 2).putShort((short) (ch * 2)).putShort((short) 16)
     .put("data".getBytes()).putInt(2 * n);
    for (int i = 0; i < n; i++) b.putShort(x[i]);
    java.nio.file.Files.write(f.toPath(), b.array());
  }

  /** Долгая запись двух каналов — комната для шага 2 (bench/air/record_air2.sh): VOICE_RECOGNITION, стерео, 16 кГц, как
   *  слушание, sec секунд прямо в files/mic_rec.wav (заголовок — в конце). Начало — по часам телефона в журнале: по нему
   *  ПК находит, где в записи фразы, которые он играл. --es mictest stop — закончить раньше. */
  static final java.util.regex.Pattern MIC_REC = java.util.regex.Pattern.compile("rec_(\\d+)");
  volatile boolean micStop;

  void micRecord(int sec) throws Exception {
    micStop = false;
    File f = new File(getExternalFilesDir(null), "mic_rec.wav");
    int rate = 16000, mask = AudioFormat.CHANNEL_IN_STEREO;
    int min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
    AudioRecord rec = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
        .setBufferSizeInBytes(Math.max(min, rate * 2 * 2)).build();
    if (rec.getState() != AudioRecord.STATE_INITIALIZED) { log("🎤 запись двух каналов: не создалась"); rec.release(); return; }
    int ch = rec.getChannelCount();
    long total = (long) sec * rate * ch, got = 0;
    short[] b = new short[1024 * ch];
    java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(b.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    try (java.io.RandomAccessFile out = new java.io.RandomAccessFile(f, "rw")) {
      out.setLength(0); out.write(new byte[44]);
      rec.startRecording();
      log("🎤 запись двух каналов: началась · " + System.currentTimeMillis() + " · " + sec + " с · " + ch + " кан. · " + rec.getSampleRate() + " Гц");
      while (got < total && !micStop) {
        int n = rec.read(b, 0, (int) Math.min(b.length, total - got), AudioRecord.READ_BLOCKING);
        if (n <= 0) break;
        bb.clear(); for (int i = 0; i < n; i++) bb.putShort(b[i]);
        out.write(bb.array(), 0, 2 * n); got += n;
      }
      rec.stop();
      int data = (int) (2 * got);
      java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      h.put("RIFF".getBytes()).putInt(36 + data).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16).putShort((short) 1)
       .putShort((short) ch).putInt(rate).putInt(rate * ch * 2).putShort((short) (ch * 2)).putShort((short) 16)
       .put("data".getBytes()).putInt(data);
      out.seek(0); out.write(h.array());
    } finally { rec.release(); }
    log(String.format(Locale.ROOT, "🎤 запись двух каналов: готово · %.1f с%s", got / (double) ch / rate, micStop ? " · остановлена раньше" : ""));
  }

  void micStand(String cfgs) throws Exception {
    if ("stop".equals(cfgs)) { micStop = true; return; }
    if (listenPt || listenRu) setListen(false, false);
    Thread.sleep(800);
    File dir = getExternalFilesDir(null);
    AudioManager am = getSystemService(AudioManager.class);
    JSONObject meta = new JSONObject().put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC))
        .put("volume_max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        .put("unprocessed", String.valueOf(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)))
        .put("model", Build.MODEL).put("device", Build.DEVICE).put("sdk", Build.VERSION.SDK_INT);
    JSONArray mics = new JSONArray(); StringBuilder ms = new StringBuilder();
    try {
      for (MicrophoneInfo mi : am.getMicrophones()) {
        JSONObject o = micJson(mi); mics.put(o);
        ms.append(ms.length() > 0 ? ", " : "").append(micName(mi)).append(o.has("pos") ? " " + o.getJSONArray("pos") : " (где — не сказано)");
      }
    } catch (Throwable t) { meta.put("mics_error", String.valueOf(t)); }
    meta.put("mics", mics);
    JSONArray ins = new JSONArray();
    for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
      JSONArray cc = new JSONArray(); for (int c : d.getChannelCounts()) cc.put(c);
      JSONArray sr = new JSONArray(); for (int q : d.getSampleRates()) sr.put(q);
      ins.put(new JSONObject().put("id", d.getId()).put("type", d.getType()).put("address", d.getAddress())
          .put("name", String.valueOf(d.getProductName())).put("channels", cc).put("rates", sr));
    }
    meta.put("inputs", ins);
    boolean speaker = true;
    for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
      int t = d.getType();
      if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLE_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
          || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_USB_HEADSET) speaker = false;
    }
    meta.put("speaker", speaker);
    log("🎤 стенд микрофонов: Android знает микрофонов " + mics.length() + (ms.length() > 0 ? " (" + ms + ")" : "") + " · входов " + ins.length()
        + " · громкость " + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        + (speaker ? "" : " · звук идёт не в динамик — шум не играю, только фон"));
    String[] names = {"фон", "обоими", "левым", "правым"};
    for (String cfg : cfgs.split(",")) {
      cfg = cfg.trim(); if (cfg.isEmpty()) continue;
      java.util.regex.Matcher mr = MIC_REC.matcher(cfg);
      if (mr.matches()) { micRecord(Integer.parseInt(mr.group(1))); continue; }
      java.util.regex.Matcher m = MIC_CFG.matcher(cfg);
      if (!m.matches()) { log("🎤 " + cfg + ": не понимаю — нужно источник_каналы_частота[_микрофон], например mic_st_48"); continue; }
      String s = m.group(1), want = m.group(4); boolean st = m.group(2).equals("st"); int rate = Integer.parseInt(m.group(3)) * 1000;
      int src = s.equals("vr") ? MediaRecorder.AudioSource.VOICE_RECOGNITION : s.equals("mic") ? MediaRecorder.AudioSource.MIC
          : s.equals("cam") ? MediaRecorder.AudioSource.CAMCORDER : MediaRecorder.AudioSource.UNPROCESSED;
      int mask = st ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
      int min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
      AudioRecord made;
      try {
        made = new AudioRecord.Builder().setAudioSource(src)
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(Math.max(min, rate * 2 * 2)).build();
      } catch (Throwable t) { log("🎤 " + cfg + ": запись не создалась — " + t.getMessage()); meta.put(cfg, new JSONObject().put("error", String.valueOf(t))); continue; }
      final AudioRecord rec = made;
      if (rec.getState() != AudioRecord.STATE_INITIALIZED) { log("🎤 " + cfg + ": запись не создалась"); rec.release(); meta.put(cfg, new JSONObject().put("error", "not initialized")); continue; }
      String pref = "";
      if (want != null) {
        AudioDeviceInfo dev = null;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC && want.equals(d.getAddress())) dev = d;
        pref = dev == null ? "нет микрофона " + want : rec.setPreferredDevice(dev) ? want : "не выбрался " + want;
      }
      final int ch = rec.getChannelCount(), rr = rec.getSampleRate();
      final short[] buf = new short[(int) (MIC_REC_S * rr) * ch];
      final int[] got = {0};
      rec.startRecording();
      Thread rt = new Thread(() -> {
        while (got[0] < buf.length) { int n = rec.read(buf, got[0], Math.min(1024 * ch, buf.length - got[0]), AudioRecord.READ_BLOCKING); if (n <= 0) break; got[0] += n; }
      }, "micrec");
      rt.start();
      Thread.sleep((long) (MIC_PLAY_AT_S * 1000));
      JSONArray act = new JSONArray(); StringBuilder as = new StringBuilder();
      try { for (MicrophoneInfo mi : rec.getActiveMicrophones()) { act.put(micJson(mi)); as.append(as.length() > 0 ? ", " : "").append(micName(mi)); } }
      catch (Throwable t) { as.append("ошибка ").append(t.getMessage()); }
      AudioDeviceInfo routed = rec.getRoutedDevice();
      int playAt = got[0] / ch; String out = "—";
      if (speaker) {
        float[] stim = micStimulus(48000);
        AudioTrack tr = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(stim.length * 4).build();
        tr.write(stim, 0, stim.length, AudioTrack.WRITE_BLOCKING);
        playAt = got[0] / ch; tr.play();
        Thread.sleep(300);
        AudioDeviceInfo od = tr.getRoutedDevice(); out = od == null ? "?" : od.getType() + " " + od.getAddress();
        rt.join((long) (MIC_REC_S * 1000) + 3000);
        tr.stop(); tr.release();
      } else rt.join((long) (MIC_REC_S * 1000) + 3000);
      rec.stop(); rec.release();
      int frames = got[0] / ch;
      saveWav16(new File(dir, "mic_" + cfg + ".wav"), buf, frames * ch, ch, rr);
      // Отрезки: фон до шума и три вставки шума — самое громкое окно 0,2 с в 0,6 с от начала вставки по часам записи
      // (задержку вывода заранее не знаем).
      int win = (int) (0.2 * rr), stepW = rr / 100, maxLag = (int) Math.round(rr * 0.001);
      int[][] seg = new int[4][];
      seg[0] = new int[]{(int) (0.1 * rr), Math.min(playAt, (int) (0.7 * rr))};
      for (int k = 0; k < 3; k++) {
        int a0 = Math.min(frames, playAt + (int) (k * MIC_STEP_S * rr)), a1 = Math.min(frames, a0 + (int) (0.6 * rr));
        int at = MicPair.loudest(buf, ch, a0, a1, win, stepW); seg[k + 1] = new int[]{at, Math.min(frames, at + win)};
      }
      JSONObject res = new JSONObject().put("source", s).put("channels", ch).put("rate", rr).put("preferred", pref).put("frames", frames)
          .put("play_frame", playAt).put("routed", routed == null ? "?" : routed.getType() + " " + routed.getAddress()).put("out", out).put("active", act);
      StringBuilder line = new StringBuilder("🎤 " + cfg + ": " + ch + " кан., " + rr + " Гц" + (pref.isEmpty() ? "" : " · микрофон " + pref)
          + " · пишут: " + (as.length() > 0 ? as : "не сказано"));
      JSONArray segs = new JSONArray();
      for (int k = 0; k < 4 && (k == 0 || speaker); k++) {
        JSONObject o = new JSONObject().put("name", names[k]).put("from", seg[k][0]).put("to", seg[k][1]);
        if (ch == 2) {
          MicPair.Stats q = MicPair.stats(buf, seg[k][0], seg[k][1], maxLag);
          o.put("db_l", q.dbL).put("db_r", q.dbR).put("same", q.same).put("lag", q.lag).put("peak", q.peak);
          line.append(String.format(Locale.ROOT, " · %s: L %.1f R %.1f", names[k], q.dbL, q.dbR));
          line.append(k == 0 ? String.format(Locale.ROOT, " (одинаковых отсчётов %.0f %%)", 100 * q.same)
              : String.format(Locale.ROOT, ", R позже на %+.2f мс, пик %.2f", q.lag * 1000.0 / rr, q.peak));
        } else {
          double lv = MicPair.db(buf, ch, 0, seg[k][0], seg[k][1]);
          o.put("db", lv); line.append(String.format(Locale.ROOT, " · %s %.1f", names[k], lv));
        }
        segs.put(o);
      }
      meta.put(cfg, res.put("segments", segs));
      log(line.toString());
      Thread.sleep(500);
    }
    java.nio.file.Files.write(new File(dir, "mic.json").toPath(), meta.toString(1).getBytes("UTF-8"));
    log("🎤 стенд микрофонов: готово");
  }
  /** Озвучка сама, без отдельной просьбы (после «Улучшить» и правки перевода) — по выбору «Что
   *  озвучивать». «Произнести ещё раз» и слова — явная просьба, они звучат всегда (speakOut). */
  void speakChosen(String tgt, String text) throws Exception {
    boolean hp = headphonesOut();
    if (!VoiceOut.voice(voiceWhat, tgt, hp)) { log("🔈 " + VoiceOut.silentWhy(voiceWhat, tgt, hp)); return; }
    speakOut(tgt, text);
  }
  public void setVoiceWhat(int m) {
    voiceWhat = Math.max(0, Math.min(3, m));
    getSharedPreferences("at", MODE_PRIVATE).edit().putInt("voicewhat", voiceWhat).apply();
    log(VoiceOut.describe(voiceWhat) + (headphonesOut() ? " · сейчас наушники" : " · сейчас динамик"));
  }
  /** Подключены ли наушники, куда Android отправит озвучку (VoiceOut.headphones). Не по дорожке:
   *  она может быть ещё не создана, а маршрут медиазвука решает само подключение. */
  boolean headphonesOut() {
    try {
      AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
      for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) if (VoiceOut.headphones(d.getType())) return true;
    } catch (Throwable e) { /* нет сведений — считаем динамиком */ }
    return false;
  }
  /** Произнести готовый текст (для «Улучшить»: перевод уже есть, нужен только звук). Итог — секунды звука (0 — не
   *  звучал). */
  double speakOut(String tgt, String text) throws Exception {
    if (!voice()) { hint(L.t("🔇 озвучка выключена — «Настройки» → «Модули»")); return 0; }
    if (!eng.hasVoice(tgt)) { noVoice(tgt); return 0; }
    synchronized (tts) {
    if (!voice()) return 0;
    int rate = eng.ttsSampleRate(tgt); phraseBegin(rate);
    final boolean dup = btDuplex(); if (!dup) muteUntil = Long.MAX_VALUE;
    double sec = 0; final long[] w0 = {0}; final boolean[] held = {pauseLlm()};
    try { SysTts.Audio ga = eng.speak(tgt, text, chunk -> { if (held[0]) { held[0] = false; resumeLlm(true); } if (bargeStop) return 0; if (w0[0] == 0) { w0[0] = System.currentTimeMillis(); phraseSounds(tgt); } writeOut(chunk, chunk.length, tgt); return bargeStop ? 0 : 1; });
      sec = ga.getSamples().length / (double) rate;
    } finally { if (held[0]) { held[0] = false; resumeLlm(true); } if (!phraseEnd()) { long until = muteAfter(w0[0] == 0 ? System.currentTimeMillis() : w0[0], sec) + pausedMs; playEndMs += pausedMs; if (!dup) muteUntil = until; } }
    return sec;
    }
  }
  /** Очистка выученного. Ярус копится сам и молча, поэтому убрать его должно быть можно
   *  одним действием — иначе в разбор слов для заучивания пойдёт мусор замеров. */
  /** Произнести одно слово. Для заучивания нужно именно слово вслух, а не фраза целиком. */
  public void sayWord(String w, String lang) {
    if (eng == null || w == null || w.isEmpty()) return;
    worker.submit(() -> { try { speakOut(lang, w); } catch (Throwable t) { log("🔊 " + t); } });
  }

  /** «Слова» и «Фразы» (Learn.buildCards, Cards): посчитать карточки в затишье и сразу перевести недостающее —
   *  слова и связки (word_ru), предложения примеров, не сопоставленные с переводом реплики (sent_ru); всё по
   *  одному и тоже в затишье. done — экрану: после разбора и ещё раз, если что-то перевелось; null — пересчёт
   *  в фоне (cardsSoon), а открытый экран всё равно узнает (cardsDone). Повторный вызов, пока прежний ждёт
   *  затишья, ничего не добавляет. */
  final java.util.concurrent.atomic.AtomicBoolean cardsQueued = new java.util.concurrent.atomic.AtomicBoolean(false);
  /** Экран «Слов», который ждёт пересчёта; снимается, когда экран уходит (MainActivity.unbindSvc). */
  volatile Runnable cardsDone;
  /** Переводов слов за один пересчёт — не больше: очередь «Слов» одна, и следующий пересчёт не ждёт часами,
   *  пока переведутся все 1000+ слов. Остальные — в следующий раз, самые частые — первыми. */
  static final int CARDS_TR_PASS = 150;
  public void refreshCards(Runnable done) {
    if (done != null) cardsDone = done;
    if (learn == null || !cardsQueued.compareAndSet(false, true)) return;
    learnIo.submit(() -> {
      try {
        if (!awaitQuiet(QUIET_MS)) return;
        cardsQueued.set(false);
        Learn l = learn; if (l == null) return;
        long t = System.nanoTime(); Cards.Result r = l.buildCards();
        log(String.format(Locale.ROOT, "📗 «Слова»: слов и связок %d, фраз %d — из %d реплик, %d предложений, за %d мс",
            r.words.size(), r.phrases.size(), r.turns, r.sentences, (System.nanoTime() - t) / 1000000));
        Runnable d = cardsDone; if (d != null) main.post(d);
        List<Cards.Card> top = new ArrayList<>();
        for (Cards.Card c : r.words) if (c.n >= 2) top.add(c);          // все, что экран может показать (порог от 2)
        top.addAll(r.phrases);
        List<String> miss = l.missingCardRu(top);
        int n = translateQuiet(miss.subList(0, Math.min(CARDS_TR_PASS, miss.size())), true) + translateQuiet(l.missingSentRu(top, 60), false);
        if (n > 0) { log("📗 переведено для «Слов»: " + n + (miss.size() > CARDS_TR_PASS ? " · остальные " + (miss.size() - CARDS_TR_PASS) + " — в следующий пересчёт" : "")); d = cardsDone; if (d != null) main.post(d); }
      } catch (InterruptedException e) { cardsQueued.set(false); }
    });
  }
  /** «Слова» пересчитываются и сами, после разговора, а не только при открытии вкладки (владелец 05.11): на Redmi
   *  после 17.10 пересчётов не было ни одного, хотя в разговорах прибавилось 1627 реплик. Раз в CARDS_EVERY новых
   *  реплик и когда слушание выключают; сам пересчёт ждёт затишья и идёт фоном (learnIo). */
  static final int CARDS_EVERY = 10;
  int turnsSinceCards = 0;
  void cardsSoon(boolean now) {
    if (!now && ++turnsSinceCards < CARDS_EVERY) return;
    turnsSinceCards = 0; refreshCards(null);
  }
  /** Перевести список в затишье, по одному: words — слова и связки (word_ru), иначе предложения (sent_ru). */
  int translateQuiet(List<String> list, boolean words) throws InterruptedException {
    int n = 0; Learn l = learn;
    for (String w : list) {
      if (!awaitQuiet(QUIET_MS)) break;
      Engine e = eng; if (e == null || l == null) break;
      if (words) l.markTriedRu(w); else l.markTriedSent(w);
      try {
        String ru = e.translate("pt2ru", w);
        if (ru != null) ru = ru.replaceAll("<unk>", " ").replaceAll("\\s+", " ").trim();
        if (ru != null && !ru.isEmpty()) { if (words) l.putWordRu(w, ru); else l.putSentRu(w, ru); n++; }
      } catch (Throwable t) { break; }
    }
    return n;
  }

  /** Перевод отдельных слов для вкладки изучения. Идёт в фоне: на список в двести слов это секунды, а
   *  держать экран нельзя. И не в очереди живого перевода: своим потоком (learnIo), каждое слово — в
   *  затишье живого пути (quietFor) — заговорили, и перевод слов ждёт, пока реплика не переведена. */
  public void translateWords(java.util.List<String> words, Runnable done) {
    if (eng == null || learn == null) { if (done != null) main.post(done); return; }
    learnIo.submit(() -> {
      int n = 0;
      for (String w : words) {
        try { if (!awaitQuiet(QUIET_MS)) break; } catch (InterruptedException ie) { return; }
        Engine e = eng; if (e == null) break;
        if (learn.wordRu.containsKey(w)) continue;  // перевела прежняя очередь, пока эта ждала затишья
        learn.markTriedRu(w);                       // пробовали — второй раз в «недостающие» не попадёт
        try { String ru = e.translate("pt2ru", w);
          // Одиночное слово модель иногда отдаёт с техническим токеном («<unk> Люди») — он
          // ничего не значит для человека и в карточке только мешает.
          if (ru != null) ru = ru.replaceAll("<unk>", " ").replaceAll("\\s+", " ").trim();
          if (ru != null && !ru.isEmpty()) { learn.putWordRu(w, ru); n++; } }
        catch (Throwable t) { break; }
      }
      log("📗 переведено слов: " + n);
      if (done != null) main.post(done);
    });
  }

  public int clearLearned() {
    if (pb == null) return 0;
    int n = pb.clearLearned();
    log("🧹 выученное очищено: было " + n + " фраз · " + pb.stats());
    status(pb.stats());
    return n;
  }

  /** Пин последней реплики — в маскированном виде, как её ищет lookup. Без масок читаемый и
   *  маскированный текст совпадают, и берётся улучшенный перевод, если он есть; с масками
   *  улучшенный перевод возвращается в плейсхолдеры, а не выйдет — закрепляется черновик MT. */
  public boolean pinLast() {
    if (lastSrc == null || pb == null) return false;
    String key = lastMaskedSrc == null ? lastSrc : lastMaskedSrc, dst;
    List<String[]> sl = lastSlots;
    if (sl == null || sl.isEmpty()) dst = lastDst;
    else { dst = remask(lastDst, sl, lastDir.substring(3)); if (dst == null) dst = lastMaskedDst == null ? lastDst : lastMaskedDst; }
    pb.pin(lastDir, key, dst); log("📌 запомнено: " + key + " → " + dst + " · " + pb.stats()); return true;
  }

  /** Очередь между чтением микрофона и VAD. Раньше VAD считался прямо в цикле чтения, и при
   *  непрерывной речи поток захвата не успевал: распознавание занимало ядра, кольцевой буфер
   *  на одну секунду переполнялся, и звук выбрасывался вместе с паузами между фразами — VAD
   *  видел склеенную речь. Замер через воздух: проиграно 175 с, микрофон отдал 131 с (потеря 25%),
   *  см. results/2026-09-12-air.md. */
  /** Очередь захвата: обычно до 8 с (CAP_LIVE кадров по 32 мс), пока грузятся модели — до двух минут: сказанное
   *  во время загрузки ждёт нарезки здесь (владелец 03.10). Сверх предела кадры отбрасываются и считаются
   *  (framesDropped). Кладут в неё через capOffer: он же пишет поток до нарезки на диск. */
  static final int CAP_LIVE = 256, CAP_EARLY = 3750;
  final java.util.concurrent.BlockingQueue<float[]> capQ = new java.util.concurrent.LinkedBlockingQueue<>();
  /** Граница в очереди: кадры до неё — поток, записанный до нарезки (Inbox raw). Нарезка, дойдя до неё, удаляет
   *  его файлы. Пустой кадр — потребители, кроме нарезки, его просто пропускают. */
  static final float[] RAW_END = new float[0];
  /** Разрыв кадров слушания (удержание, озвучка глушит микрофон, чтение вслух, подача, микрофон отпущен): нарезка
   *  закрывает открытый кусок сейчас и начинает подпор заново — звук за разрывом не продолжение. */
  static final float[] GAP = new float[0];
  final Object capLock = new Object();
  /** В очереди есть поток прошлого запуска (earlyStart): границу RAW_END ставить, даже если свой не писался. */
  boolean rawPending = false;
  int capCap() { return eng == null ? CAP_EARLY : CAP_LIVE; }
  boolean capOffer(float[] f) {
    synchronized (capLock) {
      if (capQ.size() >= capCap()) return false;
      Inbox in = inbox;
      if (in != null && engAsr == null && loading && f.length > 0) in.raw(f, System.currentTimeMillis());   // до нарезки — и на диск (границы не звук)
      return capQ.offer(f);
    }
  }
  /** Очистить очередь. Кадры потока до нарезки уходят вместе с ней — тогда и его файлы (и граница RAW_END):
   *  выброшенное не должно вернуться после выгрузки. Пишется ли поток дальше — он начнётся заново. */
  void capClear() {
    synchronized (capLock) {
      Inbox in = inbox;
      boolean raw = capQ.contains(RAW_END) || rawPending || in != null && in.rawOpen();
      capQ.clear(); rawPending = false;
      if (raw && in != null) in.dropRaw();
    }
  }
  volatile long samplesRead = 0, captureStart = 0, framesDropped = 0;
  /** Номер запуска захвата: поток с устаревшим номером выходит, даже если capturing снова true (быстрое повторное
   *  нажатие запускало второй поток рядом с первым, и удержание получало кадры от обоих). */
  volatile int capGen = 0;

  /** Нужен ли микрофон сейчас: включено прослушивание или идёт удержание. */
  public boolean micWanted() { return listenPt || listenRu || recording; }
  void ensureCapture() { if (!capturing) { capturing = true; startCapture(); energyTick(); } }
  void stopCapture() { energyTick(); capturing = false; log("🎚 микрофон отпущен"); }
  void restartCapture() { if (!micWanted()) return; capturing = false;
    try { Thread.sleep(350); } catch (InterruptedException e) {}
    capturing = true; startCapture(); }

  /** Запись слушания: VOICE_RECOGNITION, 16 кГц, float; stereo — два канала (не вышло — объект не инициализирован
   *  или исключение: тогда моно). */
  AudioRecord buildRec(boolean stereo) {
    int mask = stereo ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
    int min = AudioRecord.getMinBufferSize(16000, mask, AudioFormat.ENCODING_PCM_FLOAT);
    AudioRecord.Builder rb = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
      .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(16000).setChannelMask(mask).build())
      .setBufferSizeInBytes(Math.max(min, 16000 * 4 * 8 * (stereo ? 2 : 1)));   // 8 с вместо 1 с
    if (Build.VERSION.SDK_INT >= 30) try { rb.setPrivacySensitive(true); } catch (Throwable e) {}   // §7: вход не попадает другим приложениям
    if (!stereo) return rb.build();
    try { return rb.build(); } catch (Throwable e) { log("🎙 два канала: " + e.getMessage()); return buildRec(false); }
  }

  /** Решение «два микрофона или один» по первым секундам захвата или подачи (MicPair.Detect) — в журнал. */
  void dualVerdict(boolean two, MicPair.Detect d) {
    boolean force = "on".equals(dualMode);
    dualMic = two || force;
    log(String.format(Locale.ROOT, "%s (одинаковых отсчётов %.0f %%, связь каналов %.2f)%s",
        two ? "🎙 два микрофона: да — распознаю их сумму, выровненную по каждой фразе" : "🎙 микрофон один: каналы совпадают",
        100 * d.sameShare(), d.corr(), two ? "" : force ? " — стенд велел складывать всё равно" : " — распознаю как раньше"));
    tsv("dualmic_detect", two ? "two" : "one", String.format(Locale.ROOT, "%.3f", d.sameShare()), String.format(Locale.ROOT, "%.3f", d.corr()));
  }

  void startCapture() {
    capThread = new Thread(() -> {
      android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
      // Два микрофона (MicPair, 16.10): телефон и так слушает обоими, но отдаёт приложению их среднее; в два канала —
      // каждый отдельно. Гарнитура по SCO — один микрофон. Два канала не открылись — один, как было.
      boolean wantSt = !"off".equals(dualMode) && !"headset".equals(micSource);
      AudioRecord rec = buildRec(wantSt);
      if (wantSt && rec.getState() != AudioRecord.STATE_INITIALIZED) { rec.release(); log("🎙 два канала не открылись — слушаю одним"); rec = buildRec(false); }
      // Источник входа выбирается в настройках. Встроенный по умолчанию не случайно: микрофон
      // наушников работает по SCO, и тогда вывод в них падает до телефонного качества (§7).
      int want = "headset".equals(micSource) ? AudioDeviceInfo.TYPE_BLUETOOTH_SCO : AudioDeviceInfo.TYPE_BUILTIN_MIC;
      for (AudioDeviceInfo d : getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_INPUTS))
        if (d.getType() == want) { rec.setPreferredDevice(d); break; }
      if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
        // Без сброса флага повторный ensureCapture() считал, что захват уже идёт, и удержание
        // молча записывало тишину до конца жизни процесса.
        capturing = false;
        log("❌ микрофон не инициализировался — захват не запущен"); status(L.t("Микрофон недоступен")); return;
      }
      rec.startRecording(); AudioDeviceInfo routed = rec.getRoutedDevice(); capRouted = routed; log("микрофон: " + (routed == null ? "?" : routed.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC ? "встроенный" : "тип " + routed.getType()));
      final AudioRecord fr = rec; final int gen = ++capGen;
      final AudioManager.AudioRecordingCallback cb = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(java.util.List<AudioRecordingConfiguration> cfgs) {
          boolean sil = false;
          for (AudioRecordingConfiguration c : cfgs) if (c.getClientAudioSessionId() == fr.getAudioSessionId()) sil = c.isClientSilenced();
          if (sil != micSilenced) { micSilenced = sil; String m = sil ? L.k("🔇 микрофон заглушён системой (другое приложение перехватило вход)") : L.k("🎙 микрофон снова наш"); log(m); status(L.t(m)); TranslatorService.this.notify(L.t(m)); }
        }
      };
      try { getSystemService(AudioManager.class).registerAudioRecordingCallback(cb, main); } catch (Throwable e) {}
      float[] win = new float[512];
      final boolean st = rec.getChannelCount() == 2; final float[] stBuf = st ? new float[1024] : null;
      MicPair.Detect det = st ? new MicPair.Detect(2 * 16000) : null;
      dualMic = st ? null : Boolean.FALSE;
      // Во время загрузки в очереди — накопленное до микрофона (поток прошлого запуска, подача стенда): его не трогаем.
      if (!loading && !feeding) capClear();
      samplesRead = 0; captureStart = System.currentTimeMillis(); framesDropped = 0;
      startVad();
      boolean wasGiving = false;                     // отдавал ли прошлый кадр нарезке: на переходе — разрыв (GAP)
      while (running && capturing && gen == capGen) {
        int n; float[] lf = null, rf = null;
        if (st) {                                      // два канала: в очередь — среднее (как отдавал телефон), L и R — в side
          int got2 = rec.read(stBuf, 0, 1024, AudioRecord.READ_BLOCKING);
          n = got2 < 0 ? got2 : got2 / 2;
          if (n > 0) {
            lf = new float[n]; rf = new float[n];
            for (int k = 0; k < n; k++) { lf[k] = stBuf[2 * k]; rf[k] = stBuf[2 * k + 1]; win[k] = (lf[k] + rf[k]) * 0.5f; }
            if (det != null) { det.add(lf, rf, n); Boolean v = det.verdict(); if (v != null) { dualVerdict(v, det); det = null; } }
          }
        } else n = rec.read(win, 0, 512, AudioRecord.READ_BLOCKING);
        if (n < 0) {                                   // иначе вечный busy-loop на ядре при ERROR_DEAD_OBJECT
          log("❌ чтение микрофона вернуло " + n + " — пересоздаю AudioRecord");
          try { rec.stop(); rec.release(); } catch (Throwable e) {}
          try { Thread.sleep(500); } catch (InterruptedException e) { return; }
          startCapture(); return;
        }
        if (n == 0) continue;
        samplesRead += n;
        if (rawSec > 0) synchronized (rawBuf) {          // сырой поток как есть, до VAD
          rawBuf.add(Arrays.copyOf(win, n));
          int have = 0; for (float[] c : rawBuf) have += c.length;
          if (have >= rawSec * 16000) { float[] all = new float[have]; int o = 0;
            for (float[] c : rawBuf) { System.arraycopy(c, 0, all, o, c.length); o += c.length; }
            rawBuf.clear(); rawSec = 0;
            String dst = getExternalFilesDir(null).getAbsolutePath() + "/raw.wav";   // только files/: подкаталог от adb приложению не читается
            try { new DenoisedAudio(all, 16000).save(dst); log("💾 сырой поток сохранён: " + dst); tsv("raw_end", dst, "" + all.length); } catch (Throwable e) { log("💾 " + e); } }
        }
        // Кадры слушания кончились (удержание, озвучка глушит микрофон, чтение вслух, подача записи): нарезке —
        // разрыв, чтобы открытый кусок закрылся сейчас, а не когда кадры пойдут снова. Иначе недоговорённая реплика
        // собеседника замирала на время удержания и переводилась после ответа ей.
        boolean giving = !recording && vadMode && !feeding && !feedOnly && (eng != null || loading) && !readingAloud && System.currentTimeMillis() > muteUntil;
        if (!giving && wasGiving) capOffer(GAP);
        wasGiving = giving;
        // Удержание копит звук как есть: чувствительность с ограничителем ставится на всю фразу
        // при отпускании (pttStop). Полосе на экране — уровень кадра с учётом усиления.
        if (recording) { float[] mf = micFile;
          if (mf != null) {                              // стенд: удержание слышит запись, темп — микрофона; после конца — тишина
            if (micFilePos == 0) { log("🎙 стенд: удержание слышит запись, " + String.format(Locale.ROOT, "%.1f с", mf.length / 16000.0));
              tsv("micfile_begin", "" + mf.length); }    // якорь времени: снимки экрана стенда — от него
            for (int k = 0; k < n; k++) win[k] = micFilePos + k < mf.length ? mf[micFilePos + k] : 0;
            micFilePos += n;
          }
          float[] c = Arrays.copyOf(win, n); level(c, n, autoOn() ? 0 : micGain());
          synchronized (pttBuf) { pttBuf.add(c); } continue; }
        // Здесь только копия и очередь: всё тяжёлое — в отдельном потоке, иначе кольцевой буфер
        // микрофона переполняется и звук теряется молча.
        // Во время подачи записи микрофон в очередь не пускаем: иначе в замер подмешивается
        // живая комната и повтор перестаёт быть повтором.
        // Чувствительность — в потоке нарезки (startVad), здесь звук идёт как есть.
        // Пока грузятся модели, кадры тоже идут в очередь: нарезка начнёт с них, как поднимется распознавание.
        if (vadMode && !feeding && !feedOnly && (eng != null || loading) && !readingAloud) {
          // Перебивание смотрит каждый кадр слушания, и заглушённый тоже: по нему видно человека поверх озвучки.
          // true — кадр уже отдан нарезке вместе с подпором.
          boolean taken = bargeOn && eng != null && bargeFrame(rec, win, n);
          if (!taken && giving) {
            float[] c = n == win.length ? win.clone() : Arrays.copyOf(win, n);
            if (lf != null) side.put(c, lf, rf);       // до очереди: нарезка может закрыть кусок на этом же кадре
            if (!capOffer(c)) framesDropped++;
            ringPut(c);                                // последняя секунда слушания — подпор удержания
          }
          // Нарезки ещё нет (грузится распознавание) — уровень для кнопки «Слушать» считаем здесь: видно, что слышим.
          if (engAsr == null) { levelDb = (float) Math.max(Math.min(0, db(rms(win, n)) + micGain()), levelDb - 1.5); levelAt = System.currentTimeMillis(); }
        }
      }
      if (wasGiving) capOffer(GAP);
      rec.stop(); rec.release(); capRouted = null;
      try { getSystemService(AudioManager.class).unregisterAudioRecordingCallback(cb); } catch (Throwable e) {}
      log("🎙 микрофон отпущен");
    }, "capture"); capThread.start();
  }

  /** Подогрев вывода: Bluetooth-канал, простояв без данных, засыпает, и первая фраза после паузы
   *  ждёт его пробуждения. Пишем тишину, пока ничего не играем. Только для наушника — динамику
   *  это не нужно, а батарею тратит. */
  Thread warmThread;
  void startWarm() {
    if (warmThread != null && warmThread.isAlive()) return;
    warmThread = new Thread(() -> {
      float[] quiet = new float[3200];
      while (running) {
        try { Thread.sleep(80); } catch (InterruptedException e) { return; }
        if (!keepWarm || track == null || !btDuplex()) continue;
        if (System.currentTimeMillis() < muteUntil) continue;      // идёт настоящая озвучка
        try { synchronized (warmLock) { track.write(quiet, 0, quiet.length, AudioTrack.WRITE_NON_BLOCKING); } } catch (Throwable e) {}
      }
    }, "warm"); warmThread.start();
  }
  final Object warmLock = new Object();

  Thread vadThread;
  /** Нарезка на реплики. Сборку куска делаем сами, у sherpa берём только покадровый признак
   *  «речь/не речь». Причина — замер через воздух (results/2026-09-12-air.md): собственная сборка
   *  sherpa складывает в сегмент только речевые кадры, поэтому начало фразы срезается
   *  («Quanto custa a entrada?» → «Entrada.»), а паузы между репликами исчезают и соседние фразы
   *  склеиваются. Здесь: подпор начала из кольцевого буфера, хвост после конца речи и
   *  энергетический порог над измеренным фоном — кадр считается речью, только если Silero сказал
   *  «речь» И он громче фона на gateDb. */
  static final int FRAME_MS = Slicer.FRAME_MS;          // 512 отсчётов при 16 кГц
  /** Сборка куска — Slicer (подпор, хвост, выдержка, минимум речи, предел длины); его настройки меняет стенд. */
  final Slicer slicer = new Slicer();
  /** Два микрофона (MicPair, results/2026-10-15-dual-mic.md): auto — слушание пишет два канала, и если это два разных
   *  микрофона (MicPair.Detect по первым 2 с), распознаватель получает их сумму, выровненную по задержке куска; нарезка,
   *  перебивание, удержание и звук реплик — по среднему, как телефон отдавал и раньше. off — один канал, как до 16.10;
   *  on — складывать, даже если каналы совпали (стенд). Стенд: --es dualmic auto|on|off. */
  volatile String dualMode = "auto";
  /** Решение по нынешнему захвату: true — два микрофона, false — один, null — ещё не решено. */
  volatile Boolean dualMic = null;
  /** L и R кадров слушания до усиления (~32 с): кусок обычной длины с подпором и очередь при обычной работе. */
  final MicPair.Side side = new MicPair.Side(1000);
  /** Звук для распознавания вместо куска моно: {кусок, выровненная сумма}; кладёт emit, забирает recog. */
  final ArrayDeque<float[][]> asrAlt = new ArrayDeque<>();
  /** Минимум речи после срабатывания детектора, мс: в тишине и при включённом шумодаве нарезки. Минимум считался
   *  дважды — 0,25 с у silero и ещё 250 мс здесь, — и однословные ответы («Não», «Claro», «Нет») куска не давали.
   *  Перебор на записях (results/2026-10-08-asr-review.md): в тишине silero 0,064 с + 150 мс отдаёт их распознаванию
   *  без потерь по WER, в шуме то же стоит 4–6 п.п. от лишних разрезов — там остаются прежние 0,25 с + 250 мс.
   *  Решает DenoiseGate, как и шумодав. Стенд (--es minspeech, --es vadminspeech) ставит одно значение на всё. */
  static final int MIN_SPEECH_QUIET = 150, MIN_SPEECH_NOISE = 250;
  volatile int minSpeechFixed = -1; volatile float vadMinSpeechFixed = Float.NaN;
  volatile double gateDb = 6;

  void startVad() {
    if (vadThread != null && vadThread.isAlive()) return;
    vadThread = new Thread(() -> {
      // Сборка куска — slicer (Slicer): подпор, хвост, выдержка, минимум речи, предел длины; счётчики входа по
      // кадрам — рядом с самими кадрами, после усиления исходного звука уже нет.
      slicer.reset();
      // Шумодав нарезки: свой выход копится и отдаётся кадрами по 512; включает его DenoiseGate.
      OnlineSpeechDenoiser dn = null; String dnMode = "raw"; float[] dnBuf = new float[4096]; int dnLen = 0;
      double dnNoise = 0; long dnNs = 0, dnCpu = 0, dnFrames = 0, dnAll = 0; DenoiseGate gate = new DenoiseGate(); boolean musicNoted = false;
      Wiener qdn = new Wiener(); long qCpu = 0, qFrames = 0;   // ступень 3: в тишине детектор слышит фильтр Винера
      log(vadDnLine());
      while (running) {
        if (probing) { try { Thread.sleep(20); } catch (InterruptedException e) { return; } continue; }
        // Нарезке нужен только VAD — он поднимается вместе с распознаванием (engAsr), раньше перевода. До него
        // кадры не берём: они копятся в очереди и не теряются (владелец 03.10). --es earlylisten 0 — как было:
        // ждём всего движка.
        final Engine en = earlyListen ? engAsr : eng;
        if (en == null) { try { Thread.sleep(50); } catch (InterruptedException e) { return; } continue; }
        float[] win;
        try { win = capQ.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { return; }
        if (win == null) continue;
        if (win == RAW_END) { if (slicer.inSpeech) rawDropPending = true; else dropRawNow(); continue; }   // посреди фразы файл ещё нужен: выгрузка потеряла бы её целиком
        if (win == GAP) {                                 // кадры кончились: открытый кусок — сейчас, подпор — с чистого листа
          Slicer.Piece pc = slicer.gap(); en.vad.reset();
          if (pc != null) emit(pc);
          listenLive.reset(); continue;
        }
        vadSamples += win.length;
        Gain.Stats fs = new Gain.Stats();
        // Оценка фона — после усиления. Сменилось усиление (авто после фразы) — сдвигаем и её:
        // вверх она ползёт нарочно медленно, и после прибавки на 10 дБ порог по энергии минуту
        // считался бы от фона, заниженного на те же 10 дБ.
        double gNow = micGain();
        if (listenLiveReset) { listenLiveReset = false; listenLive.reset(); }
        if (gNow != gainListen.db) {
          if (noiseRms > 0) noiseRms *= Math.pow(10, (gNow - gainListen.db) / 20);
          listenLive.shift(gNow - gainListen.db);
        }
        gainListen.db = gNow; gainListen.limit = limiterOn; gainListen.apply(win, win.length, fs);
        double frame = rms(win, win.length);
        levelDb = (float) Math.max(db(frame), levelDb - 1.5); levelOver = fs.over > 0; levelAt = System.currentTimeMillis();
        listenLive.frame(db(frame), noiseRms > 0 ? db(noiseRms) : Double.NaN);
        liveQ = (float) listenLive.q(listenLive.speechDb()); liveSpeech = listenLive.voiced();
        String mode = vadDn;
        if (mode.equals("auto") && !mod(Modules.DENOISE)) mode = "raw";     // модуль «Шумоподавление» выключен
        if (!mode.equals(dnMode)) {
          if (!dnMode.equals("raw")) logDn(dnMode, dnNs, dnCpu, dnFrames, dnAll);
          if (dn != null) { dn.release(); dn = null; }
          dnMode = mode; dnLen = 0; dnNoise = 0; dnNs = 0; dnCpu = 0; dnFrames = 0; dnAll = 0; gate.reset(); musicNoted = false; qdn.reset();
          qCpu = 0; qFrames = 0; qCostCpu = 0; qCostFrames = 0;
          if ((mode.equals("dn") || mode.equals("dn_sil")) && (dn = en.onlineDenoiser(dnModel())) == null) { log("🔇 нет модели шумодава — нарезка по исходному"); vadDn = dnMode = "raw"; }
        }
        if (dnReset) {
          dnReset = false; dnLen = 0; dnNoise = 0; dnNs = 0; dnCpu = 0; dnFrames = 0; dnAll = 0; qCpu = 0; qFrames = 0; qCostCpu = 0; qCostFrames = 0;
          if (dnMode.equals("auto")) { gate.reset(); musicNoted = false; qdn.reset(); if (dn != null) { dn.release(); dn = null; } } else if (dn != null) dn.reset();
        }
        // «Только при шуме»: решает фон комнаты до этого кадра — та же оценка, что у «как слышно».
        if (dnMode.equals("auto")) {
          double room = noiseRms > 0 ? db(noiseRms) - gainListen.db : DenoiseGate.NONE;
          gate.t = vadDnGate; gate.v2 = vadDnLevel >= 2;
          int ev = gate.step(room);
          if (ev > 0) {
            if ((dn = en.onlineDenoiser(dnModel())) == null) { log("🔇 нет модели шумодава — нарезка по исходному"); vadDn = dnMode = "raw"; gate.reset(); }
            else { dnLen = 0; log(String.format(Locale.ROOT, "🔇 фон %.0f dBFS — шумодав нарезки включён", room)); tsv("vaddn_gate", "on", String.format(Locale.ROOT, "%.1f", room)); }
          } else if (ev < 0 && dn != null) {
            dn.release(); dn = null;
            log(String.format(Locale.ROOT, gate.offByMusic ? "🎵 фон %.0f dBFS — это музыка, шумодав нарезки выключен" : "🔇 фон %.0f dBFS — шумодав нарезки выключен", room));
            tsv("vaddn_gate", gate.offByMusic ? "off_music" : "off", String.format(Locale.ROOT, "%.1f", room));
          }
          // Музыка громче порога: шумодав там не помогает и рождает куски из мелодии — пишем один раз на эпизод.
          boolean mus = gate.music();
          if (mus && !musicNoted && !gate.on() && room >= gate.t) {
            musicNoted = true; log(String.format(Locale.ROOT, "🎵 фон %.0f dBFS, но это музыка — шумодав нарезки не включаю", room));
            tsv("vaddn_gate", "music", String.format(Locale.ROOT, "%.1f", room));
          } else if (!mus) musicNoted = false;
        }
        String eff = dnMode.equals("auto") ? (gate.on() ? "dn_sil" : "raw") : dnMode;
        if (!dnMode.equals("raw")) dnAll++;
        float[] dwin = win;
        if (dn != null) {
          long t0 = System.nanoTime(), c0 = android.os.Debug.threadCpuTimeNanos();
          float[] o = dn.run(win, 16000).getSamples();
          if (dnLen + o.length > dnBuf.length) dnBuf = Arrays.copyOf(dnBuf, 2 * (dnLen + o.length));
          System.arraycopy(o, 0, dnBuf, dnLen, o.length); dnLen += o.length;
          dwin = new float[win.length];                   // выхода ещё нет (задержка шумодава) — тишина
          if (dnLen >= win.length) { System.arraycopy(dnBuf, 0, dwin, 0, win.length); System.arraycopy(dnBuf, win.length, dnBuf, 0, dnLen - win.length); dnLen -= win.length; }
          dnNs += System.nanoTime() - t0; dnCpu += android.os.Debug.threadCpuTimeNanos() - c0; dnFrames++;
        }
        dnCostMode = dnMode; dnCostNs = dnNs; dnCostCpu = dnCpu; dnCostFrames = dnFrames; dnCostAll = dnAll;
        // Слушание включили заново: оценка фона — с чистого листа (прежняя могла остаться от другой комнаты или от
        // кадров нулей и поднимается по 0,3 дБ/с), кусок и подпор — тоже.
        if (vadReset) { vadReset = false; en.vad.reset(); slicer.reset(); noiseRms = 0; dnNoise = 0; if (dn != null) { dn.reset(); dnLen = 0; } }
        float[] vin = eff.equals("raw") ? win : dwin;
        if (dnMode.equals("auto") && vadDnLevel == 3) {   // фильтр идёт всегда — его оценка шума не должна отставать
          long c0 = android.os.Debug.threadCpuTimeNanos();
          float[] q = qdn.run(win);
          qCpu += android.os.Debug.threadCpuTimeNanos() - c0; qFrames++; qCostCpu = qCpu; qCostFrames = qFrames;
          if (!gate.on() && !gate.music()) vin = q;
        }
        // Минимум речи — по тишине или шуму (DenoiseGate): silero перестраивается только на переключении.
        boolean noisy = dnMode.equals("auto") && gate.on();
        teleGate = noisy; teleMusic = dnMode.equals("auto") && gate.music();          // для счётчиков телеметрии (emit)
        teleWiener = dnMode.equals("auto") && vadDnLevel == 3 && !gate.on() && !gate.music();
        slicer.minSpeechMs = minSpeechFixed >= 0 ? minSpeechFixed : noisy ? MIN_SPEECH_NOISE : MIN_SPEECH_QUIET;
        en.rebuildVad(!Float.isNaN(vadMinSpeechFixed) ? vadMinSpeechFixed : noisy ? Engine.VAD_MIN_SPEECH_NOISE : Engine.VAD_MIN_SPEECH_QUIET);
        en.vad.acceptWaveform(vin);
        boolean sp = en.vad.isSpeechDetected();
        while (!en.vad.empty()) en.vad.pop();          // внутренняя сборка sherpa не используется
        if (dnMode.equals("auto") && gate.v2 && !sp) gate.observeFrame(win);   // спектр фона: шум или музыка
        // Фон копим только в тишине: без этого «SNR» мерил бы речь относительно самой себя.
        // Вклад кадра ограничен сверху: речь, которую VAD не признал речью, иначе поднимает
        // «фон» разом на десяток децибел и портит SNR следующих сегментов.
        // Несимметрично: вниз быстро, вверх еле-еле. Симметричное усреднение ползло только вверх —
        // при плотном диалоге пауз почти нет, оценка фона набирала саму речь (−44 → −31 dBFS),
        // порог считался от неё и начинал резать речь: до распознавания доходило 20% фраз.
        // Кадр цифровой тишины (микрофон ещё не проснулся, заглушён системой, подвод тишины за потоком с диска) —
        // не фон комнаты: он ронял оценку на 26 дБ за 28 кадров, а поднимается она 90 с (Gain и Hearing такие кадры
        // не считают давно).
        if (!sp && frame * frame >= Gain.DEAD) {
          if (noiseRms == 0) noiseRms = frame;
          else if (frame < noiseRms) noiseRms = 0.9 * noiseRms + 0.1 * frame;
          else noiseRms = 0.999 * noiseRms + 0.001 * Math.min(frame, 2 * noiseRms);
        }
        if (noiseRms > 0) { roomDb = db(noiseRms) - gainListen.db; roomAt = android.os.SystemClock.uptimeMillis(); }
        boolean loud = noiseRms == 0 || frame >= noiseRms * Math.pow(10, gateDb / 20);
        if (eff.equals("dn")) {                           // порог и его фон — по очищенному; фон для экрана и журнала — прежний
          double df = rms(dwin, dwin.length);
          if (!sp) { if (dnNoise == 0) dnNoise = df; else if (df < dnNoise) dnNoise = 0.9 * dnNoise + 0.1 * df; else dnNoise = 0.999 * dnNoise + 0.001 * Math.min(df, 2 * dnNoise); }
          loud = dnNoise == 0 || df >= dnNoise * Math.pow(10, gateDb / 20);
        }
        boolean speech = sp && loud;
        if (speech) lastSpeechAt = System.currentTimeMillis();   // отсюда отсчитывается пауза до озвучки
        Slicer.Piece pc = slicer.feed(win, fs, speech, frame);
        if (pc == null) continue;
        if (pc.cut) en.vad.reset();                       // предел длины: у silero свой счёт 15 с — чтобы он не поднял порог посреди продолжения
        emit(pc);
        if (!slicer.inSpeech) {
          listenLive.reset();                             // цвет полоски — по каждой фразе, как её итог
          if (rawDropPending) dropRawNow();
        }
      }
    }, "vad"); vadThread.start();
  }
  /** Распознавателю — сумма двух микрофонов, выровненная по задержке куска (MicPair.delay, aligned): на шести записях
   *  комнаты WER 12,9 → 8,5 % (results/2026-10-15-dual-mic.md). Усиление — то же, что у куска моно. Нет L и R хоть
   *  одного кадра (подача моно, поток с диска, кадр от перебивания) — распознаётся моно. В at.tsv — задержка, мс, и
   *  сколько стоил подсчёт, мкс. */
  void dualAsr(Slicer.Piece pc, float[] out, double gdb) {
    float[][] lr = side.piece(pc.src);
    if (lr == null) { tsv("dualmic", "mono", "" + out.length); return; }
    long t0 = System.nanoTime();
    int lag = MicPair.delay(lr[0], lr[1], 16000);
    float[] a = MicPair.aligned(lr[0], lr[1], lag);
    Gain g = new Gain(16000); g.db = gdb; g.limit = limiterOn; g.apply(a, a.length, null);
    synchronized (asrAlt) { asrAlt.addLast(new float[][]{out, a}); while (asrAlt.size() > 32) asrAlt.removeFirst(); }
    tsv("dualmic", String.format(Locale.ROOT, "%.3f", lag / 16.0), "" + (System.nanoTime() - t0) / 1000);
  }
  /** Что распознавать вместо куска: его выровненная сумма, если она есть (dualAsr), иначе он сам. */
  float[] asrFor(float[] samples) {
    synchronized (asrAlt) {
      for (java.util.Iterator<float[][]> it = asrAlt.iterator(); it.hasNext(); ) { float[][] p = it.next(); if (p[0] == samples) { it.remove(); return p[1]; } }
    }
    return samples;
  }

  /** Поток до нарезки дочитан (RAW_END), но пришёл посреди фразы: файлы удаляются, когда она закроется. */
  boolean rawDropPending = false;
  void dropRawNow() { rawDropPending = false; Inbox in = inbox; int n = in == null ? 0 : in.dropRaw(); tsv("early", "raw_end", "" + (System.currentTimeMillis() - bootAt), "" + n); }

  /** Закрытый кусок — в очередь распознавания: как слышно, шаг авто-чувствительности, во время загрузки — на диск и в early. */
  void emit(Slicer.Piece pc) {
    final float[] out = pc.pcm; final Gain.Stats st = pc.st;
    if (Telemetry.collect && !standNow()) tele.listen(teleGate, teleWiener, teleMusic);
    final double nz = noiseRms; final long at = System.currentTimeMillis();
    if (dumpSegs != null) try { new DenoisedAudio(out, 16000).save(new File(dumpSegs, "seg_" + at + ".wav").getAbsolutePath()); } catch (Throwable e) {}
    final long pos = vadSamples; final double gdb = gainListen.db;
    if (Boolean.TRUE.equals(dualMic)) dualAsr(pc, out, gdb);
    // Авто сдвигается здесь, в момент нарезки, а не в очереди распознавания: иначе следующая
    // фраза шла бы ещё со старым усилением, а при подаче записи ×4 — несколько фраз.
    final double[] sf = Gain.speechFloor(out);
    if (autoOn() && !Double.isNaN(sf[0])) { autoDb += AUTO_STEP * (clampAuto(TARGET_DB - (sf[0] - gdb)) - autoDb); saveAuto(); }
    // Режим кнопок — на момент нарезки, а не когда очередь дойдёт до куска: удержание на своё время снимает
    // закрепление, и кусок, ждавший в очереди, шёл бы с чужим направлением («Да» при «слушать только RU» — в pt2ru).
    final String fd = fixedDir; final boolean au = autoLang && fd == null;
    if (isEarly()) {                                  // перевода ещё нет: распознаётся сейчас, остальное — за загрузкой
      final String d0 = fd != null ? fd : "pt2ru";
      final Inbox in = inbox; final File saved = in == null ? null : in.put("seg", at, d0, out);
      submitHeard(d0, out, saved, h -> { segNoiseDb = nz == 0 ? Double.NaN : db(nz); segDb = db(rms(out, out.length)); segAt = at; segPos = pos; hear(sf, st, gdb); route(out, h, fd, au); });
    } else
    submitPhrase(() -> { segNoiseDb = nz == 0 ? Double.NaN : db(nz); segDb = db(rms(out, out.length)); segAt = at; segPos = pos; hear(sf, st, gdb); route(out, null, fd, au); });
  }

  /** Слушание: чей это голос. С отпечатком голоса переводятся голоса разговора — те, кто сказал фразу
   *  кнопкой FALAR или две чёткие фразы слушанием (Voices), — и чёткая речь незнакомого голоса: на
   *  Voices.CLEAR_DB громче фона (владелец 05.11: в живых разговорах собеседники кнопку не нажимали, и слушание
   *  отбросило 2102 куска при 1171 принятом). Тихие обрывки вокруг не переводятся и в разговор не
   *  пишутся. Направление — из языка голоса, если оно не закреплено кнопками; ясный по тексту язык
   *  его поправит (translateOnce).
   *  Без отпечатка (модуль выключен или модели нет) — как раньше: переводится всё, что слышно. */
  /** pre — распознано заранее, во время загрузки (submitHeard): голос разговора решается здесь, уже с отпечатком.
   *  fixed и auto — режим кнопок на момент нарезки (emit), не на момент запуска задачи. */
  void route(float[] seg, Recog pre, String fixed, boolean auto) {
    String dir = fixed != null ? fixed : "pt2ru";
    Who w = null;
    if (voicesOn()) {
      double ms = seg.length / 16.0, snr = segDb - segNoiseDb;
      boolean clear = snr >= Voices.CLEAR_DB;                  // NaN — фон неизвестен: не чёткая
      String over = Double.isNaN(snr) ? "фон неизвестен" : String.format(Locale.ROOT, "%.0f дБ над фоном, нужно %.0f", snr, Voices.CLEAR_DB);
      if (!clear && chats.voices.none()) { skipVoice("skip_novoice", "🎤 голосов в разговоре нет, а речь нечёткая (" + over + ") — не перевожу; фраза кнопкой FALAR запомнит голос", ms, Float.NaN, true); return; }
      if (seg.length < Speaker.MIN_SECONDS * 16000) {
        if (!clear) { skipVoice("skip_short", "🎤 обрывок короче " + Speaker.MIN_SECONDS + " с и нечёткий (" + over + ") — по голосу не узнать, не перевожу", ms, Float.NaN, false); return; }
        log("🎤 обрывок короче " + Speaker.MIN_SECONDS + " с, но чёткий (" + over + ") — перевожу без номера голоса");
        process(dir, seg, 16000, auto, null, pre);
        return;
      }
      // Отпечаток — рядом с распознаванием, своим потоком; решение — до перевода (processText).
      final Speaker sp = spk;
      w = new Who(spkExec.submit(() -> sp.embed(seg, 16000)), true, seg, snr);
    }
    process(dir, seg, 16000, auto, w, pre);
  }
  /** Сегмент не переведён из-за голоса: в журнал и в at.tsv; на экран — только «голосов нет»
   *  (иначе слушание в новом разговоре выглядит сломанным), а не каждый чужой обрывок. */
  volatile long noVoiceHintAt = 0;
  void skipVoice(String kind, String m, double durMs, float score, boolean show) {
    log(m); tsvSeg(kind, "", "", "", Float.isNaN(score) ? "" : String.format(Locale.ROOT, "%.2f", score), durMs, 0, 0);
    long now = System.currentTimeMillis();
    if (show && now - noVoiceHintAt > 20_000) { noVoiceHintAt = now; hint(L.t("скажите фразу кнопкой FALAR — голос запомнится")); }
  }

  /** Сегмент двоих по голосам: отпечатки окон (Voices.WIN/HOP) своим потоком, метки, сглаживание, куски;
   *  границы — в тишину рядом (Voices.snap). Меньше четырёх окон — не режем: на голос нужно хотя бы два. */
  List<double[]> splitSeg(final float[] seg, Voices vs) {
    final double total = seg.length / 16000.0; final int n = Voices.windows(total);
    if (n < 4) return new ArrayList<>();
    final Speaker sp = spk;
    List<float[]> win;
    try {
      win = spkExec.submit(() -> {
        List<float[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
          int a = (int) Math.round(i * Voices.HOP * 16000), b = Math.min(seg.length, a + (int) Math.round(Voices.WIN * 16000));
          out.add(sp.embed(Arrays.copyOfRange(seg, a, b), 16000));
        }
        return out;
      }).get(15, java.util.concurrent.TimeUnit.SECONDS);
    } catch (Exception e) { log("🎤 разрез по голосам не посчитался: " + e); return new ArrayList<>(); }
    List<double[]> parts = Voices.parts(Voices.smooth(vs.labels(win)), total);
    for (int i = 1; i < parts.size(); i++) { double c = Voices.snap(seg, 16000, parts.get(i)[0], 0.4); parts.get(i - 1)[1] = c; parts.get(i)[0] = c; }
    return parts;
  }
  /** Голос фразы кнопкой FALAR — в голоса разговора, когда реплика уже на экране и звучит: перевод
   *  отпечатка не ждёт. Новый человек получает номер, знакомый подстраивает слепок; номер ложится в
   *  реплику по её метке, подпись на экране дорисовывается. Только в разговоре, где фраза сказана.
   *  Задача идёт в том же потоке, что и отпечаток (spkExec), и стоит в очереди после него. */
  void enrollLater(Who w, String lang, String asr, long chatId, long at) {
    spkExec.submit(() -> {
      float[] e = null;
      try { e = w.print.get(60, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignore) {}   // мимо живого пути: подождать не страшно
      long total = (System.nanoTime() - w.t0) / 1000000;
      if (e == null) { log("🎤 голос не записан: фраза короче " + Speaker.MIN_SECONDS + " с или отпечаток не посчитался"); return; }
      Chats c = chats;
      if (c == null || c.current != chatId) { log("🎤 разговор сменился — голос фразы не записан"); return; }
      Voices.Match m = c.voices.best(e, false); int before = c.voices.size();
      Voices.Voice v = c.enroll(e, lang, at);
      boolean placed = c.setWho(at, String.valueOf(v.n));
      String nm = v.name.isEmpty() ? Memo.intro(asr, lang) : null;
      boolean named = nm != null && c.nameVoice(v.n, nm, "auto");
      log("🎤 " + voiceNote(v, m, c.voices.size() > before) + String.format(Locale.ROOT, " · отпечаток готов через %d мс после фразы", total)
          + (named ? " · представился: " + nm : "") + (placed ? "" : " · реплики с этой меткой уже нет"));
      Listener l = listener; if (l != null) main.post(l::onHistory);
    });
  }
  /** Португальская речь, которая на самом деле не речь собеседника: владелец читает вслух
   *  фразу с экрана по транскрипции. Два признака, оба без настройки и без сети.
   *  Первый: сказанное почти целиком состоит из слов фразы, которая сейчас на экране — значит
   *  её прочли, а не произнесли заново. Второй: при слушании узнан голос разговора, который
   *  кнопкой говорил только по-русски, а речь португальская — он читает, а не говорит.
   *  Отпечаток голоса языка не различает — он опознаёт человека; язык берём из самого текста.
   *  Возвращает причину для показа или null. Молча не выбрасываем ничего: сегодня уже видели,
   *  как молчаливое поведение выглядит поломкой. */
  String readSkip(String dir, String asr, String who, String kind) {
    if (!"pt2ru".equals(dir) || !"asr".equals(kind)) return null;
    // Эхо проверяется при любом положении настройки: это не чтение человеком, а собственный
    // голос приложения, и переводить его обратно не нужно никогда.
    if (Heard.echo(asr, spokenPt, System.currentTimeMillis(), spokenPtEnd))
      return L.f("🔇 пропущено: это эхо моей же озвучки — «%s»", spokenPt.length() > 40 ? spokenPt.substring(0, 40) + "…" : spokenPt);
    if (readGuard == 0) return null;
    Voices.Voice v = who == null || chats == null ? null : chats.voices.get(who);
    if (v != null && v.ru > 0 && v.pt == 0) {
      // Не с экрана — значит, сказал сам: это вторая цифра метрики «Слов» (Learn.week, решение владельца
      // 03.10). Переводить её по-прежнему незачем — человек знает, что сказал.
      if (fromScreen(asr) == null) {
        Learn l = learn; if (l != null) l.recordSaid(System.currentTimeMillis());
        return L.f("🗣 «%s» сказал по-португальски сам — не перевожу, засчитано в «Слова»: «%s»", Voices.label(v), asr.length() > 40 ? asr.substring(0, 40) + "…" : asr);
      }
      return L.f("🔇 пропущено: «%s» говорит по-русски, а речь португальская — похоже, читает вслух", Voices.label(v));
    }
    String shown = fromScreen(asr);
    if (shown != null)
      return L.f("🔇 пропущено: вы прочли вслух фразу с экрана — «%s»", shown.length() > 40 ? shown.substring(0, 40) + "…" : shown);
    return null;
  }
  /** Португальские стороны последних реплик — то, что было на экране крупно. */
  String fromScreen(String asr) {
    List<String> shown = new ArrayList<>();
    synchronized (history) {
      for (Turn t : history.subList(Math.max(0, history.size() - Heard.DEPTH), history.size()))
        shown.add(t.dir.startsWith("pt") ? t.asr : (t.refined != null ? t.refined : t.mt));
    }
    return Heard.fromScreen(asr, shown);
  }

  /** Экран сообщает, что человек держит крупный текст и читает его вслух. */
  public void setReadingAloud(boolean on) {
    if (readingAloud == on) return;
    readingAloud = on;
    log(on ? "🔇 читаете вслух — микрофон не слушает" : "🎙 слушаю снова");
    if (!on) muteUntil = Math.max(muteUntil, System.currentTimeMillis() + 250);   // хвост своего голоса в буфере
  }
  public void setReadGuard(int v) {
    readGuard = Math.max(0, Math.min(2, v));
    getSharedPreferences("at", MODE_PRIVATE).edit().putInt("read_guard", readGuard).apply();
    log("🔇 пока читаю вслух: " + (readGuard == 0 ? "слушать всегда"
        : readGuard == 1 ? "молчать, пока держу текст" : "молчать, пока показана транскрипция"));
  }

  /** Набранная фраза. Отбой по языку здесь выключен: это не подслушанная комната, а явная просьба
   *  перевести — направление всё равно определяется по самому тексту. */
  public void typedText(String s) {
    if (s == null || s.trim().isEmpty()) return;
    final String t = s.trim();
    // Набрали во время загрузки: worker переведёт после неё; до тех пор фраза и на диске (Inbox).
    final Inbox in = inbox; final File saved = eng == null && in != null ? in.putText(System.currentTimeMillis(), t) : null;
    submitPhrase(() -> { try { processText("pt2ru", t, true, false, 0, 0, "набрано"); } finally { if (saved != null) saved.delete(); } });
  }

  /** Снимок с текстом — офлайн: распознать (Ocr), поправить слова (OcrWords), перевести абзацами
   *  тем же путём, что речь (словарь, свои слова, маски), сохранить реплику «📷» со снимком и
   *  прямоугольниками абзацев и показать перевод поверх фото (PhotoView). Без озвучки: снимок читают
   *  глазами — у меню или таблички это десятки строк (решение владельца 28.09). В выученное не
   *  копится (learn=false). jpg — уже повёрнутый по EXIF и уменьшенный до 2048 px снимок в каталоге
   *  снимков разговоров. */
  public void photoRead(final File jpg) {
    if (jpg == null || !jpg.exists() || ocr == null || !ocr.ready() || !mod(Modules.OCR)) return;
    final long chatId = chats == null ? 0 : chats.current;
    new Thread(() -> {
      long t0 = System.nanoTime();
      busy("live", L.k("читаю снимок…"), 0, 0);
      try {
        PhotoDone d = photoTranslate(jpg);
        if (d == null) { jpg.delete(); return; }
        long at = System.currentTimeMillis();
        org.json.JSONObject photo = new org.json.JSONObject().put("file", jpg.getName()).put("w", d.w).put("h", d.h).put("blocks", d.blocks);
        boolean saved = chats != null && chats.addTurn(chatId, Chats.turn("pt2ru", d.src.toString(), d.dst.toString(), Voices.OWNER, at).put("photo", photo));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        photoLog(d, ms);
        tsv("ocr", "" + d.w, "" + d.h, "" + d.pg.boxes, "" + d.pg.paras.size(), "" + d.done, "" + d.pg.loadMs, "" + d.pg.detMs, "" + d.pg.recMs, "" + ms);
        if (!saved) { log("📷 разговор удалили, пока читался снимок — реплике некуда лечь"); jpg.delete(); return; }
        Listener l = listener;
        if (l != null) main.post(() -> { l.onHistory(); l.onPhoto(chatId, at); });
      } catch (Throwable t) { Log.e(TAG, "photo", t); log("📷 не вышло прочитать снимок: " + t); jpg.delete(); }
      finally { busy("live", null, 0, 0); }
    }, "photo").start();
  }

  /** Прочитанный и переведённый снимок: абзацы с рамками для наложения и то, что идёт в журнал. */
  static class PhotoDone {
    final org.json.JSONArray blocks = new org.json.JSONArray(); final StringBuilder src = new StringBuilder(), dst = new StringBuilder();
    final List<String[]> fixes = new ArrayList<>(); int w, h, done, skipped; long ocrMs; Ocr.Page pg;
  }

  /** Чтение и перевод снимка — общее у реплики (photoRead) и стенда (photodry). null — текста нет
   *  (в журнал уже сказано). Абзац сначала правится по словарю (OcrWords): распознаватель теряет
   *  буквы, а переводчик на искажённом слове выдумывает («камыш» вместо «кармин»); в реплику
   *  уходит исправленный текст — его и переводили, а подлинник остаётся на самом снимке. */
  PhotoDone photoTranslate(File jpg) throws Exception {
    long t0 = System.nanoTime();
    android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
    o.inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888;
    android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeFile(jpg.getAbsolutePath(), o);
    if (bm == null) { log("📷 снимок не прочитался"); return null; }
    PhotoDone d = new PhotoDone();
    d.w = bm.getWidth(); d.h = bm.getHeight(); int[] px = new int[d.w * d.h];
    bm.getPixels(px, 0, d.w, 0, 0, d.w, d.h); bm.recycle();
    Ocr.Page pg = ocr.read(px, d.w, d.h); px = null; d.pg = pg;
    d.ocrMs = (System.nanoTime() - t0) / 1_000_000;
    if (pg.paras.isEmpty()) {
      log("📷 текста не нашлось за " + d.ocrMs + " мс (" + d.w + "×" + d.h + "; " + photoHow(pg) + ")"); hint(L.t("📷 на снимке не нашлось текста"));
      tsv("ocr", "" + d.w, "" + d.h, "" + pg.boxes, "0", "0", "" + pg.loadMs, "" + pg.detMs, "" + pg.recMs, "" + d.ocrMs);
      return null;
    }
    OcrWords ow = ocrWords();
    java.util.function.Predicate<String> known = wd -> ow != null && ow.known(wd);
    List<String> all = new ArrayList<>(); for (OcrCore.Para p : pg.paras) all.add(p.text);
    Set<String> brands = TextRules.brands(all, known);                  // марки по сайту, почте, ®, названию фирмы
    for (int i = 0; i < pg.paras.size(); i++) {
      busy("live", L.k("перевожу снимок…"), i, pg.paras.size());
      OcrCore.Para p = pg.paras.get(i);
      List<String[]> fx = new ArrayList<>();
      String text = ow == null ? p.text : ow.fix(p.text, fx, p.table && OcrWords.bare(p.text));   // чек — без знаков над буквами
      // Абзац, который распознаватель сам прочитал неуверенно, — каша («Porções por ombalad m •
      // or:o: 1lm»): её перевод закрыл бы собой настоящий текст на снимке. Такой остаётся как есть.
      String ru = null, why = p.score() < OcrCore.CONF_MIN ? "плохо прочитано" : photoSkip(text, p.table);
      if (why != null) text = p.text;                  // не переводится — показываем как прочитано, без правки
      else d.fixes.addAll(fx);
      if (why == null) {
        String sign = TextRules.unshoutSign(text, wd -> (ow != null && ow.common(wd)) || (words != null && words.isCommon(wd, "pt")), brands);
        // Вывеска из одного слова — марка, если оно из марок снимка или похоже на марку, а переводчик
        // его лишь переписал кириллицей («Rommanel» → «Ромманель»): тогда оно остаётся как на снимке.
        // Своё слово с переводом из списка важнее.
        String one = TextRules.oneWord(sign);
        boolean mine = one != null && words != null && !words.apply(sign, "pt", "ru", new ArrayList<>(), new ArrayList<>(), true).masked.equals(sign);
        if (one != null && !mine && brands.contains(OcrWords.plain(one))) why = "марка";
        else {
          Once r = translateOnce("pt2ru", sign, false, false, true, brands);
          if (r.skip == null && r.mt != null && !r.mt.trim().isEmpty()) ru = r.mt.trim();
          if (ru != null && ru.equals(text.trim())) ru = null;        // перевод тот же, что снимок («L:117126 16:26») — рисовать нечего
          if (ru != null && one != null && r.whits.isEmpty() && TextRules.brandLike(one, known) && TextRules.transliterated(one, ru)) { ru = null; why = "марка"; }
        }
      }
      if (why != null) d.skipped++;
      double[] f = p.frame(); org.json.JSONArray fa = new org.json.JSONArray();
      for (double v : f) fa.put(Math.round(v * 1000) / 1000.0);
      org.json.JSONObject b = new org.json.JSONObject().put("f", fa).put("src", text);
      if (ru != null) { b.put("dst", ru); d.done++; d.dst.append(d.dst.length() > 0 ? "\n" : "").append(ru); }
      d.blocks.put(b); d.src.append(d.src.length() > 0 ? "\n" : "").append(text);
    }
    return d;
  }
  static String photoHow(Ocr.Page pg) { return "детектор " + pg.detMs + " мс, распознаватель " + pg.recMs + " мс, модели " + pg.loadMs + " мс, рамок " + pg.boxes
      + (pg.strips > 0 ? " (из них полосой " + pg.strips + ")" : ""); }
  void photoLog(PhotoDone d, long ms) {
    StringBuilder fx = new StringBuilder();
    for (String[] c : d.fixes) fx.append(fx.length() > 0 ? ", " : "").append(c[0]).append("→").append(c[1]);
    log("📷 OCR за " + d.ocrMs + " мс, с переводом " + ms + " мс (" + d.w + "×" + d.h + "; " + photoHow(d.pg) + "): абзацев " + d.pg.paras.size()
        + ", переведено " + d.done + (d.skipped > 0 ? ", оставлено как есть " + d.skipped : "")
        + (d.fixes.isEmpty() ? "" : " · ✏ " + fx) + " · " + d.pg.lines.replace('\n', ' '));
  }

  /** Словарь правки слов снимка (assets/ocr_words_pt.txt.gz, сжат gzip): грузится один раз, при первом снимке. */
  private volatile OcrWords ocrWords; private volatile boolean ocrWordsTried;
  OcrWords ocrWords() {
    if (ocrWords != null || ocrWordsTried) return ocrWords;
    synchronized (this) {
      if (ocrWords == null && !ocrWordsTried) {
        ocrWordsTried = true; long t = System.nanoTime();
        try (java.io.InputStream in = new java.util.zip.GZIPInputStream(getAssets().open("ocr_words_pt.txt.gz"))) {
          ocrWords = OcrWords.load(in);
          log("📷 словарь правки слов: " + ocrWords.size() + " форм за " + (System.nanoTime() - t) / 1_000_000 + " мс");
        } catch (Throwable e) { log("📷 словарь правки слов не загрузился — снимки без правки: " + e); }
      }
    }
    return ocrWords;
  }

  static long med(List<Long> v) { if (v.isEmpty()) return 0; List<Long> c = new ArrayList<>(v); Collections.sort(c); return c.get(c.size() / 2); }
  static void write(File f, String text) throws java.io.IOException {
    try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8")) { w.write(text); }
  }

  /** Почему абзац снимка не переводить (null — переводить). Текст не на португальском остаётся
   *  как есть: английский абзац на табличке переводчик pt→ru превращал в мусор («⁇ 2019 ⁇ Все
   *  права защищены»). Одиночные служебные слова («DO») и обрывки без букв — тоже: переводчик
   *  на них выдумывает. Короткое название («SAÍDA», «Guapíara») переводится — это и нужно. */
  String photoSkip(String t) { return photoSkip(t, false); }
  /** table — строка таблицы (чек, прейскурант): язык по доле знакомых слов не судится. Позиция чека
   *  «002 7890000000017 ARROZ PRATINHO BCO 5KG» — марка и сокращение, знакомо одно слово из трёх,
   *  и она уходила в «не португальский». Везде проверку не снять: на наборе вывесок тогда в перевод
   *  пошли бы список фамилий на табличке (5 строк) и мусор распознавания (3). */
  String photoSkip(String t, boolean table) {
    String letters = t.replaceAll("[^\\p{L}]", "");
    if (letters.length() < 2) return "без букв";
    // адрес сайта или почты переводчик дополнял выдумкой: «2019 Cepera.com. Все права защищены.»
    if (OcrCore.webby(t)) return "адрес сайта или почты";
    boolean func = true;
    for (String w : t.trim().split("\\s+")) if (!OcrCore.CONT.contains(w.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase(Locale.ROOT))) { func = false; break; }
    if (func) return "служебные слова";
    // Доля знакомых слов — по словарю снимков (72 тыс. форм), а не по словарю речи (17 тыс.): на
    // этикетке «espessante», «carboidratos», «corante» — обычные слова, которых в речи не бывает,
    // и абзац состава уходил в «не португальский». Английский абзац таблички набирает 0,2–0,33.
    if (table) return null;
    OcrWords ow = ocrWords();
    double lk = ow != null ? ow.share(t) : words != null ? words.looksLike(t, "pt") : -1;
    if (lk >= 0 && lk < (ow != null ? OcrWords.LANG_MIN : LANG_MIN)) return "не португальский";
    return null;
  }

  /** Снимок: сначала текст, потом обычный путь перевода. Разделение намеренное — распознаёт
   *  снимок один узел, а переводит тот же самый, что и речь, со словарём, своими словами и
   *  накоплением слов для изучения. Поэтому облачная модель просится вернуть только текст,
   *  а не перевод: перевод у нас свой и офлайновый. */
  /** Вид реплики из голосового мессенджера (processText): без озвучки, с пометкой Chats.VOICE. */
  static final String VOICE_KIND = "голосовое";

  /** Голосовое из мессенджера (VoiceMsg; владелец 15.10). f — копия файла у Falar (ShareActivity, выбор файла,
   *  стенд --es voicefile), from — пакет, откуда прислали (может быть null). Своим потоком, как снимок: длинное
   *  голосовое не держит очередь живой речи. Звук — системным кодеком (ClipCodec), 16 кГц; нарезка — своим VAD и
   *  Slicer, без ворот слушания (голоса разговора, чтение вслух, эхо): говорит человек из мессенджера, его голос
   *  разговору не знаком. Распознанное — одной репликой собеседника с пометкой 🎙 в открытом разговоре (решение
   *  владельца 15.10), без озвучки: голосовое читают. Временная копия удаляется. */
  /** Голосовые — по одному и по порядку: прислали несколько — реплики встанут в том же порядке. */
  final ExecutorService voiceWorker = Executors.newSingleThreadExecutor(r -> new Thread(r, "voicemsg"));
  public void voiceMessage(final File f, final String from) {
    final long chatId = chats == null ? 0 : chats.current;
    voiceWorker.submit(() -> {
      try {
        if (eng == null) { log("🎙 голосовое пришло раньше движков — не прочитано"); hint(L.t("🎙 голосовое не прочитано: Falar ещё загружается")); return; }
        busy("live", L.k("читаю голосовое…"), 0, 0);
        int[] rate = {16000}; float[] x;
        try { x = ClipCodec.decode(f, rate, 120_000); }
        catch (Throwable t) { log("🎙 голосовое не раскрылось (" + f.getName() + "): " + t); hint(L.t("🎙 голосовое не открылось: такой формат звука не поддерживается")); return; }
        if (rate[0] != 16000) x = Clips.resample(x, rate[0], 16000);
        final double sec = x.length / 16000.0;
        if (sec > VoiceMsg.MAX_SECONDS) {
          log("🎙 голосовое " + VoiceMsg.duration(sec) + " — длиннее " + VoiceMsg.MAX_SECONDS / 60 + " мин, не беру");
          hint(L.f("🎙 голосовое длиннее %d мин — не беру", VoiceMsg.MAX_SECONDS / 60)); return;
        }
        long t0 = System.nanoTime();
        List<float[]> pieces = sliceVoice(x);
        List<String> texts = new ArrayList<>(); long asrMs = 0;
        List<WordConf.Word> heard = new ArrayList<>();   // слова всех кусков подряд — по ним сомнительные (WordConf)
        for (int k = 0; k < pieces.size(); k++) {
          busy("live", L.k("распознаю голосовое…"), k, pieces.size());
          Recog h = recog("pt2ru", pieces.get(k), 16000, eng);
          asrMs += h.ms; texts.add(h.ar.text); heard.addAll(WordConf.words(h.ar.tokens, h.ar.probs));
        }
        String text = VoiceMsg.join(texts);
        log("🎙 голосовое " + VoiceMsg.duration(sec) + (from == null ? "" : " из " + from) + ": кусков " + pieces.size()
            + ", нарезка и распознавание " + (System.nanoTime() - t0) / 1000000 + " мс" + (text.isEmpty() ? " — речи не нашлось" : ""));
        if (text.isEmpty()) { hint(L.f("🎙 в голосовом (%s) речи не нашлось", VoiceMsg.duration(sec))); return; }
        // Откуда пришло — ответ («Отправить перевод…») уходит туда же, пока открыт этот разговор.
        if (from != null) getSharedPreferences("at", MODE_PRIVATE).edit().putString("voice_src_pkg", from).putLong("voice_src_chat", chatId).apply();
        processText("pt2ru", unshout(text), true, false, sec * 1000, asrMs, VOICE_KIND, chatId, null, x, 16000, null, heard);
      } catch (Throwable t) { Log.e(TAG, "voicemsg", t); log("🎙 голосовое: ошибка " + t); }
      finally {
        busy("live", null, 0, 0);
        File dir = new File(getCacheDir(), "voice");
        if (dir.equals(f.getParentFile())) f.delete();     // своя временная копия; файл стенда остаётся
      }
    });
  }
  /** Голосовое — на куски речи: свой VAD (Engine.newVad, слушание не трогается) и Slicer с порогами VoiceMsg.
   *  Кадры — как у слушания, 512 отсчётов (32 мс); после конца — gap(): открытый кусок закрывается тем, что есть. */
  List<float[]> sliceVoice(float[] x) {
    List<float[]> out = new ArrayList<>();
    com.k2fsa.sherpa.onnx.Vad v = eng.newVad(eng.vadThreshold, eng.vadMinSilence, Engine.VAD_MIN_SPEECH_QUIET);
    try {
      Slicer s = new Slicer();
      s.preRollMs = VoiceMsg.PRE_ROLL_MS; s.hangMs = VoiceMsg.HANG_MS; s.tailMs = VoiceMsg.TAIL_MS;
      s.minSpeechMs = VoiceMsg.MIN_SPEECH_MS; s.maxSpeechMs = VoiceMsg.MAX_SPEECH_MS;
      Gain.Stats none = new Gain.Stats();
      for (int o = 0; o + 512 <= x.length; o += 512) {
        float[] fr = Arrays.copyOfRange(x, o, o + 512);
        v.acceptWaveform(fr);
        boolean sp = v.isSpeechDetected();
        while (!v.empty()) v.pop();                   // внутренняя сборка sherpa не используется, как и в слушании
        Slicer.Piece pc = s.feed(fr, none, sp, rms(fr, fr.length));
        if (pc == null) continue;
        out.add(pc.pcm);
        if (pc.cut) v.reset();
      }
      Slicer.Piece pc = s.gap();
      if (pc != null) out.add(pc.pcm);
    } finally { try { v.release(); } catch (Throwable ignore) {} }
    return out;
  }

  public void photoText(byte[] jpeg, boolean allowCloud) {
    if (jpeg == null || jpeg.length == 0) return;
    // Снимок читается в отдельном потоке, а не в общем рабочем: облачное чтение занимало
    // до двух минут, и всё это время распознавание речи стояло в очереди за ним.
    new Thread(() -> {
      long t0 = System.nanoTime();
      String text = null, how = null;
      if (allowCloud && cloudReady()) {
        text = cloud.image(jpeg); how = "облако " + cloud.lastUsed;
      }
      if ((text == null || text.trim().isEmpty()) && !allowCloud) {
        log("📷 офлайн-распознавание не справилось. Долгое нажатие на 📷 — прочитать в облаке.");
        return;
      }
      long ms = (System.nanoTime() - t0) / 1000000;
      if (text == null || text.trim().isEmpty()) {
        log("📷 текста не нашлось за " + ms + " мс (снимок " + (jpeg.length / 1024) + " КБ)"
            + (!cloudReady() ? ": офлайн-чтения нет, облако недоступно" : ": " + cloud.lastError));
        return;
      }
      log("📷 " + how + " за " + ms + " мс (снимок " + (jpeg.length / 1024) + " КБ): " + text.replace('\n', ' '));
      processText("pt2ru", unshout(text.trim()), true, false, 0, ms, "фото");
    }, "photo").start();
  }
  /** Офлайн-распознавание текста на снимке (models/ocr). Без моделей снимок читает облако — по
   *  согласию на каждый снимок. */
  public volatile Ocr ocr;

  /** Вывески пишут прописными, а модель перевода на таком входе ломается: «FARMÁCIA» она перевела
   *  как «АФРАКТИКА». Слово целиком из прописных приводим к обычному виду — смысл тот же,
   *  а токенизация становится той, на которой модель обучалась. Аббревиатуры до трёх букв
   *  (CEP, RG) не трогаем: там прописные значащие. */
  static String unshout(String s) {
    StringBuilder b = new StringBuilder(s.length());
    for (String w : s.split("(?<=\\s)|(?=\\s)")) {
      String core = w.replaceAll("[^\\p{L}]", "");
      if (core.length() > 3 && core.equals(core.toUpperCase(Locale.ROOT)) && !core.equals(core.toLowerCase(Locale.ROOT))) {
        int i = 0; while (i < w.length() && !Character.isLetter(w.charAt(i))) i++;
        b.append(w, 0, i);
        if (i < w.length()) b.append(Character.toUpperCase(w.charAt(i))).append(w.substring(i + 1).toLowerCase(Locale.ROOT));
      } else b.append(w);
    }
    return b.toString();
  }

  void process(String dirIn, float[] samples, int sr) { process(dirIn, samples, sr, autoLang && fixedDir == null); }
  /** auto — определять язык по тексту. Для кнопки удержания это всегда так: она принимает тот
   *  язык, который в неё сказали, независимо от того, что слушается постоянно. */
  void process(String dirIn, float[] samples, int sr, boolean auto) { process(dirIn, samples, sr, auto, null); }
  /** who — чей голос (route) или отпечаток фразы кнопкой (pttStop); null — голоса не при деле. */
  void process(String dirIn, float[] samples, int sr, boolean auto, Who who) { process(dirIn, samples, sr, auto, who, null); }
  /** pre — распознано заранее, пока грузился перевод (submitHeard); null — распознать здесь. */
  void process(String dirIn, float[] samples, int sr, boolean auto, Who who, Recog pre) {
    try {
      final long chatId = chats == null ? 0 : chats.current;   // до распознавания: окно ~2 с, за которое разговор успевают сменить
      String dir = dirIn;
      final double durMs = samples.length * 1000.0 / sr;
      busy("live", L.k("распознаю речь…"), 0, 0);
      Recog h = pre != null ? pre : recog(dir, samples, sr, eng);
      String asr = h.ar.text;
      if (asr.isEmpty()) { log("(тишина / не распознано, " + String.format("%.1f", samples.length / (double) sr) + " с)"); tsvSeg("silence", dir, "", "", "", durMs, h.ms, 0); return; }
      processText(dir, asr, auto, true, durMs, h.ms, "asr", chatId, who, samples, sr, h.cuts, WordConf.words(h.ar.tokens, h.ar.probs));   // звук — без подставленной тишины
    } catch (Throwable t) { Log.e(TAG, "process", t); log("Ошибка: " + t); tsv("error", dirIn, String.valueOf(t)); }
    finally { busy("live", null, 0, 0); }
  }

  /** Результат чистого перевода — без озвучки, журнала и записи в разговор. */
  static class Once {
    String dir, src, tgt, asr, mt, tag, maskedSrc, maskedMt, skip, skipKind, lkTag = "";
    List<String[]> slots = new ArrayList<>(); List<WordList.Hit> whits = new ArrayList<>();
    Phrasebook.Hit hit; int hits = 0; boolean cacheable;
  }

  /** Всё после распознавания и до озвучки: направление по языку, свои слова, маски, словарь, MT,
   *  снятие масок, pt-BR, удаление <unk>. Выделено из processText, потому что правка реплики
   *  требует только перевода. skip != null — реплика отбита фильтром языка, причина там.
   *
   *  gate — отбивать ли реплику, не похожую на ожидаемый язык. Для микрофона да: туда попадает
   *  чужая речь из комнаты. Для набранного и снятого — нет: это попросили перевести явно. */
  Once translateOnce(String dirIn, String asrIn, boolean auto, boolean gate) throws Exception { return translateOnce(dirIn, asrIn, auto, gate, false); }
  /** sign — текст вывески (снимок): в выученное не копится — он не сказан в разговоре, и его
   *  повторы портили бы и быстрый путь, и частоты; название улицы — только с заглавной
   *  (TextRules.mask strictNames: регистр у вывески осмыслен после unshoutSign). */
  Once translateOnce(String dirIn, String asrIn, boolean auto, boolean gate, boolean sign) throws Exception { return translateOnce(dirIn, asrIn, auto, gate, sign, null); }
  /** brands — марки снимка (TextRules.brands): у вывески их слова переводчику не показываются. */
  Once translateOnce(String dirIn, String asrIn, boolean auto, boolean gate, boolean sign, Set<String> brands) throws Exception {
    boolean learn = !sign;
    Once r = new Once();
    String dir = dirIn, asr = asrIn;
    String src = dir.substring(0, 2), tgt = dir.substring(3);
    // Направление берём из самого текста. Parakeet многоязычный и пишет на том языке, который
    // услышал, — значит язык реплики уже известен, и закреплять направление заранее незачем.
    // В магазине жёсткое pt→ru выбросило 59% сегментов: это была русская речь владельца.
    if (auto && words != null) {
      double pp = words.looksLike(asr, "pt"), rr = words.looksLike(asr, "ru");
      if (pp >= 0 && rr >= 0 && Math.abs(pp - rr) > 0.15) {
        String want = pp > rr ? "pt2ru" : "ru2pt";
        if (!want.equals(dir)) { dir = want; src = dir.substring(0, 2); tgt = dir.substring(3); }
      }
    }
    r.dir = dir; r.src = src; r.tgt = tgt;
    asr = TextRules.fixAsr(asr, src);                                     // у parakeet нет «ё», она выходит как <unk>
    WordList.Result wr = words == null ? null : words.apply(asr, src, tgt, r.slots, r.whits, sign);   // снимок — только точно
    String pre = wr == null ? asr : wr.masked;
    if (wr != null) asr = wr.readable;                                   // дальше везде — исправленный текст // свои слова — раньше адресного шаблона
    TextRules.Masked mk = TextRules.mask(pre, src, r.slots, sign, brands); // §6 ярус 3: числа/цены/адреса в плейсхолдеры
    r.slots = mk.slots; r.asr = asr; r.maskedSrc = mk.text;
    if (words != null) {                                                  // parakeet многоязычный и сам решает, что услышал
      double lk = words.looksLike(mk.text, src);
      // Короткую реплику судим по составу, а не по длине: «Sim», «Да», «Сколько?» — это
      // самые частые реплики разговора, и они же копятся в словарь для обучения.
      if (gate && lk == -2 && !words.shortOk(mk.text, src)) {
        r.skip = "(короткое и не похоже на " + (src.equals("pt") ? "португальский" : "русский") + ", пропускаю: «" + asr + "»)"; r.skipKind = "skip_short"; return r; }
      if (gate && lk >= 0 && lk < LANG_MIN) {
        r.skip = "(не похоже на " + (src.equals("pt") ? "португальский" : "русский") + ", доля своих слов " + String.format("%.2f", lk) + " — пропускаю: «" + asr + "»)";
        r.skipKind = "skip_lang"; r.lkTag = String.format(Locale.ROOT, "%.2f", lk); return r; }
    }
    // Вывеска, где после масок не осталось слов, — только сокращения, числа и знаки («SP /CNPJ:
    // 62.162.243/0003-45»). Переводчику тут нечего переводить, и он выдумывал «Модель:». Слоты
    // подставляются сами, сокращения — своим переводом: «Сан-Паулу /ИНН: 62.162.243/0003-45».
    if (sign && !TextRules.hasWords(mk.text)) {
      r.mt = TextRules.unmask(mk.text, mk, tgt); r.maskedMt = mk.text; r.tag = "без переводчика: сокращения и числа";
      return r;
    }
    Phrasebook.Hit hit = pb.lookup(dir, mk.text); String mt, tag, maskedMt; int hits = 0;
    if (hit != null) { maskedMt = hit.dst; mt = TextRules.unmask(hit.dst, mk, tgt); tag = hit.kind; }
    else {
      String[] sents = mk.text.split(SENT);                               // parakeet пунктуирует обе стороны
      if (sents.length > 1) {                                             // по предложениям: словарь там, где попал
        StringBuilder sb = new StringBuilder(); int pbHits = 0;
        for (String sn : sents) {
          // у вывески предложение из одних сокращений и чисел — как есть, как и строка без слов выше:
          // «ICPA CEPÊRA XQ1. XQ2, XQ3 - XQ4» переводчик превращал в «… Модель: XQ2 XQ4, XQ3»
          if (sign && !TextRules.hasWords(sn)) { if (sb.length() > 0) sb.append(' '); sb.append(sn); continue; }
          Phrasebook.Hit h = pb.lookup(dir, sn);
          String part; if (h != null) { part = h.dst; pbHits++; } else { part = eng.translate(dir, sn); if (learn) pb.record(dir, sn, part); }
          if (sb.length() > 0) sb.append(' '); sb.append(part);
        }
        maskedMt = sb.toString(); mt = TextRules.unmask(maskedMt, mk, tgt);
        tag = pbHits > 0 ? "словарь+MT (" + pbHits + "/" + sents.length + ")" : "MT (" + sents.length + " фразы)";
      } else {
        String mtM = eng.translate(dir, mk.text); hits = learn ? pb.record(dir, mk.text, mtM) : 0;
        // На третьем повторе фраза стала быстрой — и её выученный перевод (в том числе правка от
        // облака) должен прозвучать уже сейчас, а не со следующего раза.
        if (hits >= Phrasebook.PROMOTE_HITS) { Phrasebook.Hit fh = pb.lookup(dir, mk.text); if (fh != null) mtM = fh.dst; }
        maskedMt = mtM; mt = TextRules.unmask(mtM, mk, tgt); tag = hits >= Phrasebook.PROMOTE_HITS ? "выучено (" + hits + "×)" : "MT" + (hits > 1 ? " (" + hits + "×)" : "");
      }
    }
    // Неизвестный модели токен выходит как «<unk>» и доезжал до экрана и до озвучки.
    if (mt.indexOf('<') >= 0) mt = mt.replace("<unk>", "").replaceAll("\\s{2,}", " ").trim();
    if (maskedMt.indexOf('<') >= 0) maskedMt = maskedMt.replace("<unk>", "").replaceAll("\\s{2,}", " ").trim();
    if (tgt.equals("pt")) { String br = TextRules.toBrazilian(mt); if (!br.equals(mt)) { mt = br; tag += " · pt-BR"; } maskedMt = TextRules.toBrazilian(maskedMt); }
    if (!r.whits.isEmpty()) { StringBuilder w = new StringBuilder();
      for (WordList.Hit x : r.whits) w.append(w.length() > 0 ? ", " : "").append(x.found.replaceAll("[.,!?;:]+$", "")).append("→").append(x.e.side(tgt));
      tag += " · 📝 " + w; }
    if (mk.slots.size() > r.whits.size()) tag += " · маска×" + (mk.slots.size() - r.whits.size());
    r.mt = mt; r.tag = tag; r.maskedMt = maskedMt; r.hit = hit; r.hits = hits; r.cacheable = hit != null || hits >= Phrasebook.PROMOTE_HITS;
    return r;
  }

  /** Всё после распознавания: перевод (translateOnce), озвучка, журнал, запись в разговор.
   *  Вынесено из звукового пути потому, что текст приходит не только с микрофона: снимок вывески
   *  и набранная фраза должны пройти ровно тот же маршрут, иначе у них будет свой перевод мимо
   *  словаря и мимо изучения слов. Разговор снимается в начале: реплика ляжет в тот, где была
   *  сказана, даже если за время распознавания человек переключился на другой. */
  void processText(String dirIn, String asrIn, boolean auto, boolean gate, double durMs, long srcMs, String kind) {
    processText(dirIn, asrIn, auto, gate, durMs, srcMs, kind, chats == null ? 0 : chats.current);
  }
  void processText(String dirIn, String asrIn, boolean auto, boolean gate, double durMs, long srcMs, String kind, final long chatId) {
    processText(dirIn, asrIn, auto, gate, durMs, srcMs, kind, chatId, null);
  }
  void processText(String dirIn, String asrIn, boolean auto, boolean gate, double durMs, long srcMs, String kind, final long chatId, Who whoIn) {
    processText(dirIn, asrIn, auto, gate, durMs, srcMs, kind, chatId, whoIn, null, 0, null);
  }
  /** pcm, sr — звук, который слышал распознаватель: он ляжет рядом с репликой, если включено
   *  «Хранить звук собеседников» и речь португальская. */
  void processText(String dirIn, String asrIn, boolean auto, boolean gate, double durMs, long srcMs, String kind, final long chatId, Who whoIn, final float[] pcm, final int sr, final int[] cuts) {
    processText(dirIn, asrIn, auto, gate, durMs, srcMs, kind, chatId, whoIn, pcm, sr, cuts, null);
  }
  /** heard — слова, которые слышал распознаватель, с уверенностью в каждом (WordConf.words): по ним сомнительные
   *  слова реплики. null — набранный текст, снимок, распознавание без вероятностей. */
  void processText(String dirIn, String asrIn, boolean auto, boolean gate, double durMs, long srcMs, String kind, final long chatId, Who whoIn, final float[] pcm, final int sr, final int[] cuts, final List<WordConf.Word> heard) {
    busy("live", L.k("перевожу…"), 0, 0);
    try {
      long t1 = System.nanoTime();
      String who = null, spkTag = null;
      Voices.Voice alt = null;                 // второй голос сегмента, похожего на двоих, если разрез не нашёлся
      // Слушание: принятый кусок — в голоса разговора, когда реплика ляжет (Chats.heard): отпечаток и чей он
      // (null — человек новый, голос заведётся без номера).
      float[] heardE = null; Voices.Voice heardV = null;
      // Слушание: голос разговора или чужой — после распознавания и до перевода. Отпечаток считался
      // рядом с распознаванием; обычно он готов, и ждать не приходится (ждал — в журнале).
      if (whoIn != null && whoIn.n != null) {                    // кусок разрезанного сегмента: голос уже решён
        who = whoIn.n; spkTag = " · 🎤 голос " + who + " (кусок сегмента двоих)";
        Voices.Voice v = chats == null ? null : chats.voices.get(who);
        if (auto && v != null) dirIn = "ru".equals(v.lang) ? "ru2pt" : "pt2ru";
      } else if (whoIn != null && whoIn.listen) {
        float[] e = null; long tw = System.nanoTime();
        boolean late = false;
        try { e = whoIn.print.get(PRINT_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (java.util.concurrent.TimeoutException x) { late = true; } catch (Exception ignore) {}
        long waited = (System.nanoTime() - tw) / 1000000, total = (tw - whoIn.t0) / 1000000 + waited;
        Voices vs = chats == null ? new Voices() : chats.voices;
        Voices.Match m = vs.bestHeard(e);                          // и голоса, ждущие второй фразы
        if (e == null) {
          // Отпечаток не успел или не посчитался: фразу переводим без номера — потерять реплику
          // участника хуже, чем пропустить обрывок чужого (владелец 01.10).
          log("🎤 " + (late ? "отпечаток не успел за " + PRINT_WAIT_MS / 1000 + " с" : "отпечаток не посчитался") + " — перевожу без номера голоса");
          tsvSeg(late ? "voice_late" : "voice_fail", "", "", "", "", durMs, waited, 0);
        } else if (!m.hit() && !whoIn.clear()) {
          skipVoice("skip_voice", String.format(Locale.ROOT, "🎤 чужой голос: ближе всех «%s» — %.2f, нужно %.2f · речь %s над фоном · не перевожу (отпечаток %d мс, ждал %d мс)",
                  m.v == null ? "никто" : m.v.n > 0 ? Voices.label(m.v) : "голос без номера", m.score, m.thr,
                  Double.isNaN(whoIn.snr) ? "?" : String.format(Locale.ROOT, "%.0f дБ", whoIn.snr), total, waited), durMs, m.score, false);
          return;
        } else if (!m.hit()) {
          // Незнакомый, но чёткий (владелец 05.11): переводим, человек — новый голос разговора; номер у него —
          // со второй фразы, первой ставится задним числом.
          heardE = e;
          spkTag = String.format(Locale.ROOT, " · 🎤 голос незнакомый, но чёткий: %.0f дБ над фоном (ближе всех %s — %.2f, нужно %.2f; отпечаток %d мс, ждал %d мс)",
              whoIn.snr, m.v == null ? "никто" : m.v.n > 0 ? "«" + Voices.label(m.v) + "»" : "голос без номера", m.score, m.thr, total, waited);
        }
        if (e != null && m.hit()) {
          // Двое подряд: сегмент похож сразу на двоих — режем по окнам и распознаём куски отдельно.
          // Распознавание по одному куску на язык: смешанный сегмент оно пишет на языке начала
          // («Кто эта девочка? Это Кейко» после португальской фразы вышло «É Keiko.»). Только между
          // голосами с номером: у ждущего второй фразы слепок из одного куска.
          Voices.Match mc = m.v.n > 0 ? vs.best(e, true) : null;
          if (mc != null && whoIn.seg != null && mc.next != null && mc.nextScore >= Voices.SPLIT && whoIn.seg.length >= 2 * 16000) {
            long ts = System.nanoTime();
            List<double[]> parts = splitSeg(whoIn.seg, vs);
            if (parts.size() >= 2) {
              StringBuilder pl = new StringBuilder();
              for (double[] pt : parts) pl.append(String.format(Locale.ROOT, " · %s %.1f–%.1f с", Voices.label(vs.get((int) pt[2])), pt[0], pt[1]));
              log(String.format(Locale.ROOT, "🎤 двое в одном сегменте (%.2f и %.2f к «%s» и «%s»), разрез за %d мс:%s",
                  m.score, m.nextScore, Voices.label(m.v), Voices.label(m.next), (System.nanoTime() - ts) / 1000000, pl));
              busy("live", null, 0, 0);
              for (double[] pt : parts) {
                int a = (int) Math.round(pt[0] * 16000), b = Math.min(whoIn.seg.length, (int) Math.round(pt[1] * 16000));
                if (b - a < 0.4 * 16000) continue;                 // меньше 0,4 с — распознавать нечего
                Voices.Voice v = vs.get((int) pt[2]);
                process(v != null && "ru".equals(v.lang) ? "ru2pt" : "pt2ru", Arrays.copyOfRange(whoIn.seg, a, b), 16000, auto, new Who(String.valueOf((int) pt[2])));
              }
              return;
            }
            log(String.format(Locale.ROOT, "🎤 сегмент похож на двоих (%.2f и %.2f), но окна разреза не нашли — одной репликой", mc.score, mc.nextScore));
            alt = mc.next;
          }
          who = m.v.n > 0 ? String.valueOf(m.v.n) : null;
          // Слепок подстраивается под принятый кусок (П3 замера 05.11), но не под сегмент двоих: в нём оба голоса.
          if (alt == null) { heardE = e; heardV = m.v; }
          spkTag = String.format(Locale.ROOT, " · 🎤 голос %s %.2f (отпечаток %d мс, ждал %d мс)", who != null ? who : "без номера", m.score, total, waited);
          if (auto) dirIn = "ru".equals(m.v.lang) ? "ru2pt" : "pt2ru";   // язык голоса — по умолчанию; ясный текст поправит
        }
      }
      Once r = translateOnce(dirIn, asrIn, auto, gate);
      busy("live", null, 0, 0);                    // перевод готов; озвучка слышна сама
      if (r.skip != null) { log(r.skip); tsvSeg(r.skipKind, r.dir, r.asr, "", r.lkTag, durMs, srcMs, 0); return; }
      // Двое без разреза: номер — тому из двоих, чей язык совпал с текстом; «читает вслух» по голосу такой
      // сегмент не судим — в нём говорили оба (стенд 01.10: остаток фразы A с фразой B ушёл голосу B и
      // был отброшен как «русский голос читает португальскую фразу»).
      if (alt != null && chats != null) {
        Voices.Voice cur = chats.voices.get(who);
        if (cur != null && !r.src.equals(cur.lang) && r.src.equals(alt.lang)) { who = String.valueOf(alt.n); spkTag += " · номер по языку текста"; }
      }
      String guard = readSkip(r.dir, r.asr, alt != null ? null : who, kind);
      if (guard != null) { log(guard); hint(guard); status(guard); tsvSeg("skip_read", r.dir, r.asr, "", "", durMs, srcMs, 0); return; }
      // Снимок и набранная фраза — реплики владельца телефона: их вводит тот, кто держит телефон.
      if (who == null && (kind.equals("фото") || kind.equals("набрано"))) who = Voices.OWNER;
      final long at = System.currentTimeMillis();
      // Слушание: кусок — в голоса разговора. Новый человек — голос без номера; вторая его фраза даёт номер
      // и ему, и первой фразе (Chats.placeFirst). Только в разговоре, где кусок услышан.
      boolean numbered = false;
      if (heardE != null && chats != null && chats.current == chatId) {
        int was = heardV == null ? -1 : heardV.n;
        Voices.Voice hv = chats.heard(heardE, heardV, r.src, at);
        if (hv != null && hv.n > 0) who = String.valueOf(hv.n);
        numbered = hv != null && hv.n > 0 && was <= 0;
        spkTag = (spkTag == null ? "" : spkTag) + (hv == null ? "" : hv.n == 0 ? (was < 0 ? " · голос заведён, номер — со второй фразы" : "")
            : numbered ? " · вторая фраза — " + Voices.label(hv) + ", и первой реплике тоже" : "");
      }
      // Человек назвался — «меня зовут Анна», «meu nome é Ana»: имя у его голоса (вписанное
      // человеком не трогаем). Из исходника: перевод имя искажает.
      if (who != null && chats != null && chats.current == chatId) {
        Voices.Voice v = chats.voices.get(who); String nm = v == null || !v.name.isEmpty() ? null : Memo.intro(r.asr, r.src);
        if (nm != null && chats.nameVoice(v.n, nm, "auto")) { spkTag = (spkTag == null ? "" : spkTag) + " · представился: " + nm; }
      }
      String dir = r.dir, asr = r.asr, mt = r.mt, tag = r.tag + (spkTag == null ? "" : spkTag);
      long t2 = System.nanoTime();
      final boolean here = chats == null || chats.current == chatId;   // разговор не сменился, пока считали
      final Turn turn = new Turn(++turnNo, dir, asr, mt, at);
      if (here) { history.add(turn); if (history.size() > 30) history.remove(0); }
      // Сомнительные слова исходника: где распознаватель сам не уверен. На экране — цветом, в журнале — словами с
      // уверенностью (решение владельца: экран — цветом, журнал — словами).
      final List<WordConf.Word> heardWords = heard == null ? new ArrayList<>() : heard;
      final int[] doubt = WordConf.spans(asr, heardWords, WordConf.DOUBT);
      final String fTgt = r.tgt;                 // направление могло смениться по языку реплики
      final long[] first = {0}; double audioS = 0;
      final boolean cacheable = r.cacheable;
      // Снимок не озвучивается: его читают глазами (решение владельца 28.09).
      final boolean hp = headphonesOut();
      final boolean soon = !voice() && ttsSoon();
      // «Точнее» + выбранный язык (RefineVoice): реплика — сразу уточнителю, голос подождёт его ответ (liveSay). Только
      // если голос и правда сейчас зазвучит: молча ждать нечего, а уточнит потом проход разбора.
      final boolean rv = here && !silent && !kind.equals("фото") && !kind.equals(VOICE_KIND) && voice() && VoiceOut.voice(voiceWhat, fTgt, hp)
          && RefineVoice.waits(refineVoice, mtQuality(), mod(Modules.LLM) && hasLlm(), fTgt) && startLive(turn);
      // Голосовое из мессенджера — тоже: его читают, а вслух оно уже звучало у человека в мессенджере.
      if (silent || !here || kind.equals("фото") || kind.equals(VOICE_KIND) || !voice() && !soon) { first[0] = t2; tag += silent ? " · без озвучки" : !here ? " · разговор сменился, без озвучки" : kind.equals("фото") ? " · снимок, без озвучки" : kind.equals(VOICE_KIND) ? " · голосовое, без озвучки" : " · озвучка выключена"; }
      else if (!VoiceOut.voice(voiceWhat, fTgt, hp)) { first[0] = t2; tag += " · " + VoiceOut.silentWhy(voiceWhat, fTgt, hp); }
      // Пауза до озвучки. Перевод уже готов и уже на экране — ждёт только голос, и ждёт он
      // не таймера, а тишины: пока человек говорит, переводы копятся в очереди и произносятся
      // после того, как он замолчал. Иначе на длинном монологе перевод начинает звучать
      // собеседнику в лицо посреди фразы.
      else if (holdMs > 0 && kind.equals("asr") || soon) {
        sayQ.add(new Object[]{dir, fTgt, mt, cacheable, turn});
        first[0] = t2; tag += soon ? " · озвучка — когда поднимутся голоса" : " · озвучка ждёт паузы";
      }
      else {
        first[0] = 0; String say = mt;
        if (rv) {
          // Текст — на экран сразу (читают раньше, чем слушают), голос — когда ответит уточнитель или выйдет предел
          final Listener le = listener; final String fd = dir, fs = asr, fm = mt;
          if (le != null) main.post(() -> le.onTurn(fd, fs, fm, false));
          long[] lw = {-1}; say = liveSay(turn, mt, lw); tag += liveTag(turn, lw[0]);
          if (!say.equals(mt) && le != null) { final String fr = say; main.post(() -> le.onTurn(fd, fs, fr, true)); }
        }
        audioS = speakTurn(dir, fTgt, say, cacheable && say.equals(mt), first); if (first[0] == 0) first[0] = System.nanoTime();
      }
      if (here) { lastDir = dir; lastSrc = asr; lastDst = mt; lastMaskedSrc = r.maskedSrc; lastMaskedDst = r.maskedMt; lastSlots = r.slots; lastAt = at; lastDoubt = new Doubt(asr, doubt); }
      String line = String.format("#%d %s | %s\n   → %s\n   %s · %s %d · mt %d · tts→звук %d · до звука %d мс%s", turn.n, dir, asr, mt, tag,
          kind, srcMs, (t2 - t1) / 1000000, (first[0] - t2) / 1000000, srcMs + (first[0] - t1) / 1000000,
          durMs > 0 ? String.format(Locale.ROOT, " (аудио %.1f с)", durMs / 1000.0) : "");
      log(line); tsvSeg(kind, dir, asr, mt, tag, durMs, srcMs, (t2 - t1) / 1000000);
      String unsure = doubtLine(heardWords, doubt);
      if (unsure != null) log(unsure);
      if (chats != null) {
        // Живой звук — только португальская речь собеседника (решение владельца 03.10): по нему учат
        // язык, а свою русскую речь человек слышит и так. Имя — до записи в разговор, файл — в фоне после.
        String clip = keepAudio && pcm != null && dir.startsWith("pt") ? Clips.name(chatId, at, chats.audio()) : null;
        JSONObject tj = Chats.turn(dir, asr, mt, who, at);
        if (doubt.length > 0) tj.put("doubt", WordConf.pack(doubt));   // сомнительные слова исходника (Chats, WordConf)
        if (kind.equals(VOICE_KIND)) tj.put("voice", Math.round(durMs / 1000));   // длительность, с — пометка 🎙 (Chats.VOICE)
        if (clip != null) {
          tj.put("audio", clip);
          // Разрезы — только если их столько, сколько стыков предложений в итоговом тексте (правки текста после
          // распознавания знаков конца предложения не трогают, но проверить дешевле, чем ошибиться).
          if (cuts != null && cuts.length > 0 && cuts.length == Cards.split(asr).length - 1) {
            JSONArray ca = new JSONArray(); for (int c : cuts) ca.put(c); tj.put("cuts", ca);
          }
        }
        if (standNow()) tj.put("stand", 1);
        // Всегда по номеру, снятому до распознавания: разговор могли сменить и во время озвучки выше.
        boolean ok = chats.addTurn(chatId, tj);
        cardsSoon(false);
        if (!ok) chats.add(tj);                     // прежний разговор был пуст и удалён при уходе — реплике негде лечь, кроме текущего
        if (clip != null) saveClip(pcm, sr, new File(chats.audio(), clip));
        if (!ok) {
          log("↩ прежний разговор " + chatId + " был пуст и удалён — реплика записана в текущий");
        } else if (chats.current != chatId) {
          log("↩ реплика записана в прежний разговор " + chatId);
          return;                                   // для нового разговора она чужая: ни в историю, ни на экран
        }
        if (chats.rolled) { chats.rolled = false; log("📄 в разговоре набралось " + Chats.KEEP + " реплик — продолжаю в новом"); }
      }
      final String fSrc = asr, fDst = turn.liveOut != null ? turn.liveOut : mt, fDir = dir;
      Listener lt = listener; if (lt != null) main.post(() -> lt.onTurn(fDir, fSrc, fDst, turn.liveOut != null));
      if (turn.live != null) markSaved(turn);
      if (numbered && lt != null) main.post(lt::onHistory);        // первая реплика голоса получила номер
      notify(asr + " → " + mt); scheduleRefine();
      if (whoIn != null && !whoIn.listen) enrollLater(whoIn, r.src, r.asr, chatId, at);
    } catch (Throwable t) { Log.e(TAG, "process", t); log("Ошибка: " + t); tsv("error", dirIn, String.valueOf(t)); }
    finally { busy("live", null, 0, 0); }
  }
  /** Произнести готовый перевод. Вынесено из конвейера, потому что озвучка может ждать паузы
   *  в речи, а перевод ждать не должен. */
  /** Один голос за раз. Очередь озвучки, набранная фраза, снимок и «Улучшить» синтезируют
   *  в разных потоках, а AudioTrack один: без этого замка две озвучки писали в него вперемешку,
   *  и первая же закончившаяся снимала заглушку с микрофона под второй. */
  final Object tts = new Object();
  /** Когда, по оценке, доиграет всё, что уже отдано на вывод (System.currentTimeMillis). */
  volatile long playEndMs = 0;
  /** Заглушка микрофона — до конца звучания плюс 400 мс на хвост и отражения. Раньше конец считался
   *  от момента, когда синтез отдал последний кусок: запись в буфер на 3 с возвращается заранее, и
   *  к оставшимся секундам прибавлялась ещё вся длина фразы — фраза в 6 с глушила микрофон на 9,4 с,
   *  а очередь из нескольких — на десятки секунд (владелец 01.10: «перестаёт записывать диалог»).
   *  Теперь звучание начинается с первого отданного куска, но не раньше, чем доиграет предыдущее. */
  long muteAfter(long firstWriteMs, double audioS) {
    long start = Math.max(firstWriteMs, playEndMs);
    playEndMs = start + (long) (audioS * 1000);
    return playEndMs + 400;
  }

  double speakTurn(String dir, String tgt, String mt, boolean cacheable, long[] first) throws Exception {
    if (!voice()) return 0;                            // модуль «Озвучка» выключен или голосов ещё нет: перевод на экране
    synchronized (tts) {
    if (!voice()) return 0;                            // выключили, пока ждали очередь
    if (!VoiceOut.voice(voiceWhat, tgt, headphonesOut())) return 0;   // наушники подключили или выбор сменился, пока ждали
    if (!eng.hasVoice(tgt)) { noVoice(tgt); return 0; }               // голоса языка нет на телефоне: перевод на экране
    int rate = eng.ttsSampleRate(tgt); phraseBegin(rate);
    // В наушник — значит озвучка не попадает в комнату и микрофон можно не глушить:
    // собеседник продолжает говорить, пока в ухе идёт перевод. Замер протечки: −13…+0,1 дБ,
    // то есть микрофон не слышит наушник вовсе (results/2026-09-13-headphones.md).
    final boolean dup = btDuplex();
    if (!dup) muteUntil = Long.MAX_VALUE;
    double audioS = 0;
    final long[] w0 = {0};                 // когда отдан первый кусок — с него фраза и звучит
    float[] cached = pb.audio(dir, mt);
    final boolean[] held = {false};          // уточнитель стоит, пока синтез готовит первый звук (pauseLlm)
    try {                                  // без finally одно исключение в синтезе делало приложение глухим навсегда
      if (cached != null) { if (first != null && first[0] == 0) first[0] = System.nanoTime(); w0[0] = System.currentTimeMillis(); phraseSounds(tgt); writeOut(cached, cached.length, tgt); audioS = cached.length / (double) rate; }
      else { held[0] = pauseLlm();
        SysTts.Audio ga = eng.speak(tgt, mt, chunk -> { if (held[0]) { held[0] = false; resumeLlm(true); } if (bargeStop) return 0; if (first != null && first[0] == 0) first[0] = System.nanoTime(); if (w0[0] == 0) { w0[0] = System.currentTimeMillis(); phraseSounds(tgt); } writeOut(chunk, chunk.length, tgt); return bargeStop ? 0 : 1; });
        audioS = ga.getSamples().length / (double) rate; if (cacheable && !bargeStop) pb.putAudio(dir, mt, ga.getSamples(), rate); }
    } finally {
      if (held[0]) { held[0] = false; resumeLlm(true); }
      long now = System.currentTimeMillis(), until = muteAfter(w0[0] == 0 ? now : w0[0], audioS);
      boolean cut = phraseEnd();
      if (cut) { playEndMs = now; until = now; }                           // перебили: дорожка уже пуста, микрофон открыт
      else { if (pausedMs > 0) { playEndMs += pausedMs; until += pausedMs; } if (!dup) muteUntil = until; }
      if (audioS >= 3 && until > now) log(String.format(Locale.ROOT, "🔊 %.1f с звука · микрофон глух до %+.1f с от отдачи последнего куска (прежний расчёт: %+.1f с)",
          audioS, (until - now) / 1000.0, audioS + 0.4));
      // Что и когда проговорено по-португальски — для отсева эха: хвост озвучки и отражение от стен
      // доходят до микрофона и после этих 400 мс.
      if ("pt".equals(tgt)) { spokenPt = mt; spokenPtEnd = cut ? now : System.currentTimeMillis() + (long) (audioS * 1000); }
    }
    return audioS;
    }
  }

  /** Очередь отложенной озвучки и поток, который её опустошает. */
  final java.util.concurrent.BlockingQueue<Object[]> sayQ = new java.util.concurrent.LinkedBlockingQueue<>();
  volatile long lastSpeechAt = 0;
  /** Сколько тишины ждать, прежде чем заговорить. Одинаково для обоих языков: длинная фраза
   *  бывает и по-русски, и по-португальски. 0 — говорить сразу, как было раньше. */
  public volatile int holdMs = 1500;
  /** Что озвучивать: VoiceOut.AUTO / RU / PT / BOTH. Куда звучит — решает Android (VoiceOut). */
  public volatile int voiceWhat = VoiceOut.AUTO;
  Thread sayThread;

  void startSay() {
    if (sayThread != null && sayThread.isAlive()) return;
    sayThread = new Thread(() -> {
      while (running) {
        try {
          Object[] it = sayQ.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
          if (it == null) continue;
          while (running && ttsSoon() && !voice()) Thread.sleep(50);   // перевели во время загрузки — голоса вот-вот
          long t0 = System.currentTimeMillis();
          // Ждём тишины, а не таймера: пока человек говорит, ждём дальше. Предел на всякий
          // случай есть — иначе при непрерывном шуме перевод не прозвучит никогда.
          // Удержание — тоже «человек говорит»: нарезка в это время кадров не видит и lastSpeechAt не двигает.
          while (running && (holdMs > 0 && System.currentTimeMillis() - lastSpeechAt < holdMs || recording)
                 && System.currentTimeMillis() - t0 < 20000) Thread.sleep(80);
          long waited = System.currentTimeMillis() - t0;
          // Пока реплика ждала тишины, уточнитель мог её поправить — произносим свежий вариант.
          Turn tn = it.length > 4 ? (Turn) it[4] : null;
          if (tn != null && tn.dropped) continue;   // реплику поправили или удалили, пока она ждала
          String say = tn != null && tn.refined != null ? tn.refined : (String) it[2];
          // Уточнение до озвучки (RefineVoice): пауза в речи уже шла в счёт предела, ждём только остаток
          long[] lw = {-1}; if (tn != null && tn.live != null) say = liveSay(tn, say, lw);
          double sec = speakTurn((String) it[0], (String) it[1], say, (Boolean) it[3] && say.equals(it[2]), null);
          if (waited > 150 || lw[0] >= 0) log(String.format(Locale.ROOT, "🔊 озвучено после паузы %.1f с (%.1f с звука, в очереди ещё %d)%s", waited / 1000.0, sec, sayQ.size(),
              lw[0] < 0 ? "" : liveTag(tn, lw[0])));
        } catch (InterruptedException e) { return; }
        catch (Throwable t) { log("🔊 озвучить не вышло: " + t); }
      }
    }, "say");
    sayThread.start();
  }

  /** Одна строка на сегмент: текст, уровень, фон, SNR — чтобы прогон через воздух считался по числам, а не по логу. */
  void tsvSeg(String kind, String dir, String asr, String mt, String tag, double durMs, long asrMs, long mtMs) {
    if (Telemetry.collect) {
      if (standNow()) tele.stand();          // прогон стенда — не живой разговор: только число, в счётчики не идёт
      else {
        int mic = -1;
        try { AudioDeviceInfo d = capRouted; if (d != null) mic = d.getType(); } catch (Throwable e) { }
        tele.seg(kind, dir, durMs, asrMs, Double.isNaN(segFloorDb) ? segNoiseDb : segFloorDb, segGainDb, segCutPct, mic);
      }
      saveTele();
    }
    tsv(kind, dir, asr, mt, tag, f1(durMs), f1(segDb), f1(segNoiseDb), f1(segDb - segNoiseDb), "" + segAt, "" + asrMs, "" + mtMs, "" + segPos,
        f1(segGainDb), f1(segSpeechDb), f1(segFloorDb), f3(segOverPct), f3(segLimPct), f3(segCutPct));
  }
  static double rms(float[] s, int n) { double a = 0; for (int k = 0; k < n; k++) a += s[k] * (double) s[k]; return Math.sqrt(a / Math.max(1, n)); }
  static double db(double x) { return 20 * Math.log10(Math.max(1e-9, x)); }
  static String f1(double x) { return Double.isNaN(x) ? "" : String.format(Locale.ROOT, "%.1f", x); }
  static String f3(double x) { return Double.isNaN(x) ? "" : String.format(Locale.ROOT, "%.3f", x); }

  /** Роль «говорящего»: гонит эталоны в динамик с нормировкой по громкости и паузами.
   *  Уровень выравнивается здесь, а не в исходных файлах, чтобы корпус остался тем же,
   *  на котором мерили WER по файлу — иначе сравнивать будет не с чем. */
  void playDir(String d, int gap, int rounds, double normDb) {
    File f = new File(d);
    File[] fs = f.isDirectory() ? f.listFiles((x, n) -> n.endsWith(".wav")) : new File[]{f};
    if (fs == null || fs.length == 0) { log("▶ нет файлов в " + d); return; }
    Arrays.sort(fs);
    AudioManager am = getSystemService(AudioManager.class);
    String vol = am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
    log("▶ " + fs.length + " файлов × " + rounds + ", пауза " + gap + " мс, уровень " + f1(normDb) + " dBFS, громкость " + vol);
    tsv("play_begin", d, "" + fs.length, "" + rounds, "" + gap, f1(normDb), vol);
    for (int r = 0; r < rounds && running; r++) for (File x : fs) {
      if (!running) break;
      try {
        WaveReader wr = new WaveReader(x.getAbsolutePath());
        float[] s = wr.getSamples().clone(); int sr = wr.getSampleRate();
        double gain = Math.pow(10, normDb / 20.0) / Math.max(1e-9, rms(s, s.length)), peak = 0;
        for (float v : s) peak = Math.max(peak, Math.abs(v));
        if (peak * gain > 0.99) gain = 0.99 / peak;          // клиппинг искажает сильнее, чем недостаток громкости
        for (int k = 0; k < s.length; k++) s[k] *= gain;
        double sec = s.length / (double) sr;
        // Статический режим, своя дорожка на файл. В потоковом getPlaybackHeadPosition не
        // продвигалась, ожидание падало по таймауту, звук выходил позже — и соседние файлы
        // звучали слитно, с паузой 0,4 с вместо заданных пяти. Снаружи это выглядело как
        // «VAD склеивает фразы»: см. results/2026-09-12-air.md.
        AudioTrack t = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(s.length * 4).setTransferMode(AudioTrack.MODE_STATIC).build();
        t.write(s, 0, s.length, AudioTrack.WRITE_BLOCKING);
        tsv("play", x.getName(), f1(sec * 1000), f1(db(rms(s, s.length))), f1(20 * Math.log10(gain)), "" + sr);
        t.play();
        Thread.sleep((long) (sec * 1000) + 150);
        try { t.stop(); } catch (Throwable e) {}
        t.release();
        Thread.sleep(gap);
      } catch (Throwable e) { log("▶ " + x.getName() + ": " + e); }
    }
    log("■ проигрывание закончено"); tsv("play_end", d);
  }

  void ensureTrack(int rate) { ensureTrack(rate, "pt-left".equals(split) || "pt-right".equals(split) ? 2 : 1); }
  /** Стерео нужно, чтобы развести языки по ушам: один наушник собеседнику, другой владельцу,
   *  и каждый слышит только свой язык. В моно оба слышали бы всё. */
  void ensureTrack(int rate, int ch) {
    if (track != null && trackRate == rate && trackCh == ch) return; if (track != null) { track.stop(); track.release(); }
    int mask = ch == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
    int min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT);
    track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
      .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(mask).build()).setBufferSizeInBytes(Math.max(min, rate * ch * 4 * 3)).setTransferMode(AudioTrack.MODE_STREAM).build();
    startEarly(track, rate);
    track.play(); trackRate = rate; trackCh = ch;
    synchronized (refRing) { trackWritten = 0; refNext = 0; refLast = 0; }
    log("выход: " + outName() + (btDuplex() ? " · дуплекс (микрофон не глушим)" : "")
        + (Build.VERSION.SDK_INT >= 31 ? " · звучит с " + track.getStartThresholdInFrames() + " кадров" : ""));
  }
  String micName() {
    try {
      AudioDeviceInfo d = capRouted;
      if (d == null) return "?";
      switch (d.getType()) {
        case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "встроенный микрофон";
        case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "микрофон наушников (SCO)";
        case AudioDeviceInfo.TYPE_BLE_HEADSET: return "микрофон LE Audio";
        case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "микрофон гарнитуры";
        default: return "тип " + d.getType();
      }
    } catch (Throwable e) { return "?"; }
  }
  /** Мощность кадра на заданной частоте (Гёрцель). Щелчок тонален, шум комнаты широкополосен,
   *  поэтому по общей громкости тон терялся, а по своей частоте виден. */
  static double tone(float[] x, int n, double freq, int rate) {
    double w = 2 * Math.PI * freq / rate, c = 2 * Math.cos(w), s1 = 0, s2 = 0;
    for (int k = 0; k < n; k++) { double s0 = x[k] + c * s1 - s2; s2 = s1; s1 = s0; }
    return Math.sqrt(Math.max(0, s1 * s1 + s2 * s2 - c * s1 * s2)) / n;
  }
  /** Средний уровень входа за окно — им меряется протечка озвучки обратно в микрофон. */
  double probeRms(long ms) {
    long end = System.currentTimeMillis() + ms; double sum = 0; int n = 0;
    while (System.currentTimeMillis() < end) {
      float[] w = null;
      try { w = capQ.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { break; }
      if (w == null) continue;
      double r = rms(w, w.length); sum += r * r; n++;
    }
    return n == 0 ? 0 : Math.sqrt(sum / n);
  }
  /** Дорожка, принудительно направленная в динамик телефона. Нужна для раздельного вывода:
   *  собеседнику португальский вслух, владельцу русский в наушник — одновременно и с одного
   *  телефона. Разведение по ушам TWS не дало (сводят каналы), а это работает через маршрутизацию. */
  void ensureSpk(int rate) {
    if (spkTrack != null && spkRate == rate) return;
    if (spkTrack != null) { spkTrack.stop(); spkTrack.release(); }
    int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
    spkTrack = new AudioTrack.Builder()
        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(Math.max(min, rate * 4 * 3)).setTransferMode(AudioTrack.MODE_STREAM).build();
    for (AudioDeviceInfo d : getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS))
      if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) { spkTrack.setPreferredDevice(d); break; }
    startEarly(spkTrack, rate);
    spkTrack.play(); spkRate = rate;
    AudioDeviceInfo r = spkTrack.getRoutedDevice();
    log("🔉 вторая дорожка в динамик: " + (r == null ? "?" : "тип " + r.getType()) + (r != null && r.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ? " — динамик" : " — НЕ динамик"));
  }

  /** Единственное место, где звук уходит в дорожку: здесь же усиление и раскладка по ушам.
   *  Ограничитель обязателен — без него усиление просто клиппирует речь и делает её хуже,
   *  а не громче. lang определяет ухо: ru — владельцу, pt — собеседнику. */
  void writeOut(float[] mono, int n, String lang) {
    double g = Math.pow(10, outGainDb / 20.0);
    if ("device".equals(split) && "pt".equals(lang)) {          // португальский вслух собеседнику
      ensureSpk(trackRate > 0 ? trackRate : 22050);
      float[] out = new float[n];
      for (int k = 0; k < n; k++) out[k] = clip(mono[k] * g);
      spkTrack.write(out, 0, n, AudioTrack.WRITE_BLOCKING);
      return;
    }
    if (trackCh == 1) {
      float[] out = new float[n];
      for (int k = 0; k < n; k++) out[k] = clip(mono[k] * g);
      // Кусками по ~90 мс: перебивание обрывает запись между ними, а недописанное не звучит вовсе. Каждый кусок —
      // и в кольцо сыгранного: по нему датчик знает, какое эхо ждать.
      for (int o = 0; o < n && !bargeStop; o += 2048) {
        int len = Math.min(2048, n - o);
        refPut(out, o, len);
        synchronized (warmLock) { track.write(out, o, len, AudioTrack.WRITE_BLOCKING); }
      }
      return;
    }
    boolean left = "pt".equals(lang) == "pt-left".equals(split);   // pt-left: pt влево, ru вправо
    if (trackCh == 1) { float[] o = new float[n]; for (int k = 0; k < n; k++) o[k] = clip(mono[k] * g);
      synchronized (warmLock) { track.write(o, 0, n, AudioTrack.WRITE_BLOCKING); } return; }
    float[] out = new float[n * 2];
    for (int k = 0; k < n; k++) { float v = clip(mono[k] * g); out[2 * k + (left ? 0 : 1)] = v; }
    synchronized (warmLock) { track.write(out, 0, n * 2, AudioTrack.WRITE_BLOCKING); }
  }
  static float clip(double v) { return (float) (v > 0.99 ? 0.99 : v < -0.99 ? -0.99 : v); }

  // ---------- Перебивание (BargeIn) ----------
  // Человек заговорил поверх озвучки: датчик видит его по микрофону и по тому, что в тот же миг играло, озвучка
  // встаёт на паузу, на паузе человек виден ясно — озвучка смолкает, а слушание получает звук с полсекунды до
  // подозрения (эхо в нём погашено по полосам). Не подтвердилось — озвучка продолжается с того же места. Только для динамика:
  // в наушник микрофон и так не глушится. Замеры и пороги — results/2026-10-02-barge.md.
  volatile boolean bargeOn = true;
  /** Перебили: синтез и запись в дорожку прекращаются, недоигранное выбрасывается вместе с дорожкой. */
  volatile boolean bargeStop = false;
  /** Фраза отдаётся в дорожку (speakTurn/speakOut); датчику — что началась новая; выход — в динамик. */
  volatile boolean writingSpeech = false, bargeNew = false, bargeForget = false, bargeSpk = false;
  volatile int ttsVol = -1;
  /** Сколько текущая фраза простояла на паузе перебивания, пока ещё писалась: конец звучания позже на столько. */
  volatile long pausedMs = 0;
  /** Кадр дорожки, с которого началась текущая фраза: метки времени раньше него — от прежней фразы. */
  volatile long phraseFrame0 = 0;
  /** Поправка меток времени этого телефона, мс: часть буферов вывода и ввода метки не видят (Redmi — 78 мс).
   *  Находится по самому эху (BargeIn.lag) и хранится; NaN — ещё не найдена, перебивание пока только учится. */
  volatile double bargeOffMs = Double.NaN;
  final BargeIn barge = new BargeIn();
  /** Сыгранное — кольцо отсчётов 16 кГц по номеру кадра дорожки: пишет поток озвучки, читает поток захвата. */
  final float[] refRing = new float[16000 * 8];
  long refNext = 0, trackWritten = 0; float refLast = 0;
  // дальше — только поток захвата
  final float[] micRing = new float[16000 * 8];
  /** Стенд --es bargedump N: на концах следующих N фраз — звук микрофона, сыгранное по меткам времени и сами
   *  метки в files/barge_<k>.*: совмещение проверяется на столе взаимной корреляцией. */
  volatile int bargeDump = 0; int dumpK = 0;
  long lastFr, lastTr, lastFt, lastTt;
  long micEnd = 0, micBase = 0, bargeHop = 0, duckStart = -1, tsAt = 0, duckAtMs = 0, gainSavedAt = 0;
  volatile long phraseAtMs = 0;
  /** Номер отсчёта сыгранного (16 кГц) минус номер кадра записи — по меткам времени, без поправки телефона. */
  double tsD = Double.NaN, tsHold = Double.NaN;
  int bargeVol = -1, warmHops = 0, envN = 0, phHops = 0, phOn = 0;
  boolean wasPlaying = false;
  final double[] envMic = new double[512], envRef = new double[512];
  final ArrayList<Double> offEst = new ArrayList<>();
  final AudioTimestamp bargeRts = new AudioTimestamp(), bargeAts = new AudioTimestamp();
  final ExecutorService bargeExec = Executors.newSingleThreadExecutor();
  // проверка голоса перебившего — только поток захвата
  boolean verifying = false, verifyLast = false; long verifyFrom = 0, verifyAtMs = 0; int verifyStep = 0, verifyVoiced = 0, verifyHops = 0, verifyQuiet = 0;
  java.util.concurrent.Future<float[]> verifyPrint;
  final ArrayList<float[]> verifyAudio = new ArrayList<>();
  /** Подпор до подозрения и затухание эха в комнате после остановки (−20 дБ за ~80 мс по концам фраз). */
  static final int PRE_MS = 500, OPEN_MS = 120;
  static final double[] QUIET = new double[BargeIn.NB];
  static { Arrays.fill(QUIET, 1e-12); }

  /** Порог старта дорожки. По умолчанию поток начинает играть, только когда буфер (3 с) заполнен целиком: фраза
   *  короче молчала до прихода следующей (стенд эха 02.10 — фразы по 2,8 с не звучали все 3 с записи и прозвучали
   *  вместе со следующей). 20 мс — играть сразу. До Android 12 порога нет. */
  static void startEarly(AudioTrack t, int rate) {
    if (Build.VERSION.SDK_INT >= 31) try { t.setStartThresholdInFrames(Math.max(1, rate / 50)); } catch (Throwable e) {}
  }
  /** Начало фразы в дорожку (под замком tts): перебитую прежнюю — выбросить; громкость полная; датчику — новая фраза. */
  void phraseBegin(int rate) {
    // Дорожка могла остаться на паузе перебивания: подозрение пришлось на конец прежней фразы, а новая началась
    // раньше отбоя — датчик сбрасывается на новой фразе, и «продолжить» уже некому. Тогда все следующие фразы
    // писались в стоящую дорожку и не звучали (прогон 02.10). Недоигранный хвост прежней — выбросить вместе с
    // дорожкой: flush на той же дорожке сбрасывал её счёт кадров, а наш (trackWritten) — нет, и совмещение по
    // меткам времени больше не находилось до конца сессии (прогон 02.10: B5/B6 без единого подозрения).
    boolean stale = false; try { stale = track != null && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING; } catch (Throwable e) {}
    if (bargeStop || stale) hush();
    ensureTrack(rate);
    try { track.setVolume(1f); } catch (Throwable e) {}
    synchronized (refRing) { phraseFrame0 = trackWritten; }
    try { ttsVol = getSystemService(AudioManager.class).getStreamVolume(AudioManager.STREAM_MUSIC); } catch (Throwable e) {}
    bargeSpk = trackCh == 1 && !"device".equals(split) && !btDuplex();
    pausedMs = 0; writingSpeech = true; bargeNew = true;
  }
  /** Первый кусок фразы ушёл в дорожку — метка для стенда (test_barge_device.sh). */
  void phraseSounds(String lang) { phraseAtMs = System.currentTimeMillis(); tsv("say_begin", lang); }
  /** Конец фразы (под замком tts, в finally): true — её перебили, дорожка выброшена. */
  boolean phraseEnd() {
    writingSpeech = false;
    if (!bargeStop) return false;
    hush(); return true;
  }
  /** Недоигранное — вместе с дорожкой: у новой счёт кадров с нуля, к нему привязано кольцо сыгранного. Под tts. */
  void hush() {
    AudioTrack t = track; track = null; trackRate = 0;
    if (t != null) try { t.pause(); t.flush(); t.release(); } catch (Throwable e) {}
    bargeStop = false;
  }
  /** Сыгранное — в кольцо 16 кГц по номеру кадра дорожки (линейная интерполяция из частоты синтеза). */
  void refPut(float[] x, int o, int n) {
    if (n <= 0 || trackRate <= 0) return;
    synchronized (refRing) {
      double step = trackRate / 16000.0;
      long w0 = trackWritten;
      while (true) {
        double pos = refNext * step - w0;
        if (pos > n - 1) break;
        if (pos < -1) { refNext = (long) Math.ceil((w0 - 1) / step); continue; }
        int i = (int) Math.floor(pos); double f = pos - i;
        float a = i < 0 ? refLast : x[o + i], b = x[o + Math.min(n - 1, i + 1)];
        refRing[(int) (refNext % refRing.length)] = (float) (a + (b - a) * f);
        refNext++;
      }
      refLast = x[o + n - 1]; trackWritten += n;
    }
  }
  float[] refSlice(long j, int n) {
    float[] y = new float[n];
    synchronized (refRing) {
      for (int k = 0; k < n; k++) { long q = j + k; if (q >= 0 && q < refNext && refNext - q <= refRing.length) y[k] = refRing[(int) (q % refRing.length)]; }
    }
    return y;
  }
  float[] micSlice(long j, int n) {
    float[] y = new float[n];
    for (int k = 0; k < n; k++) { long q = j + k; if (q >= 0 && q < micEnd && micEnd - q <= micRing.length) y[k] = micRing[(int) (q % micRing.length)]; }
    return y;
  }

  /** Каждый кадр слушания, заглушённый тоже (поток захвата). true — кадр уже отдан нарезке вместе с подпором. */
  boolean bargeFrame(AudioRecord rec, float[] win, int n) {
    // Кольцо идёт только по кадрам слушания, запись — по всем (удержание FALAR, чтение вслух, новая запись с нуля):
    // номер кадра записи = номер в кольце − micBase, пересчитывается на каждом кадре.
    micBase = micEnd - (samplesRead - n);
    for (int k = 0; k < n; k++) micRing[(int) ((micEnd + k) % micRing.length)] = win[k];
    micEnd += n;
    long nowMs = System.currentTimeMillis();
    if (bargeForget) { bargeForget = false; Arrays.fill(barge.g, 0); Arrays.fill(barge.att, BargeIn.ATT0); warmHops = 0; offEst.clear(); envN = 0; }
    if (bargeNew) {
      bargeNew = false; barge.reset(); duckStart = -1; envN = 0; tsD = Double.NaN; tsHold = Double.NaN; tsAt = 0; verifying = false;
      if (ttsVol != bargeVol) loadGain(ttsVol); else if (nowMs - gainSavedAt > 30000) saveGain();
    }
    AudioTrack tr = track;
    boolean noVoices = voicesOn() && chats.voices.isEmpty();
    // Громкость 0 — озвучки в комнате нет, эха тоже: ни учиться, ни перебивать нечему (02.10 так прошёл целый прогон).
    boolean playing = bargeSpk && ttsVol != 0 && tr != null && (writingSpeech || nowMs < playEndMs + 300);
    // метки времени — раз в 50 мс, пока дорожка играет: «кадр N снят / прозвучал в момент T»
    if (playing && System.nanoTime() - tsAt > 50_000_000L) {
      tsAt = System.nanoTime();
      try {
        // Метка дорожки — только свежая и уже этой фразы: между фразами дорожка стоит, и Android отдаёт последнюю
        // метку прежней — с ней начало новой фразы сопоставлялось с давно доигравшим звуком (прогон 02.10: ложные
        // остановки на первых долях секунды фразы).
        if (rec.getTimestamp(bargeRts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && tr.getTimestamp(bargeAts)
            && bargeAts.framePosition > phraseFrame0 && System.nanoTime() - bargeAts.nanoTime < 150_000_000L && trackRate > 0)
        { tsD = bargeAts.framePosition * 16000.0 / trackRate - bargeRts.framePosition + (bargeRts.nanoTime - bargeAts.nanoTime) * 16e-6;
          lastFr = bargeRts.framePosition; lastTr = bargeRts.nanoTime; lastFt = bargeAts.framePosition; lastTt = bargeAts.nanoTime; }
      } catch (Throwable e) {}
    }
    // Пока перебивание учится — по строке на фразу: сколько её звука датчик видел и как идёт сверка. Без этого
    // «не готово» неотличимо от «не видит эха» (первый прогон на телефоне 02.10).
    if (wasPlaying && !playing && (Double.isNaN(bargeOffMs) || warmHops < BargeIn.WARM))
      log(String.format(Locale.ROOT, "🗣 перебивание учится: фраза — шагов %d, с метками времени %d · сверка %s · эхо выучено %d из %d",
          phHops, phOn, Double.isNaN(bargeOffMs) ? "ещё нет (оценок " + offEst.size() + ")" : String.format(Locale.ROOT, "%.0f мс", bargeOffMs), warmHops, BargeIn.WARM));
    if (wasPlaying && !playing && bargeDump > 0) { bargeDump--; dumpBarge(); }
    if (!wasPlaying && playing) { phHops = 0; phOn = 0; }
    wasPlaying = playing;
    boolean taken = false;
    while (bargeHop + BargeIn.N <= micEnd) {
      long h = bargeHop; bargeHop += BargeIn.HOP;
      if (micEnd - h > micRing.length - 2048) continue;                 // отстали — не бывает, но кольцо конечно
      double[] m = BargeIn.power(micSlice(h, BargeIn.N), 0);
      if (verifying) { taken |= verifyHop(h, m, tr, nowMs); continue; }
      boolean on = playing && !Double.isNaN(tsD);
      // Фраза доиграла по-настоящему — последний отданный отсчёт прозвучал и отзвучал (250 мс): дальше датчику ждать
      // нечего. Конец по расчёту (playEndMs) приходит раньше настоящего, и в зазоре тишина после фразы сходила за
      // человека (прогон 02.10, громкость 10).
      if (on && !writingSpeech) { long last; synchronized (refRing) { last = refNext; }
        if (Math.round(h - micBase + tsD - (Double.isNaN(bargeOffMs) ? 0 : bargeOffMs) * 16) > last + 4000) on = false; }
      if (playing) { phHops++; if (on) phOn++; }
      if (!on && !"ducked".equals(barge.state)) {
        if (!playing) barge.learn(m, QUIET);                            // между фразами — только фон
        continue;                                                       // звучит, но меток ещё нет — эхо не фон, пропуск
      }
      double off = Double.isNaN(bargeOffMs) ? 0 : bargeOffMs;
      long j = on ? Math.round(h - micBase + tsD - off * 16) : 0;
      double[] r = on ? BargeIn.power(refSlice(j + BargeIn.HOP, BargeIn.N), 0) : QUIET;
      if (on && envN < envMic.length && "listen".equals(barge.state)) {   // сверка времени по огибающим эха
        double[] rc = BargeIn.power(refSlice(Math.round(h - micBase + tsD), BargeIn.N), 0); double sm = 0, sr = 0;
        for (int b = 0; b < BargeIn.NB; b++) { sm += m[b]; sr += rc[b]; }
        envMic[envN] = sm; envRef[envN] = sr; if (++envN == envMic.length) calibrate();
      }
      if (Double.isNaN(bargeOffMs)) continue;                           // время динамика ещё не сверено
      if (warmHops < BargeIn.WARM) {
        if (barge.learn(m, r) && ++warmHops == BargeIn.WARM) { saveGain(); log("🗣 перебивание готово: эхо при громкости " + bargeVol + " выучено"); }
        continue;
      }
      // Голоса разговора включены, а в разговоре их ещё нет: «своих» нет — перебивать некому (слушание такую речь
      // и не переводит, ждёт фразы кнопкой). Только учимся, без пауз.
      if (noVoices) { barge.learn(m, r); continue; }
      int a = barge.frame(m, r, true);
      if (a == BargeIn.HOLD) {
        // Пауза, а не тише: приглушение на 20–40 дБ в цифре гасило эхо у микрофона лишь на 5–11 дБ (громкость 15).
        // Недоигранное ждёт в дорожке и продолжится с того же места — не подтвердится, слушатель ничего не потеряет.
        duckStart = h; duckAtMs = nowMs;
        try { tr.pause(); } catch (Throwable e) {}
        // На паузе метки дорожки стоят, а после неё Android ещё какое-то время отдаёт прежние: совмещение с ними
        // уезжает на длину паузы, и датчик тут же снова «видел человека» (прогон 02.10: 29 пауз на 6 фраз).
        // Сбрасываем и ждём метку, где дорожка уже ушла дальше этого кадра.
        tsHold = tsD; tsD = Double.NaN; phraseFrame0 = Math.max(phraseFrame0, lastFt);
        log(String.format(Locale.ROOT, "🗣 похоже, перебивают (%d полос из %d, %.1f с от начала фразы%s) — озвучка на паузе",
            Math.round(barge.score * BargeIn.NB), BargeIn.NB, (nowMs - phraseAtMs) / 1000.0,
            writingSpeech ? ", синтез ещё идёт" : playEndMs > nowMs ? String.format(Locale.ROOT, ", до конца звучания %.1f с", (playEndMs - nowMs) / 1000.0) : ", фраза уже доиграла"));
        tsv("barge", "hold", "" + (nowMs - phraseAtMs), f3(barge.score));
      } else if (a == BargeIn.RESUME) {
        try { if (tr != null) tr.play(); } catch (Throwable e) {}
        long d = nowMs - duckAtMs;
        // фраза звучит дольше на паузу: заглушка микрофона и конец звучания — тоже
        if (writingSpeech) pausedMs += d; else { playEndMs += d; if (muteUntil != Long.MAX_VALUE && muteUntil > nowMs - d) muteUntil += d; }
        double am = 0; for (double v : barge.att) am += v / BargeIn.NB;
        log(String.format(Locale.ROOT, "🗣 не подтвердилось — озвучка продолжается (пауза %d мс; эха на паузе остаётся %.0f дБ; лучший шаг: полос %d из %d, над фоном %.0f дБ, к эху %.0f дБ)%s",
            d, am, Math.round(barge.bestShare * BargeIn.NB), BargeIn.NB, barge.bestSnr, barge.bestRel,
            "quiet".equals(barge.state) ? "; пауз впустую " + barge.resumes + " — до конца фразы не перебиваю" : ""));
        tsv("barge", "resume", "" + (nowMs - phraseAtMs), "" + d, f1(am)); saveGain();
      } else if (a == BargeIn.STOP) {
        // Человек на паузе есть. Голоса разговора включены — сначала чей он: чужой (в людном месте) озвучку не
        // обрывает, она продолжится с того же места (владелец 02.10: «чтобы чужие голоса не глушили озвучку»).
        if (voicesOn()) {
          verifying = true; verifyFrom = duckStart + BargeIn.N + BargeIn.STOP_MS * 16L; verifyStep = 1; verifyPrint = null;
          verifyAudio.clear(); verifyVoiced = 0; verifyHops = 0; verifyQuiet = 0; verifyAtMs = nowMs;
          log("🗣 на паузе человек — сверяю голос с голосами разговора");
        } else taken = bargeCut(tr, nowMs, off, null);
        continue;
      }
    }
    if (!playing && envN >= 120) calibrate();                            // фраза кончилась — сверить по тому, что набрали
    return taken;
  }
  /** Перебили: озвучка смолкает (недоигранное — вон), слушание получает звук с подпора до текущего кадра. */
  boolean bargeCut(AudioTrack tr, long nowMs, double off, String who) {
    bargeStop = true;
    // недоигранное — выбросить сразу: поток озвучки может ждать места в дорожке на паузе, flush его отпускает
    try { if (tr != null) { tr.pause(); tr.flush(); } } catch (Throwable e) {}
    // подпор: от PRE_MS до подозрения; пока пауза ещё не слышна (+ OPEN_MS на затухание) — с погашенным эхом
    long from = Math.max(micEnd - micRing.length + 2048, duckStart + BargeIn.N - PRE_MS * 16L);
    int len = (int) (micEnd - from), upto = (int) (duckStart + BargeIn.N + (BargeIn.STOP_MS + OPEN_MS) * 16L - from);
    // сыгранное для гашения — по совмещению до паузы (на паузе оно сброшено); нет его — подпор без гашения
    double tsG = Double.isNaN(tsD) ? tsHold : tsD;
    float[] x = micSlice(from, len), y = Double.isNaN(tsG) ? x : BargeIn.gate(x, refSlice(Math.round(from - micBase + tsG - off * 16), len), barge.g, upto);
    for (int o = 0; o < len; o += 512) if (!capOffer(Arrays.copyOfRange(y, o, Math.min(len, o + 512)))) framesDropped++;
    muteUntil = nowMs; playEndMs = nowMs; spokenPtEnd = Math.min(spokenPtEnd, nowMs);
    bargeExec.submit(() -> { synchronized (tts) { if (bargeStop && !writingSpeech) hush(); } });
    log(String.format(Locale.ROOT, "🗣 перебил%s — озвучка смолкла: человек замечен через %.1f с от начала фразы, подтверждён за %d мс · голос %.0f дБ · слушанию отдано %.1f с",
        who == null ? "и" : " " + who, (duckAtMs - phraseAtMs) / 1000.0, nowMs - duckAtMs, barge.lev, len / 16000.0));
    tsv("barge", "stop", "" + (duckAtMs - phraseAtMs), "" + (nowMs - duckAtMs), f1(barge.lev), f3(len / 16000.0), who == null ? "" : who);
    return true;
  }
  /** Чей голос перебил: звук после того, как пауза дошла до микрофона (эха в нём нет), только кадры громче
   *  фона; отпечаток — на фоне, как у слушания. Свой — озвучка смолкает; чужой, или речи так и не набралось, —
   *  продолжается с того же места, и до конца фразы датчик больше не решает. Человек замолчал (BargeIn.QUIET_S
   *  без речи) — решается по тому, что есть: озвучка не стоит на паузе зря до VERIFY_MAX_S. */
  boolean verifyHop(long h, double[] m, AudioTrack tr, long nowMs) {
    if (h + BargeIn.N <= verifyFrom) return false;
    verifyHops++;
    double ms = 0, ns = 0; for (int b = 0; b < BargeIn.NB; b++) { ms += m[b]; ns += barge.noise == null ? 0 : barge.noise[b]; }
    if (ms > 4 * ns) { verifyAudio.add(micSlice(h + BargeIn.N - BargeIn.HOP, BargeIn.HOP)); verifyVoiced++; verifyQuiet = 0; } else verifyQuiet++;
    double voiced = verifyVoiced * BargeIn.HOP / 16000.0, total = verifyHops * BargeIn.HOP / 16000.0;
    boolean done = total >= BargeIn.VERIFY_MAX_S || verifyQuiet * BargeIn.HOP >= BargeIn.QUIET_S * 16000;
    if (verifyPrint == null) {
      boolean enough = voiced >= BargeIn.VERIFY_S[verifyStep - 1];
      if (!enough && !done) return false;
      if (voiced < Speaker.MIN_SECONDS) { resumeAfterVerify(tr, nowMs, String.format(Locale.ROOT, "речи на паузе мало (%.1f с)", voiced), Float.NaN, Float.NaN); return false; }
      verifyLast = done || verifyStep == BargeIn.VERIFY_S.length;
      float[] x = new float[verifyAudio.size() * BargeIn.HOP]; int o = 0;
      for (float[] c : verifyAudio) { System.arraycopy(c, 0, x, o, c.length); o += c.length; }
      final Speaker sp = spk;
      verifyPrint = spkExec.submit(() -> sp.embed(x, 16000));
      if (bargeDump > 0) try {                                          // стенд: звук сверки — на стол (tools/voiceprint_ref.py)
        int k = ++dumpK; long from = verifyFrom;
        new DenoisedAudio(x, 16000).save(new File(getExternalFilesDir(null), "barge_" + k + "_verify.wav").getAbsolutePath());
        new DenoisedAudio(micSlice(from, (int) Math.min(micEnd - from, 16000 * 6)), 16000).save(new File(getExternalFilesDir(null), "barge_" + k + "_pause.wav").getAbsolutePath());
        log("🗣 стенд: звук сверки записан — barge_" + k + "_verify.wav (" + String.format(Locale.ROOT, "%.1f с речи", x.length / 16000.0) + ")");
      } catch (Throwable e) { log("🗣 стенд: звук сверки не записался — " + e); }
      return false;
    }
    if (!verifyPrint.isDone()) return false;
    float[] e = null; try { e = verifyPrint.get(); } catch (Exception ignore) {}
    verifyPrint = null;
    Voices.Match mt = chats.voices.best(e, true);
    int w = BargeIn.whose(e != null && mt.hit(), mt.score, mt.thr, verifyLast || total >= BargeIn.VERIFY_MAX_S);
    if (w > 0) {
      verifying = false;
      return bargeCut(tr, nowMs, Double.isNaN(bargeOffMs) ? 0 : bargeOffMs, String.format(Locale.ROOT, "«%s» (%.2f, нужно %.2f)", Voices.label(mt.v), mt.score, mt.thr));
    }
    if (w < 0) { resumeAfterVerify(tr, nowMs, e == null ? "отпечаток не посчитался" : String.format(Locale.ROOT, "чужой голос: ближе всех «%s» — %.2f, нужно %.2f", Voices.label(mt.v), mt.score, mt.thr), mt.score, mt.thr); return false; }
    // неясно — дослушать ещё; в журнал — с чем ушли на следующую ступень (разбор прогонов стенда)
    log(String.format(Locale.ROOT, "🗣 голос на паузе: ближе всех «%s» — %.2f, нужно %.2f (речи %.1f с) — дослушиваю",
        Voices.label(mt.v), mt.score, mt.thr, BargeIn.VERIFY_S[verifyStep - 1]));
    verifyStep++;
    return false;
  }
  void resumeAfterVerify(AudioTrack tr, long nowMs, String why, float score, float thr) {
    verifying = false;
    try { if (tr != null) tr.play(); } catch (Throwable e) {}
    long d = nowMs - duckAtMs;
    if (writingSpeech) pausedMs += d; else { playEndMs += d; if (muteUntil != Long.MAX_VALUE && muteUntil > nowMs - d) muteUntil += d; }
    log(String.format(Locale.ROOT, "🗣 %s — озвучка продолжается (пауза %.1f с); до конца фразы не перебиваю", why, d / 1000.0));
    tsv("barge", "stranger", "" + (duckAtMs - phraseAtMs), "" + d, Float.isNaN(score) ? "" : f3(score), Float.isNaN(thr) ? "" : f3(thr));
  }
  void dumpBarge() {
    int len = 16000 * 7; long from = micEnd - len; int k = ++dumpK;
    File dir = getExternalFilesDir(null);
    try {
      new DenoisedAudio(micSlice(from, len), 16000).save(new File(dir, "barge_" + k + "_mic.wav").getAbsolutePath());
      long rj = Double.isNaN(tsD) ? 0 : Math.round(from - micBase + tsD);
      new DenoisedAudio(refSlice(rj, len), 16000).save(new File(dir, "barge_" + k + "_ref.wav").getAbsolutePath());
      long rawFrom; synchronized (refRing) { rawFrom = Math.max(0, refNext - len); }
      new DenoisedAudio(refSlice(rawFrom, len), 16000).save(new File(dir, "barge_" + k + "_raw.wav").getAbsolutePath());
      JSONObject o = new JSONObject().put("mic_from", from).put("mic_end", micEnd).put("mic_base", micBase).put("samples_read", samplesRead)
          .put("ts_d", Double.isNaN(tsD) ? JSONObject.NULL : tsD).put("volume", ttsVol).put("ref_from", rj).put("raw_from", rawFrom).put("ref_next", refNext).put("track_written", trackWritten)
          .put("track_rate", trackRate).put("fr", lastFr).put("tr", lastTr).put("ft", lastFt).put("tt", lastTt).put("off_ms", Double.isNaN(bargeOffMs) ? JSONObject.NULL : bargeOffMs)
          .put("now_ns", System.nanoTime()).put("play_end_ms", playEndMs).put("now_ms", System.currentTimeMillis());
      java.nio.file.Files.write(new File(dir, "barge_" + k + ".json").toPath(), o.toString(1).getBytes("UTF-8"));
      log("🗣 стенд: совмещение записано — barge_" + k + ".*");
    } catch (Throwable e) { log("🗣 стенд: записать не вышло — " + e); }
  }
  /** Поправка меток времени — по огибающим эха одной фразы; принимается, когда две-три фразы сошлись. */
  void calibrate() {
    int n = envN; envN = 0;
    double[] l = BargeIn.lag(envMic, envRef, n, 24);
    if (Double.isNaN(bargeOffMs)) log(String.format(Locale.ROOT, "🗣 сверка времени по эху: сдвиг %.0f мс, сходство %.2f (шагов %d)%s",
        l[0] * BargeIn.HOP / 16.0, l[1], n, Double.isNaN(l[0]) || l[1] < 0.5 ? " — мало, не беру" : ""));
    if (Double.isNaN(l[0]) || l[1] < 0.5) return;
    offEst.add(l[0] * BargeIn.HOP / 16.0);
    while (offEst.size() > 7) offEst.remove(0);
    ArrayList<Double> c = new ArrayList<>(offEst); Collections.sort(c);
    double med = c.get(c.size() / 2);
    // Сошлись — не меньше двух оценок в ±10 мс от медианы: одна случайная (фраза с паузами, шум) не держит сверку.
    int near = 0; for (double v : c) if (Math.abs(v - med) <= 10) near++;
    boolean first = Double.isNaN(bargeOffMs);
    if (first ? near >= 2 : near >= 2 && Math.abs(med - bargeOffMs) > 5) {
      bargeOffMs = med;
      getSharedPreferences("at", MODE_PRIVATE).edit().putFloat("barge_off", (float) med).apply();
      log(String.format(Locale.ROOT, "🗣 перебивание: время динамика сверено по эху — поправка %.0f мс (сходство %.2f, фраз %d)", med, l[1], c.size()));
    }
  }
  /** Усиление тракта «динамик → микрофон» хранится по громкости: своё у каждой ступени. */
  void loadGain(int vol) {
    if (bargeVol >= 0) saveGain();
    bargeVol = vol;
    android.content.SharedPreferences pr = getSharedPreferences("at", MODE_PRIVATE);
    String gs = pr.getString("barge_g_" + vol, null);
    Arrays.fill(barge.att, BargeIn.ATT0);                               // остаток эха на паузе — не учится (был выучен в прежних сборках)
    if (gs == null) { warmHops = 0; return; }                          // учиться заново — от выученного для прежней громкости
    String[] p = gs.split(",");
    for (int b = 0; b < BargeIn.NB && b < p.length; b++) try { barge.g[b] = Double.parseDouble(p[b]); } catch (NumberFormatException e) {}
    warmHops = pr.getInt("barge_warm_" + vol, 0);
  }
  void saveGain() {
    if (bargeVol < 0) return;
    gainSavedAt = System.currentTimeMillis();
    StringBuilder b = new StringBuilder();
    for (double v : barge.g) b.append(b.length() > 0 ? "," : "").append(String.format(Locale.ROOT, "%.3f", v));
    getSharedPreferences("at", MODE_PRIVATE).edit().putString("barge_g_" + bargeVol, b.toString()).remove("barge_att_" + bargeVol)
        .putInt("barge_warm_" + bargeVol, warmHops).apply();
  }

  /** Имя устройства вывода. Наушник против динамика решает, можно ли слушать во время озвучки. */
  String outName() {
    try {
      AudioDeviceInfo d = track == null ? null : track.getRoutedDevice();
      if (d == null) return "?";
      switch (d.getType()) {
        case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "Bluetooth A2DP";
        case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "Bluetooth SCO (гарнитура)";
        case AudioDeviceInfo.TYPE_BLE_HEADSET: return "LE Audio";
        case AudioDeviceInfo.TYPE_WIRED_HEADSET: case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "проводной наушник";
        case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "динамик";
        default: return "тип " + d.getType();
      }
    } catch (Throwable e) { return "?"; }
  }
  /** Вывод в наушник — значит собственная озвучка не попадает в комнату и глушить микрофон незачем. */
  boolean btDuplex() {
    if (!duplex) return false;
    try {
      AudioDeviceInfo d = track == null ? null : track.getRoutedDevice();
      if (d == null) return false;
      int t = d.getType();
      return t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLE_HEADSET
          || t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES;
    } catch (Throwable e) { return false; }
  }
  /** Задержка тракта вывода: от записи первого отсчёта до момента, когда он прозвучал.
   *  Считаем по метке предъявления самой дорожки — «кадр N прозвучал в момент T», значит
   *  кадр 0 прозвучал в T − N/частота. Это и есть задержка, включая передачу по Bluetooth;
   *  наполнение буфера сюда не входит (мерить по остатку буфера — мерить скорость синтеза). */
  long outLatencyMs(long headWriteNanos) {
    try {
      android.media.AudioTimestamp ts = new android.media.AudioTimestamp();
      if (track == null || !track.getTimestamp(ts) || ts.framePosition <= 0) return -1;
      long frameZeroAt = ts.nanoTime - ts.framePosition * 1000000000L / Math.max(1, trackRate);
      return (frameZeroAt - headWriteNanos) / 1000000;
    } catch (Throwable e) { return -1; }
  }
  /** Последняя строка состояния — для экрана, подключившегося позже: пересозданный экран (тема системы,
   *  возврат после камеры) иначе показывал «Запуск сервиса…» при работающей службе (test_ui_device.sh U9). */
  volatile String lastStatus;
  /** Язык надписей сменился: уведомление — на новом языке сразу, остальное — со следующей подсказки. */
  void uiLangChanged() { if (lastNotif != null) notify(lastNotif); }
  void status(String s) { lastStatus = s; Listener l = listener; if (l != null) main.post(() -> l.onStatus(s)); }
  final java.util.concurrent.ExecutorService fileLog = java.util.concurrent.Executors.newSingleThreadExecutor();
  final java.text.SimpleDateFormat stamp = new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT);
  void log(String s) {
    Log.i(TAG, s.replace('\n', ' '));
    final String line = stamp.format(new java.util.Date()) + " " + s.replace('\n', ' ') + "\n";
    fileLog.submit(() -> { try (java.io.FileWriter w = new java.io.FileWriter(new File(getExternalFilesDir(null), "at.log"), true)) { w.write(line); } catch (Exception e) {} });
    Listener l = listener; if (l != null) main.post(() -> l.onLog(s));
  }
  /** Машинный журнал для стенда: разбирать человеческий лог регулярками — способ намерить чушь. */
  void tsv(String kind, String... cols) {
    StringBuilder b = new StringBuilder().append(System.currentTimeMillis()).append('\t').append(kind);
    for (String c : cols) b.append('\t').append(c == null ? "" : c.replace('\t', ' ').replace('\n', ' '));
    final String line = b.append('\n').toString();
    fileLog.submit(() -> { try (java.io.FileWriter w = new java.io.FileWriter(new File(getExternalFilesDir(null), "at.tsv"), true)) { w.write(line); } catch (Exception e) {} });
  }
  /** Сердцебиение: без него «замолчал в 18:41» неотличимо от «никто не говорил». */
  void heartbeat() {
    new Thread(() -> {
      int min = 0;
      while (running) {
        try { Thread.sleep(60000); } catch (InterruptedException e) { return; }
        if (!vadMode) { min = 0; continue; }
        long cpu = 0;
        try { String[] f = new String(java.nio.file.Files.readAllBytes(new File("/proc/self/stat").toPath()), "UTF-8").split(" ");
          cpu = (Long.parseLong(f[13]) + Long.parseLong(f[14])) / 100; } catch (Exception e) {}
        int th = -1;
        try { th = getSystemService(PowerManager.class).getCurrentThermalStatus(); } catch (Throwable e) {}
        boolean muted = System.currentTimeMillis() < muteUntil;
        // Потеря звука: сколько секунд микрофон должен был отдать по часам и сколько отдал.
        // Без этой строки четверть потерянной речи выглядела как «плохо распознаёт».
        double wall = (System.currentTimeMillis() - captureStart) / 1000.0, got = samplesRead / 16000.0;
        String loss = captureStart == 0 || wall <= 0 ? "" : String.format(Locale.ROOT, " · звук %.1f%% (очередь %d, выброшено %d)",
            100 * got / wall, capQ.size(), framesDropped);
        log("♥ минута " + (++min) + " · тепловой " + th + " · CPU " + cpu + " с · " + (muted ? "заглушён" : "слушаю")
            + loss + (micSilenced ? " · МИКРОФОН ЗАГЛУШЕН СИСТЕМОЙ" : ""));
      }
    }, "heartbeat").start();
  }
  volatile boolean micSilenced = false;
  /** Приложение смахнули из недавних — человек его закрыл. Переводчик, который после этого
   *  продолжает слушать комнату и держать три гигабайта, ведёт себя не так, как от него ждут. */
  @Override public void onTaskRemoved(Intent rootIntent) {
    log("✖ приложение закрыто — останавливаюсь и отдаю память");
    exitAfterStop = true;
    stopSelf();
    super.onTaskRemoved(rootIntent);
  }
  /** Система просит памяти. Уточнитель — самое крупное и необязательное: 1,1 ГБ отдельным
   *  процессом. Выгружаем его; включённый контекст поднимет его снова при следующем разборе. */
  @Override public void onTrimMemory(int level) {
    super.onTrimMemory(level);
    // Каждый сигнал — в машинный журнал: если приложение потом «упадёт втихую», там будет видно,
    // что система к этому вела. На Redmi сигнал «памяти мало» пришёл в ту же секунду, как
    // поднялся уточнитель: приложение вместе с ним занимает около четырёх гигабайт.
    tsv("trim", "" + level);
    // Выгружаем, когда давление держится или мы в фоне (Pressure): критический сигнал сразу после
    // подъёма уточнителя вызывает сам подъём, и выгрузка на нём означала, что уточнитель в
    // разговоре не работал вовсе. «Памяти маловато» и UI_HIDDEN — не повод.
    long now = android.os.SystemClock.elapsedRealtime();
    boolean go = Pressure.unload(level, now, llm != null ? llmLoadedAt : 0, lastCritical);
    if (level == TRIM_MEMORY_RUNNING_CRITICAL) {
      if (llm != null && !go) log("🧠 памяти критически мало (уровень 15) — " + (now - llmLoadedAt < Pressure.GRACE_MS
          ? "пик после подъёма уточнителя, пережидаю" : "пережидаю: выгружу, если повторится в ближайшие " + Pressure.REPEAT_MS / 1000 + " с"));
      lastCritical = now;
    }
    if (go) unloadLlm("памяти критически мало (уровень " + level + (level >= TRIM_MEMORY_BACKGROUND ? ", приложение в фоне" : ", давление держится") + "), подниму при следующем разборе");
  }
  /** Когда поднят уточнитель и когда был прошлый критический сигнал — монотонное время, мс. */
  volatile long llmLoadedAt = 0, lastCritical = 0;
  @Override public void onDestroy() {
    running = false; capturing = false; main.removeCallbacks(idleStop);
    saveTele();
    if (store != null) store.cancel();
    if (spkTrack != null) spkTrack.release();
    worker.shutdownNow(); early.shutdownNow(); llmWorker.shutdownNow(); cloudWorker.shutdownNow(); learnIo.shutdownNow();
    clipIo.shutdown();   // не shutdownNow: звук реплик, уже стоящий в очереди, дописывается (миллисекунды на кусочек)
    // Модели освобождаем после того, как рабочие потоки вышли: иначе распознавание или перевод слов,
    // идущие в эту секунду, обратятся к уже освобождённой нативной памяти. Нарезка трогает VAD и шумодав
    // на каждом кадре, early распознаёт — их тоже ждём («Стоп» во время слушания падал в нативном коде).
    try { worker.awaitTermination(3, TimeUnit.SECONDS); early.awaitTermination(2, TimeUnit.SECONDS); learnIo.awaitTermination(3, TimeUnit.SECONDS); clipIo.awaitTermination(2, TimeUnit.SECONDS); }
    catch (InterruptedException ignore) {}
    for (Thread t : new Thread[]{vadThread, capThread}) if (t != null) try { t.join(1500); } catch (InterruptedException ignore) {}
    if (llm != null) llm.stop();
    for (int pid : Llm.strays()) android.os.Process.killProcess(pid);
    if (eng != null) eng.release();
    if (spk != null) spk.release();
    if (wl != null && wl.isHeld()) wl.release();
    if (track != null) track.release();
    fileLog.shutdown();   // не shutdownNow: последние строки журнала («останавливаюсь…») должны успеть записаться
    try { fileLog.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignore) {}
    super.onDestroy();
    if (exitAfterStop) android.os.Process.killProcess(android.os.Process.myPid());
  }
}
