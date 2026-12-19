package dev.agenttranslator;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.*;
import android.text.method.ScrollingMovementMethod;
import android.view.*;
import android.widget.*;

/** Экраны под общей шапкой. «Разговор» — то, что видит собеседник: португальская сторона крупно,
 *  русская мелко. Крупный португальский здесь не украшение, а замена озвучке: при подключённых
 *  наушниках вывести португальскую реплику в динамик нельзя ни одним штатным способом
 *  (results/2026-09-13-headphones.md), поэтому собеседник её читает. «Слова» и «Настройки» — из
 *  панели ☰ (решение владельца 01.10). Макеты — design/mockups/index.html. */
public class MainActivity extends Activity implements TranslatorService.Listener {
  TextView status, logView, smallRu, hint, keyState;
  /** Крупный текст словами: под каждым словом транскрипция для чтения вслух. */
  FlowLayout bigBox; String bigText = "—", bigDir = "pt2ru", hintBase = ""; boolean bigRefined = false, cribShown = false, cribManual = false;
  /** Сомнительные слова крупного текста (WordConf) и текст, к которому они относятся: перерисовка того же текста
   *  (подсказка, размер шрифта) их сохраняет, другой текст — нет. */
  int[] bigDoubt = new int[0]; String bigDoubtFor = "";
  /** Настройки: строки и сегменты (Rows), переключатели. */
  Rows rows; Rows.Seg segRefine, segCloudEvery, segPrefer, segMtPrefer, segReadGuard, segMicSrc, segVoiceWhat, segRefineVoice; Switch tTranslitOther;
  /** «Уточнять до озвучки» — видно при «Точнее» и включённом уточнителе (внутри llmBox). */
  LinearLayout rvBox;
  ListView histList;
  Button bPin, bWord, bBetter, bClear, bKey; View bModels;
  /** «Переспросить» (RepeatAsk, экспериментально): видна под репликой собеседника с сомнительными словами. */
  Button bAgain;
  TextView logLast;
  MicButton bMic;
  /** «Слушать» в доке: половинки PT и RU, кольцо «как слышно». Состояние держат tListenPt/tListenRu. */
  ListenButton bListen;
  static final String LISTEN_HINT = L.k("Обе вместе — направление по языку каждой реплики. Микрофон открыт, только пока включено.");
  final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
  boolean meterOn = false, resumed = false;
  EditText keyIn; SeekBar sMic, sHold; TextView micLbl, holdLbl, micVal; Switch cMicAuto;
  Switch cKeepAudio; TextView audioLbl; int audioReq = 0;
  Switch swTele;                                       // статистика разработчику (Telemetry), по согласию
  View reviewBox; TextView revWord, revRu, revEx, revStat, revSub; Button bRevPlay, bRevShow, bRevOk, bRevNo, bRevStart, bModeEar, bModeSay, bRevHold, bRevIdk, bRevListen, bRevNext;
  /** Повторение: ключ, карточка, пример и что сказать; revMode 0 — на слух, 1 — вслух; revAnswered — ответ
   *  по этой карточке уже записан в лесенку (повторные попытки — упражнение, срок не меняют). */
  String revCur, revTarget; Cards.Card revC; Cards.Example revE; boolean revOpen, revAnswered, revHolding, revNoPlay; int revMode;
  Switch tCtx; ToggleButton tListenPt, tListenRu;
  View talkView, sysView, learnView, modsView, cloudView, journalView; ScrollView logScroll;
  /** Какой раздел открыт: 0 разговор · 1 слова · 2 настройки · 4 первый запуск ·
   *  5 модули и файлы · 6 облако · 7 журнал (5–7 открываются из настроек). 3 свободен: до 0.27 там
   *  был экран голосов — теперь голос запоминается в разговоре кнопкой FALAR (Voices). */
  int screen = 0;
  ListView wordList; TextView learnHint, minVal, metricLbl;
  /** «Слова»: учу или знаю, порог «встречалось не меньше», строка порога, карточка повторения. */
  Rows.Seg segKnown; int wordsTab = Screen.TAB_WORDS, wordsMin = 3, phrasesMin = 2; View stepperRow, revCard;
  TranslatorService svc;
  /** Панель ☰ поверх экрана и затемнение под ней. */
  ListView chatList; View sidePanel, scrim; SeekBar sPt, sRu;
  TextView sizeLbl, hintSide, prevPt, prevRu;
  /** Шапка: ☰ или «←», название разговора (строка hint под ним — его состояние), «＋»; полоса хода облака и загрузок. */
  View appBar, rootView; ImageView abNav, abAct; TextView abTitle; ProgressLine abProg;
  /** Поля окна под системными полосами (Bars.of): слева, сверху, справа, снизу, клавиатура; фон корня
   *  с полосой под строкой состояния; собственные отступы видов, к которым поля прибавляются. */
  int[] ins = new int[5]; Bars.Bg barsBg; final java.util.Map<View, int[]> pad0 = new java.util.IdentityHashMap<>();
  /** Док: «Снимок, текст» слева; подпись под ним. */
  View bInput; ImageView inputIcon; TextView inputLbl;
  /** Кто сказал текущую реплику; её действия — или ход её перевода на том же месте. */
  TextView whoLbl, busyLbl; View chipsRow, busyRow, bTurn; ProgressLine stageBar;
  SharedPreferences prefs;
  /** Язык надписей в «Настройках»: как в системе, русский, португальский. */
  Rows.Seg segUiLang;
  /** Цвета экранов: свои, день и ночь вслед за системой (Look). */
  Look look;
  float szPt = 34, szRu = 17;
  /** Экран первого запуска: разрешения и загрузка моделей по манифесту; блок моделей в «Системе». */
  View setupView; TextView setupMic, setupText, setupProg, modelsLbl; ProgressBar setupBar;
  Button bSetupMic, bSetupDl, bSetupStop, bModelsStop, bModelsVerify, bModelsUp; ToggleButton tSetupAny; Switch tAnyNet;
  /** Модули: переключатели в «Системе» и на экране первого запуска; контейнеры их настроек. */
  final java.util.Map<String, Switch> modChecks = new java.util.HashMap<>();
  final java.util.Map<String, CheckBox> setupChecks = new java.util.HashMap<>();
  LinearLayout ttsBox, cloudBox, llmBox, modBox, keysBox, addBox; View bKeyHelp; Button bUnused; boolean setupSynced = false;
  Rows.Row rowCloud, rowMods, rowLog, rowRoute, rowVoices; TextView modsSum;
  /** «Скорость речи»: ползунок и значение у русского и португальского. */
  SeekBar sSpeedRu, sSpeedPt; TextView speedRu, speedPt;
  final java.util.Map<String, ModRow> modRows = new java.util.HashMap<>();
  ModelStore.State mst; boolean micForever, svcStarted; ScrollView bigScroll;
  TextView updLbl, updTitle; Button bUpdate, bUpdateGo; LinearLayout updCard;
  /** Экран показывает состояние сервиса галочками, а setChecked дёргает обработчик так же, как
   *  палец. Без этого признака показ «контекст включён» сам же включал контекст ещё раз и
   *  записывал это как выбор человека — LLM стартовал дважды, а «само включилось» становилось
   *  неотличимо от «включил я». */
  boolean uiSync = false;
  /** Держат крупный текст и читают его вслух; и видна ли сейчас транскрипция. */
  boolean holdingRead = false, cribVisible = false;

  final ServiceConnection conn = new ServiceConnection() {
    public void onServiceConnected(ComponentName n, IBinder b) { svc = ((TranslatorService.LocalBinder) b).get(); svc.setListener(MainActivity.this); logNews(); refreshAgain(); if (askedRecently()) showLastTurn(); }
    public void onServiceDisconnected(ComponentName n) { svc = null; }
  };

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    keepScreen(getIntent());
    UiLang.init(this);   // язык надписей — до того, как строятся экраны: они берут тексты через L
    look = new Look(this); rows = new Rows(this, look);
    // Камера занимает много памяти, и пока она открыта, система выгружает Falar; снимок потом
    // приходит в заново созданный экран. Адрес снимка и ждущий снимок — из сохранённого состояния,
    // иначе снимок терялся молча (владелец, 29.09: «реальная картинка из камеры не прилетела»).
    if (b != null) {
      String pu = b.getString(K_PHOTO_URI);
      if (pu != null) photoUri = android.net.Uri.parse(pu);
      java.util.ArrayList<String> pp = b.getStringArrayList(K_PENDING); boolean[] pc = b.getBooleanArray(K_PENDING_CLOUD);
      if (pp != null) for (int k = 0; k < pp.size(); k++) { pendingPhotos.add(android.net.Uri.parse(pp.get(k))); pendingClouds.add(pc != null && k < pc.length && pc[k]); }
      cloudPhoto = b.getBoolean(K_CLOUD_PHOTO, false);
    }
    prefs = getSharedPreferences("at", MODE_PRIVATE);
    szPt = prefs.getFloat("szPt", 34); szRu = prefs.getFloat("szRu", 17);

    // Шапка и под ней один из разделов. Вкладок больше нет: они занимали ряд над текстом, а
    // «Слова» и «Настройки» посреди разговора не нужны — они в панели ☰ (решение владельца 01.10).
    // Панель выезжает поверх экрана. Раньше без AndroidX она была колонкой, делила ширину с
    // текстом, и нижние кнопки обрезались: «получ…», «запо…» (стенд, 30.09).
    // Окно — под системными полосами (Bars), отступы под них раздаёт insets().
    boolean e2e = Bars.edgeToEdge(getWindow());
    android.util.TypedValue sbc = new android.util.TypedValue();
    barsBg = new Bars.Bg(look.bg, getTheme().resolveAttribute(android.R.attr.statusBarColor, sbc, true) ? sbc.data : Look.DEEP);
    FrameLayout top = new FrameLayout(this); top.setBackground(barsBg);
    LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
    top.addView(root, new FrameLayout.LayoutParams(-1, -1));
    root.addView(appBar = buildAppBar());
    FrameLayout box = new FrameLayout(this);
    box.addView(talkView = buildTalk());
    box.addView(learnView = buildLearn());
    box.addView(sysView = buildSys());
    box.addView(modsView = buildMods());
    box.addView(cloudView = buildCloud());
    box.addView(journalView = buildLog());
    box.addView(setupView = buildSetup());
    root.addView(box, new LinearLayout.LayoutParams(-1, 0, 1f));
    scrim = new View(this); scrim.setBackgroundColor(0x80180814); scrim.setVisibility(View.GONE);
    scrim.setOnClickListener(v -> drawer(false));
    top.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
    sidePanel = buildSide(); sidePanel.setVisibility(View.GONE);
    top.addView(sidePanel, new FrameLayout.LayoutParams(dp(318), -1, Gravity.START));
    setContentView(top); rootView = top;
    if (e2e) Bars.listen(top, p -> { ins = p; insets(); });
    show(0); applySizes();

    // Первый запуск: без микрофона или без обязательных моделей — экран с объяснением и кнопками,
    // а не системный диалог с порога. Всё на месте — как раньше: сервис сразу.
    boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    if (!mic || !quickModelsOk()) { show(4); refreshSetup(); }
    else if (b != null) { int was = b.getInt(K_SCREEN, 0); if (was != 0 && was != 4) show(was); }
    if (mic) {
      if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
      else startSvc();
    }
    checkNews();
    if (b == null) voiceIntent(getIntent());   // голосовое прислали, пока Falar не был запущен

    // «Говорить» принимает любой язык: направление определяется по сказанному.
    // Позицию кнопки ставит удержание, а не нажатость вида: палец, съехавший с кнопки, запись не
    // останавливает, и пульс не должен гаснуть, пока микрофон ещё пишет.
    bMic.setOnTouchListener((v, e) -> {
      boolean r = ptt(e, "ru2pt");
      if (r) { bMic.setActive(e.getAction() == MotionEvent.ACTION_DOWN); meter(); }
      return r;
    });
    CompoundButton.OnCheckedChangeListener lis = (v, on) -> {
      if (svc == null || uiSync) return;
      svc.humanTouch();                     // кнопку нажал человек: метка стенда снимается
      svc.setListen(tListenPt.isChecked(), tListenRu.isChecked());
      setHint(!tListenPt.isChecked() && !tListenRu.isChecked() ? L.t("Микрофон выключен")
          : tListenPt.isChecked() && tListenRu.isChecked() ? L.t("Pode falar · слушаю оба языка, направление по реплике")
          : tListenPt.isChecked() ? L.t("Pode falar · слушаю португальский") : L.t("Говорите · слушаю русский"));
      markListen();
    };
    tListenPt.setOnCheckedChangeListener(lis); tListenRu.setOnCheckedChangeListener(lis);
    bPin.setOnClickListener(v -> { if (svc != null && !svc.pinLast()) onLog("нечего запоминать"); });
    bBetter.setOnClickListener(v -> improve());
    tCtx.setOnCheckedChangeListener((v, on) -> { if (svc != null && !uiSync) svc.setContext(on); });
    bModels.setOnClickListener(v -> showModels());
    // «Снимок, текст»: одно касание — камера, галерея или набрать фразу. Долгое нажатие — снимок
    // сразу в облако, минуя офлайн-распознавание: нужно, когда оно не справилось.
    bInput.setOnClickListener(v -> inputMenu());
    bInput.setOnLongClickListener(v -> { if (svc == null || !svc.mod(Modules.CLOUD)) return false; cloudPhoto = true; pickPhotoMenu(); return true; });
    // Половинки «Слушать» переключают те же PT и RU, что прежние две кнопки: одну, другую или обе.
    bListen.onHalf = pt -> { if (pt) tListenPt.toggle(); else tListenRu.toggle(); };
    // Ключ проверяется у OpenRouter, а не просто сохраняется: ответ приходит через секунды,
    // и всё это время надо показывать, что происходит — иначе кнопку жмут второй раз.
    bKey.setOnClickListener(v -> {
      if (svc == null) return;
      final String k = keyIn.getText().toString().trim();
      // Пустое поле — ничего не делаем. Раньше «сохранить» с пустым полем стирал сохранённый ключ:
      // поле после сохранения очищается, и второе нажатие молча убирало рабочий ключ (владелец, 29.09).
      if (k.isEmpty()) { refreshKey(L.t("поле пустое — сохранённый ключ не тронут; ключ — кнопкой «как получить ключ»")); return; }
      refreshKey(L.t("проверяю ключ у OpenRouter…"));
      bKey.setEnabled(false);
      // Сервис сам пишет итог в журнал, второй раз не дублируем.
      new Thread(() -> { final String r = svc.setCloudKey(k);
        runOnUiThread(() -> { keyIn.setText(""); bKey.setEnabled(true); if (svc.cloud != null && svc.cloud.keys().contains(k)) addBox.setVisibility(View.GONE); refreshKey(r); }); }).start();
    });
    bKeyHelp.setOnClickListener(v -> keyHelpDialog());
    bClear.setOnClickListener(v -> {
      if (svc == null || svc.pb == null) return;
      new android.app.AlertDialog.Builder(this)
          .setTitle(L.t("Очистить выученное?"))
          .setMessage(L.f("Будет удалено %d накопленных фраз и кэш их звука.\n\n"
                    + "Затравка и пины останутся: их задавали вы. Выученное копится само, и туда "
                    + "попадает всё подряд — включая прогоны замеров, которые портят разбор слов.", svc.pb.learnedCount))
          .setPositiveButton(L.t("очистить"), (d, w) -> { int n = svc.clearLearned(); onLog("очищено " + n + " фраз"); refreshWords(); })
          .setNegativeButton(L.t("отмена"), null).show();
    });
    bWord.setOnClickListener(v -> { if (svc != null) { svc.addWord(((EditText) findWord()).getText().toString()); ((EditText) findWord()).setText(""); } });
  }

  EditText wordIn;
  View findWord() { return wordIn; }

  void clearTalk(String h) {
    showBig("—", "pt2ru", false); smallRu.setText(""); setWho(null); setHint(h); refreshHist();
  }

  void newChat() {
    if (svc == null) return;
    svc.newChat("");                       // имя даст модель по содержанию, спрашивать нечего
    clearTalk(L.t("Новый разговор"));
    refreshChats();
  }

  /** «Снимок, текст»: камера, галерея или набрать фразу. Без чтения снимков — сразу набор. */
  void inputMenu() {
    final boolean photo = svc != null && Modules.photo(svc.modules);
    java.util.List<String> items = new java.util.ArrayList<>();
    if (photo) { items.add(L.t("Снять камерой")); items.add(L.t("Из галереи")); }
    items.add(L.t("Набрать фразу")); items.add(L.t("Голосовое или аудиофайл"));
    new android.app.AlertDialog.Builder(this)
        .setItems(items.toArray(new String[0]), (d, w) -> {
          int k = photo ? w : w + 2;
          if (k <= 1) { cloudPhoto = false; pickPhoto(k == 0); } else if (k == 2) typeDialog(); else pickAudio();
        }).show();
  }
  /** Голосовое из файла (Telegram сохраняет в «Загрузки», запись диктофона, файл из облака): тот же путь, что
   *  «Поделиться» → Falar, только отправителя нет — «Отправить перевод…» откроет общий список. */
  void pickAudio() {
    try { startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("audio/*").addCategory(Intent.CATEGORY_OPENABLE), REQ_AUDIO); }
    catch (Throwable t) { onLog("🎙 не вышло открыть выбор файла: " + t); }
  }
  /** Голосовое от ShareActivity или стенда (--es voicefile <путь>, --es voicefrom <пакет>). Экран пересоздан —
   *  интент тот же, второй раз его не читаем (extras снимаются). */
  boolean voiceIntent(Intent i) {
    if (i == null) return false;
    String fail = i.getStringExtra("voicefail"), p = i.getStringExtra("voicefile"); String[] ps = i.getStringArrayExtra("voicefiles");
    if (fail == null && p == null && ps == null) return false;
    String from = i.getStringExtra("voicefrom"), how = i.getStringExtra("voicehow");
    i.removeExtra("voicefail"); i.removeExtra("voicefile"); i.removeExtra("voicefiles"); i.removeExtra("voicefrom"); i.removeExtra("voicehow");
    if (how != null) journal("🎙 прислано: " + how + " → отвечать в " + (from == null ? "общий список" : from));
    if (p != null) voiceArrived(p, from);
    if (ps != null) for (String x : ps) voiceArrived(x, from);
    if (fail != null) {
      journal("🎙 голосовое не скопировалось из присланного: " + fail);
      if (p == null && ps == null) setHint(L.t("🎙 голосовое не получено: файл не прочитался"));
    }
    return true;
  }
  /** Распознать голосовое — сразу или, пока движки грузятся, по порядку в onReady (как снимки). */
  void voiceArrived(String path, String from) {
    show(0);
    if (svc == null || svc.eng == null) {
      pendingVoices.add(new String[]{path, from});
      setHint(L.t("🎙 голосовое получено — распознаю, как загружусь"));
      journal("🎙 голосовое получено до загрузки — ждёт движков, в очереди " + pendingVoices.size());
      return;
    }
    setHint(L.t("🎙 голосовое: распознаю…"));
    svc.voiceMessage(new java.io.File(path), from);
  }
  final java.util.ArrayList<String[]> pendingVoices = new java.util.ArrayList<>();
  static final String ACT_VOICE = "app.falar.VOICE";

  /** «Скопировать перевод» (меню реплики; владелец 15.10 — «скопировать текст и отправить обратно»). */
  void copyText(String s) {
    android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
    if (cm == null || s == null) return;
    cm.setPrimaryClip(android.content.ClipData.newPlainText("Falar", s));
    setHint(L.t("📋 перевод скопирован"));
  }
  /** «Отправить перевод…»: в мессенджер, из которого пришло голосовое этого разговора, — сразу (он сам спросит, в
   *  какой чат); иначе — общий список приложений. */
  void shareText(String s) {
    Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s);
    String to = svc == null || svc.chats == null ? null
        : VoiceMsg.replyTo(prefs.getString("voice_src_pkg", null), prefs.getLong("voice_src_chat", -1), svc.chats.current);
    if (to != null) {
      try { startActivity(new Intent(send).setPackage(to)); journal("📤 перевод — в " + to); return; }
      catch (Throwable t) { journal("📤 " + to + " не открылся (" + t.getClass().getSimpleName() + ") — общий список"); }
    }
    try { startActivity(Intent.createChooser(send, L.t("Отправить перевод"))); journal("📤 перевод — через общий список"); }
    catch (Throwable t) { onLog("📤 отправить не вышло: " + t); }
  }
  void typeDialog() {
    final EditText in = new EditText(this);
    in.setHint(L.t("что перевести")); in.setMinLines(2); in.setTextSize(16);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Набрать фразу")).setView(in)
        .setPositiveButton(L.t("перевести"), (d, w) -> { if (svc != null) svc.typedText(in.getText().toString()); })
        .setNegativeButton(L.t("отмена"), null).show();
  }

  // ---- шапка, панель ☰, значки ------------------------------------------------------------
  android.graphics.drawable.Drawable icon(int res, int color) {
    android.graphics.drawable.Drawable d = getDrawable(res).mutate(); d.setTint(color); return d;
  }
  android.graphics.drawable.GradientDrawable round(int color, float radiusDp, int strokeColor) {
    android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
    g.setColor(color); g.setCornerRadius(dp((int) radiusDp)); if (strokeColor != 0) g.setStroke(Math.max(1, dp(1)), strokeColor);
    return g;
  }
  /** Фон с откликом на касание: обычный и нажатый. */
  android.graphics.drawable.StateListDrawable states(android.graphics.drawable.Drawable up, android.graphics.drawable.Drawable down) {
    android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
    sl.addState(new int[]{android.R.attr.state_pressed}, down); sl.addState(new int[]{}, up); return sl;
  }
  final View.OnTouchListener haptic = (v, e) -> {
    if (e.getAction() == MotionEvent.ACTION_DOWN) v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
    return false;
  };
  /** Круглая кнопка шапки со значком; fill — на полупрозрачном круге («＋»). */
  ImageView barButton(int res, boolean fill) {
    ImageView b = new ImageView(this); b.setScaleType(ImageView.ScaleType.CENTER);
    b.setImageDrawable(icon(res, 0xFFFFFFFF));
    b.setBackground(states(round(fill ? 0x24FFFFFF : 0, 22, 0), round(0x40FFFFFF, 22, 0)));
    b.setClickable(true); b.setOnTouchListener(haptic);
    return b;
  }

  /** Шапка — сливовая, одна на все разделы (решение владельца 01.10). Слева ☰ или «←»; посередине
   *  название разговора и строка его состояния; справа «＋» — новый разговор. Касание названия,
   *  как прежде касание строки-подсказки, открывает «Память разговора». По нижнему краю — ход того,
   *  что идёт со всем разговором: пересмотра в облаке и загрузок (ход реплики — в самой реплике). */
  View buildAppBar() {
    FrameLayout bar = new FrameLayout(this);
    bar.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
        look.night ? new int[]{0xFF4A1530, 0xFF1D0816} : new int[]{Look.PLUM, Look.DEEP}));
    LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
    row.setPadding(dp(4), 0, dp(6), 0);
    abNav = barButton(app.falar.R.drawable.ic_menu, false);
    row.addView(abNav, new LinearLayout.LayoutParams(dp(44), dp(44)));
    LinearLayout ttl = new LinearLayout(this); ttl.setOrientation(LinearLayout.VERTICAL); ttl.setId(app.falar.R.id.hint);
    ttl.setPadding(dp(6), 0, dp(6), 0); ttl.setGravity(Gravity.CENTER_VERTICAL);
    abTitle = new TextView(this); abTitle.setTextSize(17); abTitle.setTextColor(0xFFFFFFFF); abTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    abTitle.setSingleLine(true); abTitle.setEllipsize(android.text.TextUtils.TruncateAt.END); abTitle.setText("Falar");
    hint = new TextView(this); hint.setTextSize(12.5f); hint.setTextColor(0xC0FFFFFF); hint.setText(L.t("Запуск…"));
    hint.setSingleLine(true); hint.setEllipsize(android.text.TextUtils.TruncateAt.END);
    ttl.addView(abTitle); ttl.addView(hint);
    row.addView(ttl, new LinearLayout.LayoutParams(0, dp(56), 1f));
    abAct = barButton(app.falar.R.drawable.ic_plus, true); abAct.setContentDescription(L.t("Новый разговор"));
    row.addView(abAct, new LinearLayout.LayoutParams(dp(44), dp(44)));
    bar.addView(row, new FrameLayout.LayoutParams(-1, dp(56)));
    abProg = new ProgressLine(this).colors(Look.MINT, 0x29FFFFFF, Look.MINT, 0x29FFFFFF);
    abProg.setVisibility(View.GONE);
    bar.addView(abProg, new FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM));
    ttl.setOnClickListener(x -> { if (screen == 0) memoDialog(); });
    ttl.setOnLongClickListener(x -> { if (screen != 0) return false; memoDialog(); return true; });
    abNav.setOnClickListener(x -> { if (screen == 0) drawer(sidePanel.getVisibility() != View.VISIBLE); else onBackPressed(); });
    abAct.setOnClickListener(x -> { if (screen == 0) newChat(); else if (screen == 1) wordsMenu(); });
    return bar;
  }

  /** «⋯» в шапке «Слов»: очистить выученное — редкое и необратимое, поэтому не на экране. */
  void wordsMenu() {
    PopupMenu pm = new PopupMenu(this, abAct);
    pm.getMenu().add(0, 1, 0, L.t("Очистить выученное…")).setEnabled(bClear != null && bClear.isEnabled());
    pm.setOnMenuItemClickListener(it -> { if (it.getItemId() == 1) bClear.performClick(); return true; });
    pm.show();
  }

  /** Шапка под раздел: у разговора — ☰, название и «＋»; у «Слов» — «←» и «⋯»; у остальных — «←». */
  void refreshAppBar() {
    if (abTitle == null) return;
    boolean talk = screen == 0;
    abNav.setImageDrawable(icon(talk ? app.falar.R.drawable.ic_menu : app.falar.R.drawable.ic_back, 0xFFFFFFFF));
    abNav.setContentDescription(talk ? L.t("Разговоры, слова, настройки") : L.t("Назад"));
    abAct.setVisibility(talk || screen == 1 ? View.VISIBLE : View.GONE);
    abAct.setImageDrawable(icon(talk ? app.falar.R.drawable.ic_plus : app.falar.R.drawable.ic_more, 0xFFFFFFFF));
    abAct.setContentDescription(talk ? L.t("Новый разговор") : L.t("Ещё"));
    if (talk) { refreshHint(); return; }
    abTitle.setText(screen == 1 ? L.t("Слова") : screen == 2 ? L.t("Настройки") : screen == 5 ? L.t("Модули и файлы") : screen == 6 ? L.t("Облако") : screen == 7 ? L.t("Журнал") : "Falar");
    hint.setText(screen == 1 ? L.t("из ваших разговоров") : ""); hint.setVisibility(screen == 1 ? View.VISIBLE : View.GONE);
    abProg.setVisibility(View.GONE);
  }

  /** Название в шапке: имя разговора (его даёт модель или человек), иначе тема, иначе дата. */
  String chatTitle() {
    if (svc == null || svc.chats == null) return "Falar";
    Chats c = svc.chats;
    if (!c.name.isEmpty()) return c.name;
    if (!c.topic.isEmpty()) return c.topic;
    return c.size() == 0 ? L.t("Новый разговор") : L.f("Разговор от %s", android.text.format.DateFormat.format("dd.MM HH:mm", c.current));
  }

  /** Панель ☰ выезжает поверх экрана за 200 мс — одна анимация на открытие, не постоянная. */
  void drawer(boolean open) {
    if (sidePanel == null || open == (sidePanel.getVisibility() == View.VISIBLE && sidePanel.getTranslationX() == 0)) return;
    float w = dp(318);
    sidePanel.animate().cancel(); scrim.animate().cancel();
    if (open) {
      refreshChats();
      sidePanel.setVisibility(View.VISIBLE); scrim.setVisibility(View.VISIBLE);
      sidePanel.setTranslationX(-w); scrim.setAlpha(0);
      sidePanel.animate().translationX(0).setDuration(200).start(); scrim.animate().alpha(1).setDuration(200).start();
    } else {
      sidePanel.animate().translationX(-w).setDuration(180).withEndAction(() -> sidePanel.setVisibility(View.GONE)).start();
      scrim.animate().alpha(0).setDuration(180).withEndAction(() -> scrim.setVisibility(View.GONE)).start();
    }
  }

  /** «Назад»: закрыть панель; из разделов настроек — в настройки; из «Слов» и «Настроек» — к разговору. */
  @Override public void onBackPressed() {
    if (sidePanel != null && sidePanel.getVisibility() == View.VISIBLE) { drawer(false); return; }
    if (screen >= 5) { show(2); return; }
    if (screen == 1 || screen == 2) { show(0); return; }
    super.onBackPressed();
  }

  /** Кто сказал текущую (последнюю) реплику — точкой цвета и подписью. Голос разговора — «Собеседник 2»
   *  или его имя, у каждого свой цвет (Look.voice); касание подписи — назвать по имени. Снимок и
   *  набранная фраза — владелец телефона. Без голосов — по направлению: слива — вы, золото — собеседник. */
  void setWho(String dir) {
    if (whoLbl == null) return;
    whoLbl.setOnClickListener(null); whoLbl.setClickable(false);
    if (dir == null || bigText.length() < 2) { whoLbl.setText(""); whoLbl.setCompoundDrawables(null, null, null, null); return; }
    String[] last = svc == null || svc.chats == null ? null : svc.chats.turn(svc.chats.size() - 1);
    String who = last == null || last.length < 8 ? "" : last[7];
    final Voices.Voice v = svc == null || svc.chats == null ? null : svc.chats.voices.get(who);
    boolean me = dir.startsWith("ru");
    int color; String text;
    if (last != null && Chats.VOICE.equals(last[8]) && !who.matches("\\d{1,4}")) { color = Look.GOLD; text = L.t(me ? "голосовое · по-русски" : "голосовое · по-португальски"); }
    else if (Voices.OWNER.equals(who)) { color = Look.PLUM; text = L.t(last != null && Chats.PHOTO.equals(last[8]) ? "владелец телефона · снимок" : "владелец телефона"); }
    else if (Voices.SHOW_NUMBERS && who.matches("\\d{1,4}")) { int n = Integer.parseInt(who); color = look.voice(n); text = cap(svc.chats.voices.label(who)); }
    else { color = me ? Look.PLUM : Look.GOLD; text = L.t(me ? "вы · по-португальски" : "собеседник"); }
    android.graphics.drawable.GradientDrawable dot = round(color, 4, 0);
    dot.setBounds(0, 0, dp(8), dp(8));
    whoLbl.setCompoundDrawables(dot, null, null, null);
    whoLbl.setText(text);
    if (v != null && Voices.SHOW_NUMBERS) whoLbl.setOnClickListener(x -> nameVoiceDialog(v));
  }
  /** Подпись последней реплики словами: голос разговора, владелец телефона или пусто — голоса нет. */
  String lastWhoLabel() {
    if (svc == null || svc.chats == null) return "";
    String[] last = svc.chats.turn(svc.chats.size() - 1);
    String who = last == null || last.length < 8 ? "" : last[7];
    return Voices.OWNER.equals(who) || Voices.SHOW_NUMBERS && who.matches("\\d{1,4}") ? svc.chats.voices.label(who) : "";
  }
  static String cap(String s) { return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1); }
  /** Как зовут собеседника N: имя вместо номера — в репликах, в «Памяти разговора» и для облака.
   *  Вписанное здесь автоматика не меняет; пустое поле возвращает номер. */
  void nameVoiceDialog(final Voices.Voice v) {
    if (svc == null || v == null) return;
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(40, 8, 40, 0);
    final EditText in = new EditText(this); in.setSingleLine(true); in.setTextSize(16);
    in.setText(v.name); in.setHint(L.t("например, Ана")); box.addView(in);
    TextView note = new TextView(this); note.setTextSize(12); note.setTextColor(look.soft);
    note.setText(L.f("Собеседник %1$d — %2$s. Пустое поле — снова «собеседник %1$d».", v.n,
                     L.t("ru".equals(v.lang) ? "говорит по-русски" : "говорит по-португальски")));
    box.addView(note);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.f("Как зовут собеседника %d?", v.n)).setView(box)
        .setPositiveButton(L.t("сохранить"), (d, w) -> { svc.nameVoice(v.n, in.getText().toString()); showLastTurn(); refreshHist(); })
        .setNegativeButton(L.t("отмена"), null).show();
  }

  /** Кнопка-«чип» под репликой: скруглённая рамка, значок слева. */
  Button chip(String text, int res) {
    Button b = new Button(this); b.setAllCaps(false); b.setTextSize(13); b.setText(text);
    b.setMinHeight(0); b.setMinimumHeight(0); b.setMinWidth(0); b.setMinimumWidth(0);
    b.setPadding(dp(10), 0, dp(12), 0); b.setStateListAnimator(null); b.setOnTouchListener(haptic);
    b.setTextColor(new android.content.res.ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}}, new int[]{look.offText, look.fg}));
    b.setBackground(states(round(look.bg, 16, look.line), round(look.tint, 16, look.line)));
    b.setCompoundDrawablePadding(dp(6));
    chipIcon(b, res);
    return b;
  }
  void chipIcon(Button b, int res) {
    android.graphics.drawable.Drawable d = icon(res, look.night ? Look.GOLD : Look.PLUM);
    d.setBounds(0, 0, dp(16), dp(16)); b.setCompoundDrawables(d, null, null, null);
  }

  /** Крупный текст словами. Подсказка для чтения вслух показывается для своих реплик (ru2pt), для
   *  реплик собеседника — по тумблеру в «Системе». Одно касание прячет или возвращает её для
   *  текущей реплики: этот же экран читает собеседник, и кириллица под словами ему мешает.
   *  Следующая реплика снова показывается по умолчанию для своего направления. */
  void showBig(String pt, String dir, boolean refined) {
    if (pt == null) pt = "—";
    // Уточнение той же реплики (refined) — не новая реплика: спрятанная касанием подсказка не возвращается.
    boolean newTurn = !dir.equals(bigDir) || (!refined && !pt.equals(bigText));
    bigText = pt; bigDir = dir; bigRefined = refined;
    if (newTurn) cribManual = false;
    if (!cribManual) cribShown = cribDefault();
    bigBox.removeAllViews();
    if (bigScroll != null && newTurn) bigScroll.post(() -> bigScroll.scrollTo(0, 0));
    boolean crib = cribShown && pt.length() > 1 && pt.matches("(?s).*\\p{L}.*");
    int[] dz = pt.equals(bigDoubtFor) ? bigDoubt : new int[0];
    cribVisible = crib; syncGuard();
    if (!crib) {
      TextView t = new TextView(this); t.setTextSize(szPt); t.setTypeface(null, Typeface.BOLD);
      t.setTextColor(look.fg); t.setLineSpacing(0, 1.05f); t.setText(doubtful(pt, dz, 0));
      bigBox.addView(t); return;
    }
    int cur = 0;                                  // где в тексте этот кусок — по нему сомнительные слова
    // Число остаётся цифрами, а под ним — как его сказать: «R$ 20,50» → «ви́нчи хеа́йс и синкуэ́нта сента́вус»
    // (Numbers; владелец 08.10: писать можно цифрами, проговаривать и давать транскрипцию буквами).
    for (String[] tk : Numbers.tokens(pt.trim())) {
      LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL);
      TextView t = new TextView(this); t.setTextSize(szPt); t.setTypeface(null, Typeface.BOLD); t.setTextColor(look.fg); t.setText(tk[0]);
      int at = pt.indexOf(tk[0], cur);
      if (at >= 0) {
        if (WordConf.touches(dz, at, at + tk[0].length())) { t.setTextColor(look.doubtFg); t.setPaintFlags(t.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG); }
        cur = at + tk[0].length();
      }
      StringBuilder say = new StringBuilder();
      for (String w : tk[1].split("\\s+")) { if (say.length() > 0) say.append(' '); say.append(Translit.say(w)); }
      TextView c = new TextView(this); c.setTextSize(Math.max(9, szPt * 0.45f)); c.setTextColor(look.soft); c.setText(say.toString());
      col.addView(t); col.addView(c); bigBox.addView(col);
    }
  }
  boolean cribDefault() { return bigDir.startsWith("ru") || prefs.getBoolean("translit_other", false); }

  /** Сомнительные слова распознанного (WordConf) — цветом «ждёт» и подчёркиванием: распознаватель в них не уверен
   *  (экран — цветом, журнал — словами). spans — пары [начало, конец) в тексте, сдвинутые на shift. */
  CharSequence doubtful(String text, int[] spans, int shift) {
    if (text == null || spans == null || spans.length < 2) return text;
    android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(text);
    for (int k = 0; k + 1 < spans.length; k += 2) {
      int a = spans[k] + shift, e = spans[k + 1] + shift;
      if (a < 0 || e > text.length() || a >= e) continue;
      b.setSpan(new android.text.style.ForegroundColorSpan(look.doubtFg), a, e, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      b.setSpan(new android.text.style.UnderlineSpan(), a, e, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    return b;
  }
  /** Сомнительные слова исходника на экран: у реплики собеседника (pt) — в крупный текст, у своей (ru) — в строку
   *  русского. big — что пойдёт в крупный текст (с подписью «📷 »/«🎙 »), shift — длина подписи. */
  void setDoubt(boolean srcPt, String big, int[] spans, int shift) {
    bigDoubt = srcPt ? WordConf.shift(spans, shift) : new int[0];
    bigDoubtFor = srcPt ? big : "";
  }

  /** Кнопка «Переспросить» (RepeatAsk): видна, если включена в «Экспериментальном», последняя реплика — собеседника,
   *  в ней есть сомнительные слова и по ней ещё не переспрашивали. */
  void refreshAgain() {
    if (bAgain == null) return;
    String[] t = svc == null || svc.chats == null || svc.chats.size() == 0 ? null : svc.chats.turn(svc.chats.size() - 1);
    boolean on = prefs.getBoolean(RepeatAsk.PREF, false);
    bAgain.setVisibility(t != null && RepeatAsk.show(on, t[0], WordConf.unpack(t[10]), !t[11].isEmpty()) ? View.VISIBLE : View.GONE);
  }
  /** Попросить собеседника повторить: крупно по-португальски (ему; с транскрипцией — себе, прочесть вслух), строкой —
   *  по-русски; служба помечает реплику, пишет в журнал и произносит просьбу. */
  void askRepeat() {
    if (svc == null || svc.chats == null || svc.chats.size() == 0) return;
    int last = svc.chats.size() - 1; String[] t = svc.chats.turn(last);
    if (t == null || !t[0].startsWith("pt")) return;
    svc.askRepeat(last, RepeatAsk.phrase(RepeatAsk.words(t[1], WordConf.unpack(t[10]))));
    showAsked(t[1], WordConf.unpack(t[10]));
    bAgain.setVisibility(View.GONE);
  }
  /** По последней реплике недавно попросили повторить (RepeatAsk.recent): вернувшись в окно, показать просьбу. */
  boolean askedRecently() {
    if (svc == null || svc.chats == null || svc.chats.size() == 0) return false;
    String[] t = svc.chats.turn(svc.chats.size() - 1);
    return t != null && t[0].startsWith("pt") && !t[11].isEmpty() && RepeatAsk.recent(Long.parseLong(t[11]), System.currentTimeMillis());
  }
  /** Просьба повторить на экране: собеседнику — крупно по-португальски, себе — строкой по-русски. Держится, пока он не
   *  ответил: и после возвращения в приложение (RepeatAsk.recent). */
  void showAsked(String src, int[] spans) {
    java.util.List<String> w = RepeatAsk.words(src, spans);
    bigDoubt = new int[0]; bigDoubtFor = "";
    showBig(RepeatAsk.phrase(w), "ru2pt", false);
    smallRu.setText(L.f("🔁 Попросили повторить: %s", w.isEmpty() || w.size() > RepeatAsk.MAX_WORDS ? L.t("всю фразу") : String.join(", ", w)));
  }

  void startReading() {
    holdingRead = true; buzz();
    if (!cribShown) { cribManual = true; cribShown = true; showBig(bigText, bigDir, bigRefined); }
    else syncGuard();
    refreshHint();
  }
  void stopReading() {
    if (!holdingRead) return;
    holdingRead = false;
    cribManual = false; showBig(bigText, bigDir, bigRefined);   // транскрипция возвращается к своему обычному состоянию
    refreshHint();
  }
  /** Микрофон глушим, пока человек читает вслух. Что считать чтением — задаёт настройка:
   *  только удержание текста (по умолчанию) или всё время, пока транскрипция на экране. */
  void syncGuard() {
    if (svc == null) return;
    int g = svc.readGuard;
    svc.setReadingAloud(g >= 1 && holdingRead || g == 2 && cribVisible);
  }
  void refreshVoiceWhat() {
    if (segVoiceWhat == null || svc == null) return;
    segVoiceWhat.sel(Math.max(0, Math.min(3, svc.voiceWhat)));
  }
  /** Строка «Хранить звук собеседников»: включено ли и сколько уже записано. Размер считается в фоне —
   *  это обход каталога, а экран открывается сразу. */
  void refreshAudio() {
    if (audioLbl == null || svc == null) return;
    final boolean on = svc.keepAudio; final int req = ++audioReq;
    if (cKeepAudio != null && cKeepAudio.isChecked() != on) cKeepAudio.setChecked(on);
    new Thread(() -> {
      long[] s = svc.audioSize();
      final String txt = Screen.audioLine(on, s[0], s[1]);
      runOnUiThread(() -> { if (req == audioReq) audioLbl.setText(txt); });
    }, "audio-size").start();
  }
  /** «Удалить звук, оставить текст» — с вопросом: вернуть звук нельзя. */
  void dropAudioAsk() {
    if (svc == null) return;
    new Thread(() -> {
      final long[] s = svc.audioSize();
      runOnUiThread(() -> {
        if (s[0] == 0) { onLog("🎙 записанного звука нет — удалять нечего"); return; }
        new android.app.AlertDialog.Builder(this)
            .setTitle(L.t("Удалить звук?"))
            .setMessage(Screen.audioDropText(s[0], s[1]))
            .setPositiveButton(L.t("удалить"), (d, w) -> new Thread(() -> { svc.dropAllAudio(); runOnUiThread(this::refreshAudio); }, "audio-drop").start())
            .setNegativeButton(L.t("отмена"), null).show();
      });
    }, "audio-size").start();
  }
  void refreshReadGuard() {
    if (segReadGuard == null || svc == null) return;
    segReadGuard.sel(Math.max(0, Math.min(2, svc.readGuard)));
  }

  /** Строка под названием в шапке: состояние, пометка о спрятанной транскрипции, тема разговора.
   *  Пока с разговором идёт облако или загрузка, строка — их ход (convBusy). */
  void setHint(String s) { hintBase = s == null ? "" : s; refreshHint(); }
  void refreshHint() {
    if (hint == null || screen != 0) return;
    String title = chatTitle();
    abTitle.setText(title);
    // Причина, по которой «Улучшить» серая, — здесь же: в журнал её никто не пойдёт читать посреди разговора.
    String mode = svc != null && svc.eng != null && !svc.cloudBusy ? svc.improveMode() : null;
    String topic = svc != null && svc.chats != null ? svc.chats.topic : "";
    String h = Screen.hint(hintBase, holdingRead, cribDefault() && !cribShown && bigText.length() > 1, mode, topic, title, convBusy);
    hint.setText(h); hint.setVisibility(h.isEmpty() ? View.GONE : View.VISIBLE);
    abProg.setVisibility(convBusy != null ? View.VISIBLE : View.GONE);
  }

  /** Кнопка «Улучшить» (прежде «получше», переименовал владелец 01.10) значит «улучшить сейчас»: облако, если есть ключ и сеть, иначе локальный
   *  проход при включённом контексте. Перед первой отправкой разговора — согласие, один раз. */
  void improve() {
    if (svc == null) return;
    String m = svc.improveMode();
    if (m.equals("cloud") && !svc.cloudConsent()) { consentDialog(() -> svc.improveNow()); return; }
    svc.improveNow(); refreshBetter();
  }
  void consentDialog(final Runnable then) {
    int n = svc == null || svc.chats == null ? 0 : svc.chats.size();
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Отправить разговор в облако?"))
        .setMessage(L.f("Для пересмотра в бесплатную модель OpenRouter уйдёт разговор целиком — сейчас %d"
                  + " реплик, не больше 6000 знаков с конца, — включая слова собеседника. Это третья сторона. "
                  + "Спрашиваем один раз; отозвать можно, убрав ключ в «Системе».", n))
        .setPositiveButton(L.t("отправлять"), (d, w) -> { prefs.edit().putBoolean("cloud_consent", true).apply(); then.run(); refreshBetter(); })
        .setNegativeButton(L.t("отмена"), null).show();
  }
  void refreshBetter() {
    if (bBetter == null) return;
    if (svc == null || svc.eng == null) { bBetter.setEnabled(false); return; }
    String m = svc.improveMode();
    // Чем улучшит — значком: облако или уточнитель на телефоне; слово на чипе одно.
    chipIcon(bBetter, m.equals("cloud") ? app.falar.R.drawable.ic_cloud : m.equals("local") ? app.falar.R.drawable.ic_wand : app.falar.R.drawable.ic_spark);
    // Гаснет и тогда, когда последняя фраза уже обработана тем же способом: нажатие ничего бы не дало.
    bBetter.setEnabled(!svc.cloudBusy && (m.equals("cloud") || m.equals("local")) && !svc.lastImproved());
    refreshHint();
  }
  void refreshIntervals() {
    if (segRefine == null || svc == null) return;
    segRefine.sel(indexOf(new int[]{0, 1, 3, 10}, svc.refineEvery));
    segCloudEvery.sel(indexOf(new int[]{0, 5, 10, 20}, svc.cloudEvery));
    segPrefer.sel(svc.cloudQuality() ? 1 : 0);
    if (segMtPrefer != null) segMtPrefer.sel(svc.mtQuality() ? 1 : 0);
    if (segRefineVoice != null) { segRefineVoice.sel(RefineVoice.index(svc.refineVoice)); vis(rvBox, svc.mtQuality()); }
    refreshCloudRow();
  }

  static int indexOf(int[] a, int v) { for (int k = 0; k < a.length; k++) if (a[k] == v) return k; return 0; }
  /** Строка «Облако» в настройках: сколько ключей и как часто пересмотр. */
  void refreshCloudRow() {
    if (rowCloud == null || svc == null || svc.cloud == null) return;
    rowCloud.sub.setText(Screen.cloudRow(svc.cloud.keys().size(), svc.cloudEvery));
    rowCloud.sub.setVisibility(View.VISIBLE);
  }
  /** «Память разговора» — по касанию названия разговора в шапке: что Falar знает о разговоре сверх
   *  последних реплик. Только то, что понятно без знания устройства приложения (владелец 01.10:
   *  «зачем простому пользователю информация, что от облака»): кто говорит, имена, ключевые детали.
   *  Откуда детали, глоссарий, тема и как их читает уточнитель — не здесь. Действия — «ещё…».
   *  С голосами разговора — сколько людей говорит и строка на каждого: имя или «собеседник N», язык,
   *  о чём говорит (Memo.speakers; владелец 01.10: «если имён нет — какие мысли доносит собеседник»). */
  void memoDialog() {
    if (svc == null || svc.chats == null) return;
    final Chats c = svc.chats;
    final java.util.List<Voices.Voice> voices = c.voices.all();
    // Имена из разговора — рядом с тем, кто говорит; добавить их в свои слова — «ещё…».
    final java.util.List<String[]> names = new java.util.ArrayList<>(svc.pendingNames);
    TextView tv = new TextView(this);
    tv.setText(Screen.memoText(svc.whoLine(), Voices.SHOW_NUMBERS ? Memo.speakers(c.dialog(), c.voices) : "",
        Voices.SHOW_NUMBERS && svc.mod(Modules.SPEAKER), names, c.memo));
    tv.setTextSize(15); tv.setPadding(48, 24, 48, 8); tv.setTextIsSelectable(true);
    ScrollView sv = new ScrollView(this); sv.addView(tv);
    final java.util.List<String> more = Screen.memoMore(voices.size(), Chats.BY_USER.equals(c.memoBy), names.size(), c.terms().size());
    android.app.AlertDialog.Builder d = new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Память разговора")).setView(sv)
        .setPositiveButton(L.t("изменить"), (dd, w) -> editMemo())
        .setNegativeButton(L.t("закрыть"), null);
    if (!more.isEmpty()) d.setNeutralButton(L.t("ещё…"), (dd, w) -> new android.app.AlertDialog.Builder(this)
        .setItems(more.toArray(new String[0]), (d2, k) -> {
          String it = more.get(k);
          if (it.equals(L.t(Screen.NAME_VOICE))) pickVoice(voices);
          else if (it.startsWith(L.t(Screen.FORGET_VOICES))) forgetVoicesDialog(voices.size());
          else if (it.equals(L.t(Screen.MEMO_BACK))) { svc.setMemoByUser(""); refreshHint(); }
          else if (it.startsWith(L.t(Screen.FORGET_TERMS))) { int n = c.clearTerms(); onLog("🗑 подсказки разговора убраны: " + n); refreshHint(); }
          else namesDialog(names);
        }).setNegativeButton(L.t("отмена"), null).show());
    d.show();
  }
  /** Кого назвать: собеседники разговора с их языком; один — сразу его имя. */
  void pickVoice(final java.util.List<Voices.Voice> vs) {
    if (vs.size() == 1) { nameVoiceDialog(vs.get(0)); return; }
    String[] items = new String[vs.size()];
    for (int i = 0; i < items.length; i++) items[i] = cap(Voices.label(vs.get(i))) + L.t("ru".equals(vs.get(i).lang) ? " · по-русски" : " · по-португальски");
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Кого назвать?"))
        .setItems(items, (d, w) -> nameVoiceDialog(vs.get(w))).setNegativeButton(L.t("отмена"), null).show();
  }
  /** Забыть голоса разговора: слепок — биометрия человека, стереть его можно всегда. Реплики остаются
   *  с прежними подписями; слушание переводит чёткую речь, пока голоса не запомнятся снова. */
  void forgetVoicesDialog(int n) {
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Забыть голоса разговора?"))
        .setMessage(L.f("Слепки голосов (%d) удалятся с телефона. Реплики останутся с подписями. "
                  + "Пока голоса не запомнятся снова, слушание переводит только чёткую речь.", n))
        .setPositiveButton(L.t("забыть"), (d, w) -> { if (svc != null) { svc.forgetVoices(); showLastTurn(); refreshHist(); } })
        .setNegativeButton(L.t("отмена"), null).show();
  }
  /** Вписать или поправить ключевые детали. Вписанное человеком автоматика больше не меняет;
   *  пустое поле возвращает память облаку. */
  void editMemo() {
    if (svc == null || svc.chats == null) return;
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(40, 8, 40, 0);
    final EditText in = new EditText(this);
    in.setText(svc.chats.memo); in.setMinLines(3); in.setTextSize(16);
    in.setHint(L.t("Например: хозяйка квартиры Мария (женщина) показывает мне квартиру; договорились о 2500 реалах в месяц"));
    box.addView(in);
    TextView note = new TextView(this); note.setTextSize(12); note.setTextColor(look.soft);
    note.setText(L.t("Кто с кем говорит, где, о чём договорились, имена — с этим перевод точнее. "
               + "Вписанное вами автоматика не меняет; пустое поле вернёт ей память."));
    box.addView(note);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Память разговора")).setView(box)
        .setPositiveButton(L.t("сохранить"), (d, w) -> { svc.setMemoByUser(in.getText().toString()); refreshHint(); })
        .setNegativeButton(L.t("отмена"), null).show();
  }
  /** Имена собственные из облачного ответа — кандидаты в свои слова. Сами не добавляются:
   *  ложное имя в списке подменяет обычные слова, а промах безобиден. */
  void namesDialog(final java.util.List<String[]> names) {
    if (names == null || names.isEmpty() || svc == null) return;
    final String[] rows = new String[names.size()]; final boolean[] sel = new boolean[names.size()];
    for (int i = 0; i < rows.length; i++) { rows[i] = names.get(i)[0] + " ↔ " + names.get(i)[1]; sel[i] = true; }
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Добавить в свои слова?"))
        .setMultiChoiceItems(rows, sel, (d, w, on) -> sel[w] = on)
        .setPositiveButton(L.t("добавить"), (d, w) -> {
          int n = 0;
          for (int i = 0; i < rows.length; i++) {
            final String pt = names.get(i)[0];
            svc.pendingNames.removeIf(x -> x[0].equalsIgnoreCase(pt));
            if (sel[i]) { svc.addWord(pt + " = " + names.get(i)[1]); n++; }
          }
          onLog("📝 добавлено имён: " + n);
        })
        .setNegativeButton(L.t("не сейчас"), null).show();
  }

  /** Реплика на экране заново — после удаления последней. */
  void showLastTurn() {
    if (svc == null || svc.chats == null) return;
    String[] t = svc.chats.turn(svc.chats.size() - 1);
    if (t == null) { showBig("—", "pt2ru", false); smallRu.setText(""); setWho(null); return; }
    boolean srcPt = t[0].startsWith("pt"), photo = Chats.PHOTO.equals(t[8]), voice = Chats.VOICE.equals(t[8]);
    if (srcPt && !t[11].isEmpty() && RepeatAsk.recent(Long.parseLong(t[11]), System.currentTimeMillis())) {
      showAsked(t[1], WordConf.unpack(t[10])); setWho(t[0]); refreshAgain(); return;
    }
    String pre = photo ? "📷 " : voice ? "🎙 " : "", big = pre + (srcPt ? t[1] : t[2]);
    int[] dz = WordConf.unpack(t[10]);
    setDoubt(srcPt, big, dz, pre.length());
    showBig(big, t[0], !t[4].isEmpty()); smallRu.setText(srcPt ? t[2] : doubtful(t[1], dz, 0));
    setWho(t[0]); refreshAgain();
  }

  final java.util.List<String[]> histRows = new java.util.ArrayList<>();

  /** Реплики разговора, свежие сверху. Верхняя строка экрана показывает последнюю крупно,
   *  поэтому в списке её нет — иначе одно и то же читается дважды.
   *
   *  Реплики — карточками: собеседник слева, вы справа, как в переписке. Раньше строки шли одна
   *  под другой одинаково, и кто что сказал, было не видно. Нажимается вся карточка — меню
   *  реплики; значок «•••» больше не нужен: карточка сама видна как нажимаемая. */
  void refreshHist() {
    if (svc == null || svc.chats == null || histList == null) return;
    java.util.List<String[]> all = svc.chats.all();
    histRows.clear();
    for (int k = all.size() - 2; k >= 0; k--) histRows.add(all.get(k));
    final int maxW = Math.round(getResources().getDisplayMetrics().widthPixels * 0.80f);
    histList.setAdapter(new ArrayAdapter<String[]>(this, 0, histRows) {
      @Override public View getView(int pos, View cv, ViewGroup parent) {
        String[] t = getItem(pos);
        // Справа — владелец телефона: его русская речь, снимки и набранное; слева — португальская речь.
        // Голосовое из мессенджера — слева, как речь собеседника, на каком бы языке оно ни было.
        boolean srcPt = t[0].startsWith("pt"), photo = Chats.PHOTO.equals(t[8]), voice = Chats.VOICE.equals(t[8]),
            owner = Voices.OWNER.equals(t[7]) || photo, me = !voice && (!srcPt || owner);
        LinearLayout bub = new LinearLayout(MainActivity.this);
        bub.setOrientation(LinearLayout.VERTICAL); bub.setPadding(dp(12), dp(8), dp(12), dp(9));
        // Кто сказал — подписью цвета его голоса: в разговоре бывает и трое, и по-португальски двое.
        String lbl = svc == null || svc.chats == null || !Voices.SHOW_NUMBERS && t[7].matches("\\d{1,4}") ? ""
            : svc.chats.voices.label(owner && t[7].isEmpty() ? Voices.OWNER : t[7]);
        if (!lbl.isEmpty()) {
          TextView wl = new TextView(MainActivity.this); wl.setText(cap(lbl)); wl.setTextSize(11);
          wl.setTextColor(t[7].matches("\\d{1,4}") ? look.voice(Integer.parseInt(t[7])) : look.soft);
          wl.setPadding(0, 0, 0, dp(2)); bub.addView(wl);
        }
        android.graphics.drawable.GradientDrawable bg = round(me ? look.tint : look.card, 16, me ? 0 : look.line);
        float r = dp(16), s = dp(6);
        bg.setCornerRadii(me ? new float[]{r, r, s, s, r, r, r, r} : new float[]{s, s, r, r, r, r, r, r});
        bub.setBackground(bg);
        TextView pt = new TextView(MainActivity.this);
        String pre = photo ? "📷 " : voice ? "🎙 " : "";
        int[] dz = WordConf.unpack(t[10]);       // сомнительные слова исходника — цветом (WordConf)
        pt.setText(srcPt ? doubtful(pre + t[1], dz, pre.length()) : pre + t[2]); pt.setTextSize(Math.max(12, szRu)); pt.setTextColor(look.fg);
        pt.setMaxWidth(maxW); if (photo) pt.setMaxLines(3);
        TextView ru = new TextView(MainActivity.this);
        String mark = ("1".equals(t[4]) ? ("user".equals(t[5]) ? "  ✎" : "  ✓") : "") + (t[11].isEmpty() ? "" : "  🔁");
        ru.setText(srcPt ? t[2] + mark : doubtful(t[1] + mark, dz, 0));
        ru.setTextSize(Math.max(10, szRu - 3)); ru.setTextColor(look.dim); ru.setMaxWidth(maxW);
        bub.addView(pt); bub.addView(ru);
        LinearLayout row = new LinearLayout(MainActivity.this);
        row.setOrientation(LinearLayout.HORIZONTAL); row.setPadding(0, dp(4), 0, dp(4));
        row.setGravity(me ? Gravity.END : Gravity.START);
        row.addView(bub, new LinearLayout.LayoutParams(-2, -2));
        return row;
      }
    });
    histList.setOnItemClickListener((p, vv, pos, id) -> {
      if (pos >= histRows.size()) return;
      String[] t = histRows.get(pos);
      if (Chats.PHOTO.equals(t[8])) openPhoto(Integer.parseInt(t[3]));      // снимок — перевод поверх фото, меню — долгим нажатием
      else editTurn(Integer.parseInt(t[3]), t[1]);
    });
    histList.setOnItemLongClickListener((p, vv, pos, id) -> {   // прежний жест оставлен: к нему привыкли
      if (pos >= histRows.size()) return false;
      editTurn(Integer.parseInt(histRows.get(pos)[3]), histRows.get(pos)[1]);
      return true;
    });
  }

  void editTurn(int idx, String text) { turnMenu(idx); }

  /** Меню реплики. Правятся только реплики владельца на его языке (ru2pt): распознавание исказило
   *  сказанное по-русски, а фразу отдают собеседнику читать или читают вслух сами. Реплики
   *  собеседника — произнести ещё раз, удалить, перенести. */
  void turnMenu(final int idx) {
    if (svc == null || svc.chats == null) return;
    final String[] t = svc.chats.turn(idx); if (t == null) return;
    final boolean mine = t[0].startsWith("ru"), photo = Chats.PHOTO.equals(t[8]);
    final java.util.List<String> items = new java.util.ArrayList<>();
    if (photo) items.add(L.t("Показать снимок"));
    if (mine) { items.add(L.t("Исправить текст")); items.add(L.t("Исправить перевод")); }
    if (svc.chats.audioOf(idx) != null) { items.add(L.t("Послушать, как сказали")); items.add(L.t("Отправить звук разработчику")); }   // живой звук собеседника, если хранится
    if (!photo && svc.mod(Modules.TTS)) items.add(L.t("Произнести ещё раз"));   // снимок не озвучивается; без модуля «Озвучка» — нечем
    items.add(L.t("Скопировать перевод")); items.add(L.t("Отправить перевод…"));
    items.add(L.t("Сообщить о переводе")); items.add(L.t("Удалить реплику")); items.add(L.t("Перенести в другой разговор"));
    String title = t[1].length() > 40 ? t[1].substring(0, 40) + "…" : t[1];
    new android.app.AlertDialog.Builder(this)
        .setTitle(title)
        .setItems(items.toArray(new String[0]), (d, w) -> {
          String it = items.get(w);
          if (it.equals(L.t("Показать снимок"))) openPhoto(idx);
          else if (it.equals(L.t("Исправить текст"))) editSource(idx, t[1]);
          else if (it.equals(L.t("Исправить перевод"))) editTranslation(idx, t[1], t[2]);
          else if (it.equals(L.t("Послушать, как сказали"))) svc.playClip(idx);
          else if (it.equals(L.t("Произнести ещё раз"))) svc.sayTurn(idx);
          else if (it.equals(L.t("Скопировать перевод"))) copyText(t[2]);
          else if (it.equals(L.t("Отправить перевод…"))) shareText(t[2]);
          else if (it.equals(L.t("Отправить звук разработчику"))) donateDialog(idx, t[1]);
          else if (it.equals(L.t("Сообщить о переводе"))) reportTurn(t[0], t[1], t[2]);
          else if (it.equals(L.t("Удалить реплику"))) { boolean wasLast = idx == svc.chats.size() - 1; if (svc.dropTurn(idx)) { refreshHist(); refreshChats(); if (wasLast) showLastTurn(); } }
          else moveTurnTo(idx);
        })
        .setNegativeButton(L.t("отмена"), null).show();
  }
  // ---- Телеметрия по согласию (Telemetry, TranslatorService.maybeSendTelemetry): владелец 15.10 — «чтобы давали
  // согласие» и «пункт „О приложении“ … отказ от ответственности, чтобы не было претензий».
  void setTele(String v) {
    if (svc != null) svc.setTelemetry(v);
    else prefs.edit().putString("telemetry", v).putLong("tele_exit_at", System.currentTimeMillis()).apply();
    Telemetry.collect = Telemetry.YES.equals(v);
    refreshTele();
  }
  void refreshTele() {
    if (swTele == null) return;
    boolean on = Telemetry.YES.equals(prefs.getString("telemetry", Telemetry.ASK));
    if (swTele.isChecked() != on) { uiSync = true; swTele.setChecked(on); uiSync = false; }
  }
  /** Спросить о статистике один раз: не на экране первой настройки и не поверх «Что нового». Закрыли, не
   *  ответив, — спросим при следующем запуске. */
  void maybeAskTelemetry() {
    if (npuAskDue()) { maybeAskNpuData(); return; }           // NPU не заработал — спросить о статистике в его окне
    if (!Telemetry.ASK.equals(prefs.getString("telemetry", Telemetry.ASK)) || screen == 4 || newsBox != null || isFinishing()) return;
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Помочь сделать Falar лучше?"))
        .setMessage(L.t("Раз в сутки Falar может отправлять разработчику анонимную статистику: модель телефона и версию Android, "
            + "сколько фраз распозналось и сколько нет, фон вокруг, какой микрофон, скорость работы и сбои. Звук, тексты разговоров "
            + "и номер телефона не уходят. Передумаете — переключатель «Статистика для разработчика» в настройках."))
        .setPositiveButton(L.t("отправлять"), (d, w) -> setTele(Telemetry.YES))
        .setNegativeButton(L.t("не отправлять"), (d, w) -> setTele(Telemetry.NO))
        .setNeutralButton(L.t("подробнее"), (d, w) -> aboutDialog())
        .show();
  }
  /** MediaTek: NPU не заработал — попросить статистику (владелец 10.11: «для MEDIATEK делай предупреждение, что может
   *  не получиться, но если вы нажмёте „отправлять“, мы в новых релизах исправим»). Falar сам пробует NPU на каждой
   *  версии и прошивке; не вышло — распознаёт процессором, а причина (стадия, ошибка, сигнал и кадры падения) — в
   *  журнале и, с согласием, в статистике. Окно — раз на версию и прошивку, где NPU отказал (npu_ask), если статистика
   *  ещё не включена; не поверх первой настройки и «Что нового». Разрешили — причина этого отказа уходит сразу
   *  (teleNpuLast). */
  boolean npuAskShown;
  boolean npuAskDue() {
    TranslatorService s = svc;
    if (s == null || !Npu.mediatek() || npuAskShown || Telemetry.YES.equals(prefs.getString("telemetry", Telemetry.ASK))) return false;
    String id = s.npuId();
    return TranslatorService.npuFailWhy(prefs, id) != null && !id.equals(prefs.getString("npu_ask", ""));
  }
  void maybeAskNpuData() {
    if (!npuAskDue() || screen == 4 || newsBox != null || isFinishing()) return;
    npuAskShown = true;
    prefs.edit().putString("npu_ask", svc.npuId()).apply();
    final boolean asked = !Telemetry.ASK.equals(prefs.getString("telemetry", Telemetry.ASK));
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("NPU не заработал"))
        .setMessage(L.t("На этом телефоне распознавание на NPU не получилось. Falar распознаёт процессором, как обычно, — ничего "
            + "не потеряно. NPU MediaTek мы проверили не на всех телефонах; чтобы исправить это в новых версиях, нужна причина "
            + "сбоя. Разрешите отправлять разработчику анонимную статистику: причина войдёт в неё, звук и тексты разговоров не уходят."))
        .setPositiveButton(L.t("отправлять"), (d, w) -> { setTele(Telemetry.YES); TranslatorService t = svc; if (t != null) t.teleNpuLast(); })
        .setNegativeButton(L.t("не отправлять"), (d, w) -> { if (!asked) setTele(Telemetry.NO); })
        .show();
  }
  /** «О приложении»: что это, что уходит в интернет, отказ от ответственности, связь. */
  void aboutDialog() {
    android.content.pm.PackageInfo pi = pkg(); String myVer = pi == null ? "" : pi.versionName;
    android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder();
    b.append(L.f("Falar %s — переводчик разговора между бразильским португальским и русским. Он сделан, чтобы людям без "
        + "общего языка было проще понимать друг друга. Распознавание речи, перевод и озвучка работают на телефоне, без интернета.", myVer));
    aboutPart(b, L.t("Что уходит в интернет"), new String[]{
        L.t("• Загрузка моделей и проверка обновлений — с GitHub и Hugging Face."),
        L.t("• Облачный пересмотр — только с вашим ключом OpenRouter и после вашего согласия."),
        L.t("• Статистика для разработчика — только если вы согласились: раз в сутки модель телефона, версия Android, сколько "
            + "фраз распознано и сколько нет, фон вокруг, микрофон, скорость и сбои. Звук, тексты и номер телефона не уходят."),
        L.t("• Звук реплики — только когда вы сами нажмёте «Отправить звук разработчику» и отметите, что человек на записи "
            + "согласен. Запись получит номер: напишите его в Telegram @falar_tbot, и её удалят.")});
    aboutPart(b, L.t("Отказ от ответственности"), new String[]{
        L.t("Falar переводит автоматически и может ошибаться — в словах, числах, именах и смысле. Не полагайтесь на него там, "
            + "где ошибка опасна или дорога: у врача, в суде, в полиции, в банке, при подписании документов и в экстренных случаях — "
            + "там нужен живой переводчик."),
        L.t("Приложение предоставляется как есть, без каких-либо гарантий. Разработчик не отвечает за последствия "
            + "использования перевода и за решения, принятые на его основе."),
        L.t("Предупреждайте собеседника, что разговор переводит приложение. Храните и отправляйте звук собеседника "
            + "только с его согласия.")});
    // Сборка с NPU: в APK библиотеки Qualcomm (лицензия AI Stack) — их запреты и экспорт США (владелец 09.11: «пользоваться
    // там нельзя — мы не можем контролировать, где человек»). Без библиотек Qualcomm этой части нет.
    final boolean qnn = new java.io.File(getApplicationInfo().nativeLibraryDir, "libQnnHtp.so").exists();
    final boolean mtk = new java.io.File(getApplicationInfo().nativeLibraryDir, Npu.MTK_EP).exists();
    if (qnn) aboutPart(b, L.t("Ограничения"), new String[]{
        L.t("В Falar есть библиотеки Qualcomm для NPU. Законы США об экспорте запрещают передавать их в регионы под полным "
            + "эмбарго (в лицензии Qualcomm названы Крым, так называемые ДНР и ЛНР, Куба, Иран, КНДР и Сирия) — пользоваться "
            + "Falar там нельзя. Не используйте Falar для слежки и опознания людей.")});
    // Отпечаток голоса — что он делает и где лежит (владелец 09.11: описать в «О приложении»; модуль выключен по умолчанию)
    aboutPart(b, L.t("🎤 Отпечаток голоса"), new String[]{
        L.t("Если включить этот модуль, Falar различает голоса в разговоре, чтобы показывать, кто говорит. У голоса номер "
            + "или имя — его вписываете вы, или оно прозвучало в разговоре. Отпечатки остаются на телефоне: в интернет и "
            + "в облачную копию Google они не уходят. Выключается в «Модулях и файлах».")});
    aboutPart(b, L.t("Связь"), new String[]{
        L.t("Ошибки и идеи — «Написать разработчику» в настройках или Telegram @falar_tbot. Исходный код — github.com/Annoyt/FALAR.")});
    new android.app.AlertDialog.Builder(this).setTitle(L.t("О приложении")).setMessage(b).setPositiveButton(L.t("Понятно"), null)
        .setNeutralButton(L.t("Лицензии"), (d, w) -> licensesDialog(qnn, mtk)).show();
  }
  /** «Лицензии»: авторы и лицензии чужих частей, исходники GPL, тексты лицензий (Licenses). */
  void licensesDialog(boolean qnn, boolean mtk) {
    String text = Licenses.text(name -> {
      try (java.io.InputStream in = getAssets().open(name)) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        return new String(o.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
      } catch (java.io.IOException e) { return ""; }
    }, qnn, mtk);
    TextView tv = new TextView(this); tv.setText(text); tv.setTextIsSelectable(true); tv.setTextSize(13);
    tv.setPadding(dp(20), dp(12), dp(20), dp(12)); android.text.util.Linkify.addLinks(tv, android.text.util.Linkify.WEB_URLS);
    android.widget.ScrollView sv = new android.widget.ScrollView(this); sv.addView(tv);
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Лицензии")).setView(sv).setPositiveButton(L.t("Понятно"), null).show();
  }
  static void aboutPart(android.text.SpannableStringBuilder b, String head, String[] lines) {
    b.append("\n\n");
    int s0 = b.length(); b.append(head);
    b.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), s0, b.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    for (String l : lines) b.append("\n").append(l);
  }
  /** «Отправить звук разработчику»: запись реплики и её текст — боту, в топик «Телеметрия», только с отметкой, что
   *  человек на записи согласен. Текст можно поправить — как сказано на самом деле: такой пары (звук и верный
   *  текст) распознаванию и не хватает. В ответ — номер записи: по нему её удаляют. */
  void donateDialog(final int idx, String src) {
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(22), dp(8), dp(22), 0);
    TextView why = new TextView(this); why.setTextSize(15);
    why.setText(L.t("Запись этой реплики и её текст уйдут разработчику в Telegram, чтобы улучшить распознавание. "
        + "Поправьте текст, если распознано неверно:"));
    final EditText et = new EditText(this); et.setText(src); et.setSelection(et.getText().length());
    final CheckBox cb = new CheckBox(this); cb.setText(L.t("Человек на записи согласен, чтобы её отправили"));
    TextView note = new TextView(this); note.setTextSize(13);
    note.setText(L.t("Запись получит номер: чтобы её удалили, напишите его в Telegram @falar_tbot."));
    box.addView(why); box.addView(et); box.addView(cb); box.addView(note);
    final android.app.AlertDialog d = new android.app.AlertDialog.Builder(this).setTitle(L.t("Отправить звук разработчику")).setView(box)
        .setPositiveButton(L.t("отправить"), null).setNegativeButton(L.t("отмена"), null).show();
    final Button ok = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
    ok.setEnabled(false);
    cb.setOnCheckedChangeListener((x, on) -> ok.setEnabled(on));
    ok.setOnClickListener(x -> {
      if (svc == null) return;
      ok.setEnabled(false); cb.setEnabled(false); et.setEnabled(false); d.setTitle(L.t("Отправляю…"));
      svc.donateAudio(idx, et.getText().toString().trim(), (n, err) -> {
        d.dismiss();
        if (isFinishing()) return;
        new android.app.AlertDialog.Builder(this)
            .setTitle(n > 0 ? L.t("Звук отправлен") : L.t("Не получилось отправить"))
            .setMessage(n > 0 ? L.f("Спасибо! Номер записи: %d. Чтобы её удалили, напишите этот номер в Telegram @falar_tbot.", n) : err)
            .setPositiveButton(L.t("Понятно"), null).show();
      });
    });
  }

  /** «Сообщить о переводе»: два пути. Telegram — сообщение боту (bot/ в репозитории), его видит только
   *  разработчик, ответ приходит туда же; GitHub — открытое обсуждение по шаблону, нужен аккаунт.
   *  Своего сервера нет ни там, ни там — обычная ссылка, отправляет человек сам. Что уйдёт, написано
   *  в диалоге до того, как что-то открылось, а не после. */
  void reportTurn(final String dir, final String src, final String dst) {
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(40, 8, 40, 0);
    TextView was = new TextView(this); was.setTextSize(14);
    was.setText(src + "\n→ " + dst); box.addView(was);
    final EditText in = new EditText(this);
    in.setHint(L.t("как надо было перевести")); in.setMinLines(2); in.setTextSize(16); box.addView(in);
    TextView note = new TextView(this); note.setTextSize(12); note.setTextColor(look.soft);
    note.setText(L.t("Уйдут эта реплика, ваш вариант, версия приложения и модель телефона; остальной разговор — нет.")
               + (src.length() + dst.length() > 800 ? L.t(" Реплика длинная — уйдёт её начало.") : "")
               + L.t("\nTelegram: сообщение увидит только разработчик, ответ придёт туда же.")
               + L.t("\nGitHub: открытое обсуждение, видно всем, нужен аккаунт GitHub."));
    box.addView(note);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Сообщить о переводе")).setView(box)
        .setPositiveButton("Telegram", (d, w) -> toTelegram(Feedback.translationText(dir, src, dst, in.getText().toString().trim(), deviceLine())))
        .setNeutralButton("GitHub", (d, w) -> openLink(Feedback.githubTranslation(dir, src, dst, in.getText().toString().trim(), deviceLine())))
        .setNegativeButton(L.t("отмена"), null).show();
  }
  /** «Написать разработчику» в настройках: ошибка или идея без привязки к реплике, те же два пути. */
  void writeDev() {
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(40, 8, 40, 0);
    final RadioGroup kind = new RadioGroup(this);
    final RadioButton bug = new RadioButton(this); bug.setText(L.t("Что-то не работает")); bug.setId(View.generateViewId());
    RadioButton idea = new RadioButton(this); idea.setText(L.t("Идея или пожелание")); idea.setId(View.generateViewId());
    kind.addView(bug); kind.addView(idea); kind.check(bug.getId()); box.addView(kind);
    TextView note = new TextView(this); note.setTextSize(12); note.setTextColor(look.soft);
    note.setText(L.t("Версия приложения и модель телефона подставятся сами.")
               + L.t("\nTelegram: сообщение увидит только разработчик, ответ придёт туда же.")
               + L.t("\nGitHub: открытое обсуждение, видно всем, нужен аккаунт GitHub."));
    box.addView(note);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Написать разработчику")).setView(box)
        .setPositiveButton("Telegram", (d, w) -> toTelegram(Feedback.noteText(kind.getCheckedRadioButtonId() == bug.getId(), deviceLine())))
        .setNeutralButton("GitHub", (d, w) -> openLink(Feedback.githubNote(kind.getCheckedRadioButtonId() == bug.getId(), deviceLine())))
        .setNegativeButton(L.t("отмена"), null).show();
  }
  /** Чат с ботом обратной связи, текст уже в поле ввода. Он же — в буфере: бота, которого человек
   *  ни разу не запускал, Telegram открывает с кнопкой «Старт», и поле может оказаться пустым —
   *  тогда текст вставляют (приветствие бота говорит об этом). */
  void toTelegram(String text) {
    if (!linkDry()) try {
      ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
      if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Falar", text));
    } catch (Exception e) { onLog("буфер обмена: " + e); }
    openLink(Feedback.telegram(text));
  }
  void openLink(String url) {
    if (linkDry()) { journal("🔗 " + url); return; }
    try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); }
    catch (Exception e) { onLog("не открылось: " + e); }
  }
  /** Стенд (--es linkdry 1): ссылки обратной связи — в журнал, а не в Telegram и браузер, и буфер обмена
   *  не трогается: Telegram на стенде — владельца. Само гаснет через 15 минут — на случай, если стенд
   *  оборвался и не вернул «0», а служба держит процесс живым днями. */
  static long linkDryUntil = 0;
  static boolean linkDry() { return SystemClock.elapsedRealtime() < linkDryUntil; }
  /** В журнал службы — его читает стенд; без службы — хотя бы на экран. */
  void journal(String line) { if (svc != null) svc.log(line); else onLog(line); }
  /** «Falar 0.26.1 · Xiaomi Redmi Note 10 Pro · Android 13» — в каждое сообщение разработчику. */
  String deviceLine() {
    String ver;
    try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { ver = "?"; }
    return "Falar " + ver + " · " + Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE;
  }
  void editSource(final int idx, String src) {
    final EditText in = new EditText(this);
    in.setText(src); in.setSelection(src.length()); in.setMinLines(2); in.setTextSize(16);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Исправить сказанное")).setView(in)
        .setPositiveButton(L.t("перевести"), (d, w) -> { String x = in.getText().toString().trim(); if (!x.isEmpty() && svc != null) svc.reTranslate(idx, x); })
        .setNegativeButton(L.t("отмена"), null).show();
  }
  void editTranslation(final int idx, String src, String dst) {
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(40, 8, 40, 0);
    TextView s = new TextView(this); s.setText(src); s.setTextSize(13); s.setTextColor(look.soft); box.addView(s);
    final EditText in = new EditText(this);
    in.setText(dst); in.setSelection(dst.length()); in.setMinLines(2); in.setTextSize(16); box.addView(in);
    final CheckBox pin = new CheckBox(this); pin.setText(L.t("и запомнить как пин")); pin.setChecked(true); box.addView(pin);
    TextView note = new TextView(this); note.setTextSize(12); note.setTextColor(look.soft);
    note.setText(L.t("Пин: та же русская фраза дальше переводится этим текстом мгновенно и без сети. "
               + "Числа и имена в правке должны совпасть с исходником, иначе пин не ляжет, а правка сохранится."));
    box.addView(note);
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Исправить перевод")).setView(box)
        .setPositiveButton(L.t("сохранить"), (d, w) -> {
          final String x = in.getText().toString().trim(); final boolean p = pin.isChecked();
          if (x.isEmpty() || svc == null) return;
          new Thread(() -> { final String r = svc.fixTranslation(idx, x, p); runOnUiThread(() -> onLog(r)); }, "fixtrans").start();
        })
        .setNegativeButton(L.t("отмена"), null).show();
  }

  void moveTurnTo(int idx) {
    if (svc == null || svc.chats == null) return;
    java.util.List<String[]> l = svc.chats.list();
    final java.util.List<String> ids = new java.util.ArrayList<>();
    final java.util.List<String> names = new java.util.ArrayList<>();
    for (String[] c : l) {
      if (String.valueOf(svc.chats.current).equals(c[0])) continue;      // в себя переносить нечего
      ids.add(c[0]);
      names.add((c[2].isEmpty() ? L.t("без имени") : c[2]) + " · " + L.f("%s реплик", c[1]));
    }
    names.add(L.t("＋ в новый разговор"));
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Куда перенести"))
        .setItems(names.toArray(new String[0]), (d, w) -> {
          long to = w < ids.size() ? Long.parseLong(ids.get(w)) : System.currentTimeMillis();
          boolean wasLast = idx == svc.chats.size() - 1;
          if (svc.moveTurn(idx, to)) { refreshHist(); refreshChats(); if (wasLast) showLastTurn(); }
        })
        .setNegativeButton(L.t("отмена"), null).show();
  }

  /** Объём и отклик на нажатие. Без этого на плоской кнопке не понять, попал ли в неё палец:
   *  фон меняется на время касания, есть рамка и скругление, и телефон коротко отзывается. */
  Button style(Button b) {
    android.graphics.drawable.GradientDrawable up = new android.graphics.drawable.GradientDrawable();
    up.setColor(look.btn); up.setCornerRadius(22); up.setStroke(2, look.btnLine);
    android.graphics.drawable.GradientDrawable down = new android.graphics.drawable.GradientDrawable();
    down.setColor(Look.PLUM); down.setCornerRadius(22); down.setStroke(2, Look.DEEP);   // выбор — сливой, как на кнопке удержания, а не синим
    android.graphics.drawable.GradientDrawable off = new android.graphics.drawable.GradientDrawable();
    off.setColor(look.offBg); off.setCornerRadius(22); off.setStroke(2, look.offLine);
    android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
    sl.addState(new int[]{-android.R.attr.state_enabled}, off);
    sl.addState(new int[]{android.R.attr.state_pressed}, down);
    sl.addState(new int[]{android.R.attr.state_checked}, down);
    sl.addState(new int[]{android.R.attr.state_selected}, down);
    sl.addState(new int[]{}, up);
    b.setBackground(sl);
    b.setTextColor(new android.content.res.ColorStateList(
        new int[][]{{-android.R.attr.state_enabled}, {android.R.attr.state_pressed},
                    {android.R.attr.state_checked}, {android.R.attr.state_selected}, {}},
        new int[]{look.offText, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, look.fg}));
    b.setPadding(18, 26, 18, 26);
    b.setAllCaps(false);
    b.setHapticFeedbackEnabled(true);
    b.setStateListAnimator(null);
    b.setOnTouchListener(wrapHaptic(b));
    return b;
  }
  /** Нажатое состояние выставляем руками ТОЛЬКО для кнопок удержания: их обработчик возвращает
   *  true и съедает событие, поэтому View подсветку не ставит.
   *
   *  Обычным кнопкам это делать нельзя. View решает, был ли клик, по флагу «нажато» на отпускании,
   *  и если снять его раньше — клик не выдаётся вовсе. Один раз так и вышло: после «улучшения»
   *  перестали открываться и список разговоров, и вкладка «Система». */
  static void pressed(View v, MotionEvent e) {
    int a = e.getAction();
    if (a == MotionEvent.ACTION_DOWN) { v.setPressed(true); v.invalidate(); }
    else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) { v.setPressed(false); v.invalidate(); }
  }
  View.OnTouchListener wrapHaptic(final Button b) {
    return (v, e) -> {
      if (e.getAction() == MotionEvent.ACTION_DOWN)
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
      return false;                                  // подсветку ставит сам View
    };
  }

  void buzz() {
    View v = getWindow().getDecorView();
    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
  }

  /** 0 разговор · 1 слова · 2 настройки · 4 первый запуск · 5 модули и файлы · 6 облако · 7 журнал. «Слова» и «Настройки»
   *  открываются из панели ☰, 5–7 — из настроек. У первого запуска шапки нет — у него свой заголовок. */
  void show(int tab) {
    screen = tab;
    if (tab != 1) revStopHold();
    talkView.setVisibility(tab == 0 ? View.VISIBLE : View.GONE);
    learnView.setVisibility(tab == 1 ? View.VISIBLE : View.GONE);
    sysView.setVisibility(tab == 2 ? View.VISIBLE : View.GONE);
    if (tab == 2) micLabel();
    if (modsView != null) { modsView.setVisibility(tab == 5 ? View.VISIBLE : View.GONE); cloudView.setVisibility(tab == 6 ? View.VISIBLE : View.GONE); journalView.setVisibility(tab == 7 ? View.VISIBLE : View.GONE); }
    // Сегменты — заново у службы при каждом открытии: настройку меняют не только с этого экрана
    // (стенд, другой экран), а сегмент показывал бы прежнее до следующего запуска (test_ui_device.sh U4).
    if (tab == 2 || tab == 6) { refreshIntervals(); refreshReadGuard(); refreshVoiceWhat(); refreshAudio(); refreshTele(); }
    if (tab == 6) refreshKey(null);
    if (tab == 7 && logScroll != null) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    if (setupView != null) setupView.setVisibility(tab == 4 ? View.VISIBLE : View.GONE);
    if (appBar != null) appBar.setVisibility(tab == 4 ? View.GONE : View.VISIBLE);
    refreshAppBar();
  }

  /** Поля окна (Bars) — по видам. Шапка заходит под строку состояния: градиент до верхнего края, как
   *  на макетах. Низ каждого экрана — над полосой навигации, а его фон — до нижнего края. Экраны с
   *  полем ввода («Слова», «Облако») над клавиатурой поднимает поле снизу: окно под полосами система
   *  сама уже не сжимает. Высота, а не отступ, — чтобы прокрутка довела поле с курсором до видимого
   *  (ScrollView считает видимым и свой нижний отступ). Панель ☰ — от строки состояния до низа, затемнение
   *  — на всё окно. Экран первого запуска без шапки: сверху свой отступ, под строкой — её цвет (Bars.Bg).
   *  По бокам (вырез камеры и кнопки навигации в альбомной) — отступ всего окна. */
  void insets() {
    int t = ins[1], b = ins[3]; boolean kbd = ins[4] > b;
    pad(rootView, ins[0], 0, ins[2], 0);
    pad(appBar, 0, t, 0, 0);
    for (View s : new View[]{talkView, learnView, sysView, modsView, cloudView, journalView, setupView}) {
      boolean field = s == learnView || s == cloudView;
      pad(s, 0, s == setupView ? t : 0, 0, field && kbd ? 0 : b);
      FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) s.getLayoutParams(); int m = field && kbd ? ins[4] : 0;
      if (lp.bottomMargin != m) { lp.bottomMargin = m; s.setLayoutParams(lp); }
    }
    pad(sidePanel, 0, 0, 0, b);
    FrameLayout.LayoutParams sp = (FrameLayout.LayoutParams) sidePanel.getLayoutParams();
    if (sp.topMargin != t) { sp.topMargin = t; sidePanel.setLayoutParams(sp); }
    barsBg.top = t; barsBg.invalidateSelf();
  }
  /** Отступ поверх собственного отступа вида — того, что был до первых полей. */
  void pad(View v, int l, int t, int r, int b) {
    int[] p = pad0.get(v);
    if (p == null) pad0.put(v, p = new int[]{v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), v.getPaddingBottom()});
    v.setPadding(p[0] + l, p[1] + t, p[2] + r, p[3] + b);
  }

  /** Панель ☰: «＋ Новый разговор», разговоры (свежие сверху, галочка — перевод улучшен задним
   *  числом), внизу «Слова» и «Настройки». Лежит поверх экрана; касания под неё не проходят. */
  View buildSide() {
    LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL);
    android.graphics.drawable.GradientDrawable bg = round(look.bg, 0, 0);
    float r = dp(24); bg.setCornerRadii(new float[]{0, 0, r, r, r, r, 0, 0});
    v.setBackground(bg); v.setElevation(dp(12)); v.setClipToOutline(true); v.setClickable(true);
    LinearLayout head = new LinearLayout(this); head.setOrientation(LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL);
    head.setPadding(dp(18), dp(18), dp(18), dp(16));
    head.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
        look.night ? new int[]{0xFF4A1530, 0xFF1D0816} : new int[]{Look.PLUM, Look.DEEP}));
    ImageView logo = new ImageView(this); logo.setImageResource(app.falar.R.mipmap.ic_launcher);
    head.addView(logo, new LinearLayout.LayoutParams(dp(46), dp(46)));
    LinearLayout ht = new LinearLayout(this); ht.setOrientation(LinearLayout.VERTICAL); ht.setPadding(dp(12), 0, 0, 0);
    TextView hn = new TextView(this); hn.setText("Falar"); hn.setTextSize(20); hn.setTypeface(null, Typeface.BOLD); hn.setTextColor(0xFFFFFFFF);
    String ver; try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { ver = ""; }
    TextView hv = new TextView(this); hv.setText(ver + L.t(" · pt-BR ⇄ ru без сети")); hv.setTextSize(12.5f); hv.setTextColor(0xC0FFFFFF);
    ht.addView(hn); ht.addView(hv); head.addView(ht);
    v.addView(head);
    Button bNew = new Button(this); bNew.setAllCaps(false); bNew.setText(L.t("＋  Новый разговор")); bNew.setTextSize(15); bNew.setTypeface(null, Typeface.BOLD);
    bNew.setTextColor(0xFFFFFFFF); bNew.setStateListAnimator(null); bNew.setOnTouchListener(haptic);
    bNew.setBackground(states(round(Look.PLUM, 22, 0), round(Look.DEEP, 22, 0)));
    LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, dp(44)); np.setMargins(dp(14), dp(14), dp(14), dp(6));
    v.addView(bNew, np);
    bNew.setOnClickListener(x -> { newChat(); drawer(false); show(0); });
    TextView t = new TextView(this); t.setText(L.t("Разговоры")); t.setTextSize(12); t.setTextColor(look.soft); t.setPadding(dp(18), dp(10), dp(18), 0); v.addView(t);
    hintSide = new TextView(this); hintSide.setTextSize(11); hintSide.setTextColor(look.soft); hintSide.setPadding(dp(18), 0, dp(18), dp(4)); v.addView(hintSide);
    chatList = new ListView(this); chatList.setDivider(null);
    v.addView(chatList, new LinearLayout.LayoutParams(-1, 0, 1f));
    View div = new View(this); div.setBackgroundColor(look.line); v.addView(div, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
    TextView nWords = navRow(app.falar.R.drawable.ic_book, L.t("Слова")), nSys = navRow(app.falar.R.drawable.ic_tune, L.t("Настройки"));
    v.addView(nWords); v.addView(nSys);
    nWords.setOnClickListener(x -> { drawer(false); show(1); refreshWords(); });
    nSys.setOnClickListener(x -> { drawer(false); show(2); });
    return v;
  }
  TextView navRow(int res, String text) {
    TextView t = new TextView(this); t.setText(text); t.setTextSize(15); t.setTextColor(look.fg); t.setGravity(Gravity.CENTER_VERTICAL);
    t.setPadding(dp(18), dp(12), dp(18), dp(12)); t.setCompoundDrawablePadding(dp(14));
    android.graphics.drawable.Drawable d = icon(res, look.night ? Look.GOLD : Look.PLUM); d.setBounds(0, 0, dp(24), dp(24));
    t.setCompoundDrawables(d, null, null, null);
    t.setBackground(states(round(0, 0, 0), round(look.tint, 0, 0))); t.setClickable(true); t.setOnTouchListener(haptic);
    return t;
  }

  final java.util.List<String> chatIds = new java.util.ArrayList<>();
  final java.util.List<String> chatTitles = new java.util.ArrayList<>();
  String rowsTitle(int pos) { return pos < chatTitles.size() ? chatTitles.get(pos) : ""; }
  void refreshChats() {
    if (svc == null || svc.chats == null) return;
    java.util.List<String[]> l = svc.chats.list();
    final java.util.List<String[]> rows = new java.util.ArrayList<>();   // название, дата · реплики, улучшен, текущий
    chatIds.clear();
    chatTitles.clear();
    // Текущий разговор отмечаем: без этого не видно, в каком из них ты сидишь, и только что
    // созданный пустой ничем не отличался от старых.
    long cur = svc.chats.current;
    for (String[] c : l) {
      boolean here = String.valueOf(cur).equals(c[0]);
      boolean empty = "0".equals(c[1]);
      chatIds.add(c[0]); chatTitles.add(c[2].isEmpty() ? L.t(empty ? "новый разговор" : "без имени") : c[2]);
      String when = android.text.format.DateFormat.format("dd.MM HH:mm", Long.parseLong(c[0])).toString();
      rows.add(new String[]{c[2].isEmpty() ? L.t(empty ? "Новый разговор" : "Без имени") : c[2],
          when + " · " + (empty ? L.t("пока пусто") : L.f("%s реплик", c[1])), "1".equals(c[3]) ? "1" : "", here ? "1" : ""});
    }
    if (rows.isEmpty()) rows.add(new String[]{L.t("Пока пусто"), "", "", ""});
    hintSide.setText(chatIds.isEmpty() ? "" : L.t("долгое нажатие — переименовать или удалить"));
    chatList.setAdapter(new ArrayAdapter<String[]>(this, 0, rows) {
      @Override public View getView(int pos, View cv, ViewGroup parent) {
        String[] r = getItem(pos);
        LinearLayout row = new LinearLayout(MainActivity.this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(9), dp(16), dp(9));
        if (!r[3].isEmpty()) row.setBackgroundColor(look.tint);                // текущий — подложкой
        LinearLayout col = new LinearLayout(MainActivity.this); col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(MainActivity.this); t.setText(r[0]); t.setTextSize(15); t.setTextColor(look.fg);
        t.setSingleLine(true); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (!r[3].isEmpty()) t.setTypeface(null, Typeface.BOLD);
        TextView m = new TextView(MainActivity.this); m.setText(r[1]); m.setTextSize(12); m.setTextColor(look.soft);
        col.addView(t); if (!r[1].isEmpty()) col.addView(m);
        row.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));
        if (!r[2].isEmpty()) { ImageView ok = new ImageView(MainActivity.this); ok.setImageDrawable(icon(app.falar.R.drawable.ic_check, look.night ? Look.MINT : 0xFF1E9E77));
          row.addView(ok, new LinearLayout.LayoutParams(dp(18), dp(18))); }
        return row;
      }
    });
    chatList.setOnItemClickListener((p, vv, pos, id) -> { if (pos < chatIds.size()) openChat(Long.parseLong(chatIds.get(pos))); });
    chatList.setOnItemLongClickListener((p, vv, pos, id) -> {
      if (pos >= chatIds.size()) return false;
      final long cid = Long.parseLong(chatIds.get(pos));
      final String title = rowsTitle(pos);
      new android.app.AlertDialog.Builder(this)
          .setTitle(title)
          .setItems(new String[]{L.t("Переименовать"), L.t("Удалить")}, (d, which) -> {
            if (which == 0) renameChat(cid, title); else confirmDelete(cid, title);
          })
          .setNegativeButton(L.t("отмена"), null).show();
      return true;
    });
  }

  /** Название обычно даёт модель по содержанию разговора. Ручное переименование — на случай,
   *  когда она промахнулась; после него модель название не трогает. */
  void renameChat(long id, String was) {
    final EditText in = new EditText(this);
    in.setSingleLine(true); in.setText(was); in.setSelection(in.getText().length());
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Название разговора")).setView(in)
        .setPositiveButton(L.t("сохранить"), (d, w) -> {
          if (svc != null && svc.chats != null && svc.chats.rename(id, in.getText().toString().trim())) refreshChats();
        })
        .setNegativeButton(L.t("отмена"), null).show();
  }

  void confirmDelete(long cid, String title) {
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t("Удалить разговор?"))
        .setMessage(title + L.t("\n\nУдаление окончательное: по разговорам идёт разбор слов для заучивания, "
                  + "и удалённый из него выпадет."))
        .setPositiveButton(L.t("удалить"), (d, w) -> {
          if (svc == null || svc.chats == null) return;
          // Признак «удаляем тот, в котором сидим» снимаем ДО удаления: delete() сразу меняет
          // current на новый разговор, и сравнение после него было всегда ложным — экран
          // продолжал показывать реплики удалённого.
          boolean wasCurrent = svc.chats.current == cid;
          if (!svc.dropChat(cid)) return;
          onLog("разговор " + cid + " удалён");
          if (wasCurrent) clearTalk(L.t("Новый разговор"));
          refreshChats();
        })
        .setNegativeButton(L.t("отмена"), null).show();
  }

  /** Открыть разговор — значит продолжить его: сервис возвращает реплики в рабочую историю,
   *  а экран показывает, о чём уже говорили, с улучшённым переводом, если он посчитан.
   *
   *  Чтение с диска — в отдельном потоке: разговор на 42 реплики разбирался дважды прямо
   *  в потоке интерфейса, и по нему же открывался список. */
  void openChat(long id) {
    if (svc == null || svc.chats == null) return;
    new Thread(() -> {
      svc.openChat(id);
      final org.json.JSONObject o = svc.chats.load(id);
      runOnUiThread(() -> showChatAndGo(id, o));
    }, "openchat").start();
  }

  void showChat(long id, org.json.JSONObject o) {
    if (o == null) return;
    // Название разговора — в шапке; здесь только его состояние.
    setHint(L.t(o.optBoolean("refined", false) ? "продолжаем · перевод улучшен" : "продолжаем"));
    // Наверху всегда последняя реплика: экран разговора для того и нужен, чтобы собеседник
    // её читал. Раньше после открытия там стояло «—», и верх экрана пустовал.
    org.json.JSONArray t = o.optJSONArray("turns");
    org.json.JSONObject last = t == null || t.length() == 0 ? null : t.optJSONObject(t.length() - 1);
    if (last == null) { showBig("—", "pt2ru", false); smallRu.setText(""); setWho(null); }
    else {
      boolean srcPt = last.optString("dir", "").startsWith("pt");
      String fixed = last.optString("fixed", "");
      String dst = fixed.isEmpty() ? last.optString("dst", "") : fixed;
      int[] dz = WordConf.unpack(last.optString("doubt", ""));
      if (srcPt && RepeatAsk.recent(last.optLong("again", 0), System.currentTimeMillis())) showAsked(last.optString("src", ""), dz);
      else {
        setDoubt(srcPt, last.optString("src", ""), dz, 0);
        showBig(srcPt ? last.optString("src", "") : dst, last.optString("dir", "pt2ru"), !fixed.isEmpty());
        smallRu.setText(srcPt ? dst : doubtful(last.optString("src", ""), dz, 0));
      }
      refreshAgain();
      setWho(last.optString("dir", "pt2ru"));
    }
    refreshHist(); refreshHint();
  }

  /** Открыть разговор по нажатию в списке: то же, плюс закрыть панель и уйти на экран разговора. */
  void showChatAndGo(long id, org.json.JSONObject o) {
    showChat(id, o);
    drawer(false);
    show(0);
  }

  /** Экран разговора. Сверху — текущая реплика: кто сказал, португальский крупно, русский мелко;
   *  под ней её действия («Улучшить», «Запомнить», «⋯») или, пока она распознаётся, переводится и
   *  уточняется, — ход этого на том же месте (решение владельца 01.10: ход — в реплике). Ниже —
   *  прежние реплики карточками. Внизу док: «Снимок, текст», кнопка удержания, «Слушать» PT | RU.
   *  Режимов (ввод · удержание · слушать) и сворачивания больше нет: док занимает 76 dp, а три
   *  прежних ряда внизу — 170 dp (стенд, 30.09), и всё нужное в нём видно сразу.
   *
   *  Облако вокруг кнопки удержания расходится до трёх её радиусов — за край списка: пусть уходит
   *  под боковые кнопки дока (они рисуются поверх), а не обрезается ровной линией. Цена: экран не
   *  режет детей по краю, и всё, что прокручивается, сидит в своей режущей рамке — у прокрутки без
   *  отступов своей обрезки нет. Таких двое: крупный текст (bigClip) и список реплик (listClip).
   *  В 0.24.0 крупный текст без рамки рисовался поверх названия и списка. */
  View buildTalk() {
    FrameLayout f = new FrameLayout(this); f.setClipChildren(false);
    LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL); v.setClipChildren(false);
    f.addView(v, new FrameLayout.LayoutParams(-1, -1));

    LinearLayout rep = new LinearLayout(this); rep.setOrientation(LinearLayout.VERTICAL); rep.setPadding(dp(16), dp(12), dp(16), 0);
    whoLbl = new TextView(this); whoLbl.setTextSize(12); whoLbl.setTextColor(look.soft); whoLbl.setCompoundDrawablePadding(dp(6));
    whoLbl.setGravity(Gravity.CENTER_VERTICAL); whoLbl.setPadding(0, 0, 0, dp(4));
    rep.addView(whoLbl);
    // Крупный текст — контейнер с переносом по словам: под каждым словом транскрипция для чтения
    // вслух. Касание прячет и возвращает её.
    bigBox = new FlowLayout(this); bigBox.setClickable(true); bigBox.setLongClickable(true);
    bigBox.setOnClickListener(x -> { if (bigText.length() < 2) return; cribManual = true; cribShown = !cribShown; showBig(bigText, bigDir, bigRefined); refreshHint(); });
    // Удержание крупного текста — «читаю вслух»: транскрипция показывается на время удержания,
    // и микрофон в это время не слушает. Иначе приложение слышит, как владелец произносит
    // португальскую фразу с экрана, считает его собеседником и переводит ему её же обратно.
    bigBox.setOnLongClickListener(x -> { if (bigText.length() < 2) return false; startReading(); return true; });
    bigBox.setOnTouchListener((bv, e) -> {
      int a = e.getAction();
      if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) stopReading();
      return false;                       // касание и удержание обрабатываются своими слушателями
    });
    // Крупный текст прокручивается и не растёт выше половины экрана. Без этого длинная фраза
    // (а с транскрипцией каждое слово занимает две строки) выдавливала за нижний край список
    // реплик и кнопки внизу. В прокрутку уходит вся текущая реплика: и крупный текст, и русская
    // строка — перевод длинного монолога сам по себе занимает шесть строк.
    bigScroll = new ScrollView(this) {
      @Override protected void onMeasure(int wSpec, int hSpec) {
        int max = Math.round(getResources().getDisplayMetrics().heightPixels * 0.5f);
        super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
      }
    };
    bigScroll.setFillViewport(true);
    LinearLayout turnCol = new LinearLayout(this); turnCol.setOrientation(LinearLayout.VERTICAL);
    turnCol.addView(bigBox);
    smallRu = new TextView(this); smallRu.setTextSize(17); smallRu.setTextColor(look.dim); smallRu.setPadding(0, dp(8), 0, 0);
    turnCol.addView(smallRu);
    bigScroll.addView(turnCol);
    FrameLayout bigClip = new FrameLayout(this);                // режет прокрутку по краю — см. выше
    bigClip.addView(bigScroll, new FrameLayout.LayoutParams(-1, -2));
    rep.addView(bigClip);
    smallRu.setOnLongClickListener(x -> { if (svc == null || svc.chats == null || svc.chats.size() == 0) return false; turnMenu(svc.chats.size() - 1); return true; });

    // Действия с репликой и ход её перевода — на одном месте одной высоты: пока идёт ход, чипов нет,
    // и крупный текст не подпрыгивает, когда он начинается и кончается.
    FrameLayout act = new FrameLayout(this);
    LinearLayout chips = new LinearLayout(this); chips.setOrientation(LinearLayout.HORIZONTAL); chips.setGravity(Gravity.CENTER_VERTICAL);
    bBetter = chip(L.t("Улучшить"), app.falar.R.drawable.ic_spark); bBetter.setEnabled(false);
    bPin = chip(L.t("Запомнить"), app.falar.R.drawable.ic_pin); bPin.setEnabled(false);
    Button more = chip("", app.falar.R.drawable.ic_more); more.setPadding(dp(8), 0, 0, 0); more.setContentDescription(L.t("Меню реплики"));
    LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, dp(32)); cp.setMarginEnd(dp(8));
    bAgain = chip(L.t("Переспросить"), app.falar.R.drawable.ic_refresh); bAgain.setVisibility(View.GONE);
    bAgain.setOnClickListener(x -> askRepeat());
    chips.addView(bAgain, new LinearLayout.LayoutParams(cp));
    chips.addView(bBetter, cp);
    chips.addView(bPin, new LinearLayout.LayoutParams(cp));
    chips.addView(more, new LinearLayout.LayoutParams(dp(32), dp(32)));
    bTurn = more;
    // Меню последней реплики — видимой кнопкой «⋯»: долгое нажатие само по себе не видно, а жест
    // удержания крупного текста занят чтением вслух.
    bTurn.setOnClickListener(x -> {
      if (svc == null || svc.chats == null || svc.chats.size() == 0) return;
      int last = svc.chats.size() - 1; String[] t = svc.chats.turn(last);
      if (t != null && Chats.PHOTO.equals(t[8])) openPhoto(last); else turnMenu(last);   // снимок — сразу перевод поверх фото
    });
    chipsRow = chips;
    // Ход реплики: отрезки «распознаю · перевожу · уточняю» и подпись этапа. Стенд находит подпись
    // по id busy (test_busy_device.sh).
    LinearLayout busy = new LinearLayout(this); busy.setOrientation(LinearLayout.VERTICAL); busy.setId(app.falar.R.id.busy);
    busy.setGravity(Gravity.CENTER_VERTICAL);
    stageBar = new ProgressLine(this).colors(look.night ? Look.GOLD : Look.PLUM, Look.MINT, look.night ? Look.GOLD : Look.PLUM, look.line);
    busy.addView(stageBar, new LinearLayout.LayoutParams(-1, dp(8)));
    busyLbl = new TextView(this); busyLbl.setTextSize(12.5f); busyLbl.setTextColor(look.accent); busyLbl.setTypeface(null, Typeface.BOLD);
    busyLbl.setSingleLine(true); busyLbl.setEllipsize(android.text.TextUtils.TruncateAt.END); busyLbl.setPadding(0, dp(6), 0, 0);
    busy.addView(busyLbl);
    busy.setVisibility(View.INVISIBLE); busyRow = busy;
    act.addView(chips, new FrameLayout.LayoutParams(-1, -1));
    act.addView(busy, new FrameLayout.LayoutParams(-1, -1));
    LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-1, dp(40)); ap.topMargin = dp(10);
    rep.addView(act, ap);
    v.addView(rep);

    // «ранее»: черта, слово, черта.
    LinearLayout sep = new LinearLayout(this); sep.setOrientation(LinearLayout.HORIZONTAL); sep.setGravity(Gravity.CENTER_VERTICAL);
    sep.setPadding(dp(16), dp(6), dp(16), dp(2));
    for (int i = 0; i < 3; i++) {
      if (i == 1) { TextView s1 = new TextView(this); s1.setText(L.t("ранее")); s1.setTextSize(12); s1.setTextColor(look.soft); s1.setPadding(dp(10), 0, dp(10), 0); sep.addView(s1); }
      else { View l1 = new View(this); l1.setBackgroundColor(look.line); sep.addView(l1, new LinearLayout.LayoutParams(0, Math.max(1, dp(1)), 1f)); }
    }
    v.addView(sep);

    // Прежние реплики — список, а не сплошной текст: каждую надо уметь удалить или перенести
    // в другой разговор. Случайная фраза из комнаты иначе остаётся в контексте уточнителя
    // и в разборе слов для заучивания. Низ списка не прячется под кнопкой: она заходит на него.
    histList = new ListView(this);
    histList.setDivider(null); histList.setClipToPadding(false); histList.setPadding(dp(12), dp(2), dp(12), dp(64));
    FrameLayout listClip = new FrameLayout(this);
    listClip.addView(histList, new FrameLayout.LayoutParams(-1, -1));
    v.addView(listClip, new LinearLayout.LayoutParams(-1, 0, 1f));

    // Док: фон полупрозрачный — облако кнопки видно и под ним.
    View dockBg = new View(this);
    android.graphics.drawable.GradientDrawable db = round((look.bg & 0x00FFFFFF) | 0xDB000000, 0, 0);
    android.graphics.drawable.GradientDrawable dl = round(look.line, 0, 0);
    android.graphics.drawable.LayerDrawable dock = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{dl, db});
    dock.setLayerInset(1, 0, Math.max(1, dp(1)), 0, 0);
    dockBg.setBackground(dock);
    v.addView(dockBg, new LinearLayout.LayoutParams(-1, dp(76)));

    // Кнопка удержания — всегда в центре дока, под большим пальцем: центр на 8 dp ниже края дока
    // (док 76 dp, вид 128 dp, снизу 4 dp). Касание мимо круга кнопка отдаёт дальше.
    bMic = new MicButton(this); bMic.setEnabled(false);
    bMic.setContentDescription(L.t("Удерживайте и говорите — по-португальски или по-русски"));
    FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(dp(128), dp(128), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    mp.bottomMargin = dp(4);
    f.addView(bMic, mp);

    // Боковые кнопки дока — поверх облака кнопки.
    FrameLayout side = new FrameLayout(this);
    LinearLayout in = new LinearLayout(this); in.setOrientation(LinearLayout.VERTICAL); in.setGravity(Gravity.CENTER_HORIZONTAL);
    in.setPadding(0, dp(6), 0, 0);
    inputIcon = new ImageView(this); inputIcon.setScaleType(ImageView.ScaleType.CENTER);
    inputIcon.setImageDrawable(icon(app.falar.R.drawable.ic_camera, look.night ? Look.GOLD : Look.PLUM));
    inputIcon.setBackground(round(look.card, 22, look.line));
    in.addView(inputIcon, new LinearLayout.LayoutParams(dp(44), dp(44)));
    inputLbl = new TextView(this); inputLbl.setText(L.t("Снимок, текст")); inputLbl.setTextSize(11); inputLbl.setTextColor(look.dim);
    inputLbl.setSingleLine(true); inputLbl.setPadding(0, dp(3), 0, 0);
    in.addView(inputLbl);
    in.setClickable(true); in.setLongClickable(true); in.setOnTouchListener(haptic); in.setEnabled(false);
    in.setContentDescription(L.t("Снимок или набрать фразу"));
    bInput = in;
    side.addView(in, new FrameLayout.LayoutParams(dp(92), -1, Gravity.START));
    LinearLayout ls = new LinearLayout(this); ls.setOrientation(LinearLayout.VERTICAL); ls.setGravity(Gravity.CENTER_HORIZONTAL);
    bListen = new ListenButton(this); bListen.setEnabled(false);
    bListen.setContentDescription(L.t(LISTEN_HINT));            // её читают TalkBack и стенд (test_hearing_device.sh)
    ls.addView(bListen, new LinearLayout.LayoutParams(dp(108), dp(54)));
    TextView ll = new TextView(this); ll.setText(L.t("Слушать")); ll.setTextSize(11); ll.setTextColor(look.dim);
    ls.addView(ll);
    side.addView(ls, new FrameLayout.LayoutParams(dp(108), -1, Gravity.END));
    side.setPadding(dp(14), 0, dp(12), 0);
    f.addView(side, new FrameLayout.LayoutParams(-1, dp(76), Gravity.BOTTOM));

    // Состояние «Слушать PT» и «Слушать RU» держат прежние переключатели: на экране их больше нет,
    // их половинки — в bListen, а обработчик и синхронизация с сервисом остались как были.
    tListenPt = new ToggleButton(this); tListenRu = new ToggleButton(this);
    return f;
  }

  /** Слушание отмечается прямо на кнопке режима: его видно и когда открыт другой режим. */
  /** Подпись чувствительности: в авто — сколько она сейчас, вручную — положение ползунка. */
  void micLabel() {
    if (micLbl == null) return;
    boolean auto = cMicAuto.isChecked();
    micLbl.setText(auto ? (svc == null ? L.t("под голос") : L.f("под голос · сейчас %+.0f дБ", svc.autoDb)) : L.t("выключено — действует ползунок"));
    if (micVal != null) micVal.setText("+" + sMic.getProgress());
  }

  /** Что слушаем — на самой кнопке «Слушать»: мятные половинки PT и RU. */
  void markListen() {
    if (bListen != null) bListen.setState(svc != null && svc.listenPt, svc != null && svc.listenRu);
    meter();
  }

  /** Опрос уровня входа: 5 раз в секунду, пока слушаем и виден разговор, 10 — пока держат кнопку
   *  (кольцо следует за голосом). Сам останавливается, когда ни того, ни другого, или экран ушёл. */
  final Runnable meterTick = new Runnable() { public void run() {
    boolean listening = svc != null && (svc.listenPt || svc.listenRu), holding = svc != null && svc.recording;
    if (!resumed || (!listening && !holding)) { meterOn = false; return; }
    if (holding) bMic.setLevel(svc.levelDb, svc.liveQ);
    else if (screen == 0) bListen.setLevel(svc.levelDb, svc.liveQ, svc.liveSpeech);
    ui.postDelayed(this, holding ? 100 : 200);
  }};
  void meter() { if (!meterOn && resumed) { meterOn = true; ui.post(meterTick); } }

  static final int REQ_PHOTO = 7, REQ_AUDIO = 8;
  android.net.Uri photoUri;

  boolean cloudPhoto = false;

  void pickPhotoMenu() {
    new android.app.AlertDialog.Builder(this)
        .setTitle(cloudPhoto ? L.t("Снимок → в облако") : L.t("Снимок с текстом"))
        .setItems(new String[]{L.t("снять камерой"), L.t("из галереи")}, (d, w) -> pickPhoto(w == 0))
        .setNegativeButton(L.t("отмена"), null).show();
  }

  void pickPhoto(boolean camera) {
    try {
      if (camera) {
        android.content.ContentValues cv = new android.content.ContentValues();
        cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "at_" + System.currentTimeMillis() + ".jpg");
        cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        // Через MediaStore, а не FileProvider: FileProvider живёт в AndroidX, которого в сборке нет.
        photoUri = getContentResolver().insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        startActivityForResult(new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, photoUri), REQ_PHOTO);
      } else {
        startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
            .addCategory(Intent.CATEGORY_OPENABLE), REQ_PHOTO);
      }
    } catch (Throwable t) { onLog("📷 не вышло открыть: " + t); }
  }

  static final String K_PHOTO_URI = "photo_uri", K_PENDING = "photo_pending", K_CLOUD_PHOTO = "cloud_photo", K_PENDING_CLOUD = "photo_pending_cloud", K_SCREEN = "screen";

  /** Снимок с камеры камера пишет в общую галерею: без FileProvider (его нет без AndroidX) ей больше
   *  некуда. Копия для разговора — у нас (savePhoto), и в галерее снимок оставаться не должен: он
   *  там виден всем приложениям и не удаляется вместе с репликой, а договорились хранить снимки в
   *  приложении. Удаляется только своя запись (photoUri) — снимок, выбранный из галереи, не трогаем.
   *  Если снимок не скопировался, запись остаётся: его можно выбрать из галереи ещё раз. */
  void dropCapture(android.net.Uri u) {
    if (u == null || photoUri == null || !u.equals(photoUri)) return;
    try { getContentResolver().delete(u, null, null); } catch (Throwable t) { onLog("📷 снимок камеры в галерее не удалился: " + t); }
    photoUri = null;
  }
  /** Снимки, пришедшие раньше, чем поднялись движки (снимали во время загрузки): прочитаем в onReady по
   *  порядку. Облачный ли каждый — рядом. */
  final java.util.ArrayList<android.net.Uri> pendingPhotos = new java.util.ArrayList<>();
  final java.util.ArrayList<Boolean> pendingClouds = new java.util.ArrayList<>();

  @Override protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    if (photoUri != null) out.putString(K_PHOTO_URI, photoUri.toString());
    if (!pendingPhotos.isEmpty()) {
      java.util.ArrayList<String> pp = new java.util.ArrayList<>(); boolean[] pc = new boolean[pendingClouds.size()];
      for (android.net.Uri u : pendingPhotos) pp.add(u.toString());
      for (int k = 0; k < pc.length; k++) pc[k] = pendingClouds.get(k);
      out.putStringArrayList(K_PENDING, pp); out.putBooleanArray(K_PENDING_CLOUD, pc);
    }
    out.putBoolean(K_CLOUD_PHOTO, cloudPhoto);
    out.putInt(K_SCREEN, screen);    // пересоздание (язык надписей, тема) возвращает в тот же раздел
  }

  @Override protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_AUDIO) {
      if (res != RESULT_OK || data == null || data.getData() == null) return;
      final android.net.Uri u = data.getData(); final String type = data.getType();
      new Thread(() -> { final java.io.File f = ShareActivity.copy(this, u, type);
        runOnUiThread(() -> { if (f == null) setHint(L.t("🎙 файл не прочитался")); else voiceArrived(f.getPath(), null); }); }, "voicecopy").start();
      return;
    }
    if (req != REQ_PHOTO) return;
    if (res != RESULT_OK) {                          // пустая запись, заведённая под снимок, в галерее не нужна
      if (res != RESULT_CANCELED) onLog("📷 камера вернула отказ (" + res + ")");
      dropCapture(photoUri); return;
    }
    final android.net.Uri u = data != null && data.getData() != null ? data.getData() : photoUri;
    if (u == null) { onLog("📷 снимок не вернулся: камера не отдала файл"); return; }
    photoArrived(u, cloudPhoto);
  }
  /** Снимок пришёл (камера, галерея, стенд). Движки ещё грузятся — в очередь: снимать можно и во время
   *  загрузки (владелец 03.10), прочитаем по порядку в onReady. */
  void photoArrived(android.net.Uri u, boolean cloud) {
    if (svc == null || svc.eng == null) {
      pendingPhotos.add(u); pendingClouds.add(cloud);
      setHint(pendingPhotos.size() > 1 ? L.f("📷 снимков получено: %d — прочитаю по порядку, как загружусь", pendingPhotos.size())
                                       : L.t("📷 снимок получен — прочитаю, как загружусь"));
      journal("📷 снимок получен до загрузки приложения — ждёт движков, в очереди " + pendingPhotos.size());
      return;
    }
    handlePhoto(u, cloud);
  }

  /** Прочитать снимок u: офлайн — без спроса, облаком — с согласием на каждый снимок. */
  void handlePhoto(final android.net.Uri u, final boolean cloudPhoto) {
    if (svc == null) return;
    final boolean offline = svc.ocr != null && svc.ocr.ready() && svc.mod(Modules.OCR) && !cloudPhoto;
    if (!offline && !svc.cloudReady()) {             // читать нечем: модели снимков ещё качаются, а облака нет
      onLog(svc.mod(Modules.OCR) ? "📷 чтение снимков ещё докачивается — снимок прочитается, когда модели придут; попробуйте позже"
                                 : "📷 снимок читать нечем: включите «Чтение снимков» или «Облако» в «Системе» → «Модули»");
      return;
    }
    new Thread(() -> {
      if (offline) {                         // офлайн — без спроса: наружу ничего не уходит
        final java.io.File f = svc.chats == null ? null : savePhoto(u, svc.chats.photos());
        if (f != null) dropCapture(u);
        runOnUiThread(() -> { if (f == null) onLog("📷 снимок не прочитался"); else svc.photoRead(f); });
        return;
      }
      final byte[] jpeg = jpegOf(u);
      if (jpeg != null) dropCapture(u);
      runOnUiThread(() -> {
        if (jpeg == null) { onLog("📷 снимок не прочитался"); return; }
        // Облако — третья сторона. Спрашиваем каждый раз: на снимке может быть чужая переписка,
        // а правило проекта — разговоры остаются здесь.
        boolean noModels = svc.ocr == null || !svc.ocr.ready();
        new android.app.AlertDialog.Builder(this)
            .setTitle(L.t("Отправить снимок в облако?"))
            .setMessage((noModels ? L.t("Модели офлайн-чтения ещё не скачаны. ") : "")
                      + L.f("Снимок (%d КБ) уйдёт бесплатной модели OpenRouter — это третья сторона. "
                      + "Перевод потом считается здесь, на устройстве.", jpeg.length / 1024))
            .setPositiveButton(L.t("отправить"), (d, w) -> svc.photoText(jpeg, true))
            .setNegativeButton(L.t("отмена"), null).show();
      });
    }, "photo").start();
  }

  /** Длинная сторона снимка для офлайн-чтения. Замер на наборе вывесок (bench/ocr): при 1000 px
   *  слов прочитано на 3 пункта меньше, чем при 1280, при 800 — на 10; детектор всё равно
   *  смотрит на 960, а строки вырезаются из полного снимка. */
  static final int PHOTO_MAX = 2048;

  /** Снимок для офлайн-чтения — в каталог снимков разговоров: до PHOTO_MAX по длинной стороне,
   *  повёрнутый по EXIF (камера пишет портрет как пейзаж с пометкой, а BitmapFactory её не
   *  применяет — распознаватель читает строки только горизонтально), JPEG 90. */
  java.io.File savePhoto(android.net.Uri u, java.io.File dir) {
    try {
      android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      try (java.io.InputStream in = getContentResolver().openInputStream(u)) { android.graphics.BitmapFactory.decodeStream(in, null, o); }
      int max = Math.max(o.outWidth, o.outHeight), sz = 1;
      if (max <= 0) return null;
      while (max / (sz * 2) >= 1600) sz *= 2;           // грубо — не ниже 1600, точно — дальше матрицей
      android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options(); o2.inSampleSize = sz;
      android.graphics.Bitmap bm;
      try (java.io.InputStream in = getContentResolver().openInputStream(u)) { bm = android.graphics.BitmapFactory.decodeStream(in, null, o2); }
      if (bm == null) return null;
      bm = oriented(bm, exifRotation(u), PHOTO_MAX);
      dir.mkdirs();
      java.io.File f = new java.io.File(dir, "p" + System.currentTimeMillis() + ".jpg");
      try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) { bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out); }
      bm.recycle();
      return f;
    } catch (Throwable t) { return null; }
  }

  /** Поворот снимка по EXIF, градусы по часовой. */
  int exifRotation(android.net.Uri u) {
    try (java.io.InputStream in = getContentResolver().openInputStream(u)) {
      int o = new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL);
      return o == android.media.ExifInterface.ORIENTATION_ROTATE_90 ? 90 : o == android.media.ExifInterface.ORIENTATION_ROTATE_180 ? 180
           : o == android.media.ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
    } catch (Throwable t) { return 0; }
  }

  /** Повернуть и уменьшить до max по длинной стороне одной матрицей; исходник освобождается. */
  static android.graphics.Bitmap oriented(android.graphics.Bitmap bm, int rot, int max) {
    float k = Math.min(1f, (float) max / Math.max(bm.getWidth(), bm.getHeight()));
    if (k >= 1f && rot == 0) return bm;
    android.graphics.Matrix m = new android.graphics.Matrix(); m.postScale(k, k); m.postRotate(rot);
    android.graphics.Bitmap r = android.graphics.Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
    if (r != bm) bm.recycle();
    return r;
  }

  /** Перевод поверх снимка во весь экран (PhotoView). Касание абзаца — его оригинал и перевод
   *  текстом внизу, удержание — снимок без перевода, «✕» или «назад» — закрыть. */
  void openPhoto(int idx) {
    if (svc == null || svc.chats == null) return;
    org.json.JSONObject p = svc.chats.photo(idx);
    if (p == null) return;
    java.io.File f = new java.io.File(svc.chats.photos(), p.optString("file", ""));
    final android.graphics.Bitmap bm = f.isFile() ? android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
    if (bm == null) { onLog("📷 файла снимка нет — осталась только реплика с текстом"); return; }
    final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
    FrameLayout root = new FrameLayout(this); root.setBackgroundColor(Color.BLACK);
    // Окно во весь экран Android 15+ тоже кладёт под полосы (Bars): снимок, «✕» и подпись — между ними,
    // под полосами — чёрное, как было.
    if (Bars.edgeToEdge(d.getWindow())) Bars.listen(root, q -> root.setPadding(q[0], q[1], q[2], q[3]));
    final PhotoView pv = new PhotoView(this, bm, p.optJSONArray("blocks"));
    root.addView(pv, new FrameLayout.LayoutParams(-1, -1));
    final String tip = L.t("касание абзаца — его текст здесь · удержание — оригинал · щипок — крупнее");
    final TextView info = new TextView(this); info.setTextColor(Color.WHITE); info.setTextSize(16);
    info.setBackgroundColor(0xE0202020); info.setPadding(32, 20, 32, 28); info.setText(tip);
    info.setMaxLines(8); info.setMovementMethod(new ScrollingMovementMethod());
    root.addView(info, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    Button close = new Button(this); close.setText("✕"); close.setTextSize(20);
    close.setOnClickListener(v -> d.dismiss());
    root.addView(close, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
    pv.onPick = (src, dst) -> {
      info.scrollTo(0, 0);
      info.setText(src == null ? tip : src + "\n→ " + (dst == null || dst.isEmpty() ? L.t("(оставлено как есть: не португальский или служебное слово)") : dst));
    };
    d.setContentView(root);
    d.setOnDismissListener(x -> bm.recycle());
    d.show();
  }

  @Override public void onPhoto(long chatId, long at) {
    if (isFinishing() || isDestroyed() || svc == null || svc.chats == null || svc.chats.current != chatId) return;
    showLastTurn();
    java.util.List<String[]> all = svc.chats.all();
    for (int k = all.size() - 1; k >= 0; k--) if (all.get(k)[6].equals(String.valueOf(at))) { openPhoto(k); break; }
  }

  /** Снимок в JPEG разумного размера: 12 Мп ни распознавателю, ни каналу не нужны. */
  byte[] jpegOf(android.net.Uri u) {
    try {
      android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      try (java.io.InputStream in = getContentResolver().openInputStream(u)) { android.graphics.BitmapFactory.decodeStream(in, null, o); }
      // 1024 px и качество 75: бесплатные модели на крупном снимке отвечали словом «null»
      // и тратили на это до двух минут. Для печатного текста этого разрешения достаточно.
      int max = Math.max(o.outWidth, o.outHeight), s = 1;
      while (max / s > 1024) s *= 2;
      android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options(); o2.inSampleSize = s;
      android.graphics.Bitmap bm;
      try (java.io.InputStream in = getContentResolver().openInputStream(u)) { bm = android.graphics.BitmapFactory.decodeStream(in, null, o2); }
      if (bm == null) return null;
      bm = oriented(bm, exifRotation(u), 1024);          // облаку тоже — портрет с камеры иначе лежит на боку
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
      bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, bo);
      bm.recycle();
      return bo.toByteArray();
    } catch (Throwable t) { return null; }
  }

  /** «Слова» (прежде «Изучение»): частотные слова португальской стороны собственных разговоров.
   *  Смысл в отборе: показываем не весь словарь, а то, что уже понадобилось несколько раз.
   *
   *  Сверху — «Учу / Знаю» сегментами со счётчиками (прежде кнопка «показываю: учу») и порог
   *  «встречалось не меньше N раз» кнопками −/+ (прежде ползунок без подписи). Ниже — карточка
   *  «Повторение на слух», слова карточками, внизу — своё слово. «Очистить выученное» — в «⋯» шапки:
   *  действие редкое и необратимое. Макет — design/mockups/index.html. */
  View buildLearn() {
    LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL); v.setBackgroundColor(look.bg);
    LinearLayout top = new LinearLayout(this); top.setOrientation(LinearLayout.VERTICAL); top.setPadding(dp(12), dp(12), dp(12), dp(4));
    segKnown = rows.seg(top, new String[]{L.t("Слова"), L.t("Фразы"), L.t("Знаю")}, i -> { wordsTab = i; if (minVal != null) minVal.setText(String.valueOf(curMin())); refreshWords(); });
    segKnown.sel(0);
    LinearLayout st = new LinearLayout(this); st.setOrientation(LinearLayout.HORIZONTAL); st.setGravity(Gravity.CENTER_VERTICAL);
    st.setPadding(dp(4), dp(10), 0, 0);
    TextView a = new TextView(this); a.setText(L.t("встречалось не меньше")); a.setTextSize(13.5f); a.setTextColor(look.dim);
    st.addView(a);
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.HORIZONTAL); box.setGravity(Gravity.CENTER_VERTICAL);
    box.setBackground(rows.round(look.bg, 18, look.line));
    TextView minus = stepBtn("−"), plus = stepBtn("+");
    minVal = new TextView(this); minVal.setTextSize(15); minVal.setTypeface(null, Typeface.BOLD); minVal.setTextColor(look.fg);
    minVal.setGravity(Gravity.CENTER); minVal.setMinWidth(dp(24)); minVal.setText(String.valueOf(wordsMin));
    box.addView(minus, new LinearLayout.LayoutParams(dp(36), dp(34))); box.addView(minVal); box.addView(plus, new LinearLayout.LayoutParams(dp(36), dp(34)));
    LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2); bp.leftMargin = dp(10); bp.rightMargin = dp(10);
    st.addView(box, bp);
    TextView b = new TextView(this); b.setText(L.t("раз")); b.setTextSize(13.5f); b.setTextColor(look.dim); st.addView(b);
    top.addView(st); stepperRow = st;
    // Порог — от 1 до 10 повторов, как у прежнего ползунка.
    minus.setOnClickListener(x -> stepWords(-1));
    plus.setOnClickListener(x -> stepWords(+1));
    learnHint = new TextView(this); learnHint.setTextSize(12); learnHint.setTextColor(look.soft); learnHint.setPadding(dp(4), dp(8), dp(4), 0);
    learnHint.setText(L.t("Слова и фразы из ваших разговоров, от частых к редким")); top.addView(learnHint);
    // Метрика — одной строкой (владелец 03.10): подробности каждой попытки — в журнале.
    metricLbl = new TextView(this); metricLbl.setTextSize(12); metricLbl.setTextColor(look.soft); metricLbl.setPadding(dp(4), dp(4), dp(4), 0); top.addView(metricLbl);
    v.addView(top);
    v.addView(revCard = buildReview());
    wordList = new ListView(this); wordList.setDivider(null);
    v.addView(wordList, new LinearLayout.LayoutParams(-1, 0, 1f));
    // Свои слова — часть словаря, а не настройка приложения: имя, улица, название отеля.
    // Отсюда их видно рядом с тем, что уже выучено.
    LinearLayout rowW = new LinearLayout(this); rowW.setOrientation(LinearLayout.HORIZONTAL); rowW.setGravity(Gravity.CENTER_VERTICAL);
    rowW.setPadding(dp(12), dp(10), dp(12), dp(10));
    android.graphics.drawable.GradientDrawable top1 = rows.round(look.bg, 0, 0);
    android.graphics.drawable.LayerDrawable bar = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{rows.round(look.hair, 0, 0), top1});
    bar.setLayerInset(1, 0, Math.max(1, dp(1)), 0, 0); rowW.setBackground(bar);
    wordIn = new EditText(this); wordIn.setHint(L.t("Своё слово: отель, улица, имя")); wordIn.setSingleLine(true); wordIn.setTextSize(14.5f);
    wordIn.setBackground(rows.round(look.card, 22, look.line)); wordIn.setPadding(dp(16), dp(8), dp(16), dp(8));
    rowW.addView(wordIn, new LinearLayout.LayoutParams(0, dp(44), 1f));
    bWord = new Button(this); bWord.setText("+"); bWord.setTextSize(22); bWord.setTextColor(0xFFFFFFFF); bWord.setEnabled(false);
    bWord.setPadding(0, 0, 0, dp(2)); bWord.setStateListAnimator(null); bWord.setMinWidth(0); bWord.setMinimumWidth(0); bWord.setMinHeight(0); bWord.setMinimumHeight(0);
    android.graphics.drawable.StateListDrawable wb = new android.graphics.drawable.StateListDrawable();
    wb.addState(new int[]{-android.R.attr.state_enabled}, rows.round(look.offBg, 22, look.offLine));
    wb.addState(new int[]{android.R.attr.state_pressed}, rows.round(Look.DEEP, 22, 0));
    wb.addState(new int[]{}, rows.round(Look.PLUM, 22, 0));
    bWord.setBackground(wb); bWord.setContentDescription(L.t("Добавить своё слово"));
    LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(dp(44), dp(44)); wp.leftMargin = dp(8);
    rowW.addView(bWord, wp);
    v.addView(rowW);
    // «Очистить выученное» — из «⋯» шапки; сама кнопка на экране больше не стоит.
    bClear = new Button(this); bClear.setEnabled(false);
    return v;
  }
  /** Порог «встречалось не меньше N раз» — свой у слов (3) и у фраз (2). */
  int curMin() { return wordsTab == Screen.TAB_PHRASES ? phrasesMin : wordsMin; }
  void stepWords(int d) {
    int n = Screen.stepMin(curMin(), d);
    if (n == curMin()) return;
    if (wordsTab == Screen.TAB_PHRASES) phrasesMin = n; else wordsMin = n;
    minVal.setText(String.valueOf(n)); refreshWords();
  }
  TextView stepBtn(String t) {
    TextView x = new TextView(this); x.setText(t); x.setTextSize(19); x.setTypeface(null, Typeface.BOLD); x.setGravity(Gravity.CENTER);
    x.setTextColor(look.night ? Look.GOLD : Look.PLUM); x.setBackground(rows.press(0)); x.setClickable(true); x.setOnTouchListener(haptic);
    return x;
  }

  /** Повторение известного (решение владельца 03.10): два режима и лесенка интервалов 1 → 3 → 7 → 21 день
   *  (Learn.review). «На слух» — звучит живой кусочек того, кто это сказал (нет его — голос приложения), текст
   *  скрыт, ответ — «понял / не понял». «Вслух» — показан русский, а у слова и связки ещё фраза, где оно
   *  спрятано; человек говорит по-португальски, вердикт — цветом по распознанному. Карточка — сливовая, как
   *  шапка: свёрнутая — сколько пора повторить и «Начать», развёрнутая — само повторение. */
  View buildReview() {
    LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL);
    android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
        look.night ? new int[]{0xFF4A1530, 0xFF1D0816} : new int[]{Look.PLUM, Look.DEEP});
    g.setCornerRadius(dp(18)); card.setBackground(g); card.setPadding(dp(16), dp(14), dp(14), dp(14));
    LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2); cp.setMargins(dp(12), dp(8), dp(12), dp(6)); card.setLayoutParams(cp);
    LinearLayout head = new LinearLayout(this); head.setOrientation(LinearLayout.HORIZONTAL); head.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout ht = new LinearLayout(this); ht.setOrientation(LinearLayout.VERTICAL);
    TextView t1 = new TextView(this); t1.setText(L.t("Повторение")); t1.setTextSize(16); t1.setTypeface(null, Typeface.BOLD); t1.setTextColor(0xFFFFFFFF);
    revSub = new TextView(this); revSub.setTextSize(12.5f); revSub.setTextColor(0xCCFFFFFF);
    ht.addView(t1); ht.addView(revSub);
    head.addView(ht, new LinearLayout.LayoutParams(0, -2, 1f));
    bRevStart = cardBtn(L.t("▶  Начать"), true);
    head.addView(bRevStart, new LinearLayout.LayoutParams(-2, dp(40)));
    card.addView(head);
    LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL); v.setPadding(0, dp(12), 0, 0);
    LinearLayout m = new LinearLayout(this); m.setOrientation(LinearLayout.HORIZONTAL);
    bModeEar = cardBtn(L.t("На слух"), true); bModeSay = cardBtn(L.t("Вслух"), false);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1f); lp.rightMargin = dp(8);
    m.addView(bModeEar, lp); m.addView(bModeSay, new LinearLayout.LayoutParams(0, dp(36), 1f));
    v.addView(m);
    revStat = new TextView(this); revStat.setTextSize(12); revStat.setTextColor(0xB3FFFFFF); revStat.setPadding(0, dp(10), 0, 0); v.addView(revStat);
    revWord = new TextView(this); revWord.setTextSize(26); revWord.setTypeface(null, Typeface.BOLD); revWord.setTextColor(0xFFFFFFFF); v.addView(revWord);
    revRu = new TextView(this); revRu.setTextSize(18); revRu.setTextColor(Look.GOLD); revRu.setLineSpacing(0, 1.1f); v.addView(revRu);
    revEx = new TextView(this); revEx.setTextSize(12.5f); revEx.setTextColor(0xB3FFFFFF); revEx.setMaxLines(5); revEx.setLineSpacing(0, 1.1f); v.addView(revEx);
    LinearLayout r = new LinearLayout(this); r.setOrientation(LinearLayout.HORIZONTAL); r.setPadding(0, dp(10), 0, 0);
    bRevPlay = cardBtn(L.t("Ещё раз"), false); bRevShow = cardBtn(L.t("Показать"), false);
    bRevHold = cardBtn(L.t("Держите и говорите"), true); bRevIdk = cardBtn(L.t("Не знаю"), false);
    LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(40), 1f); lp1.rightMargin = dp(8);
    LinearLayout.LayoutParams lpH = new LinearLayout.LayoutParams(0, dp(40), 1.6f); lpH.rightMargin = dp(8);
    r.addView(bRevPlay, lp1); r.addView(bRevShow, new LinearLayout.LayoutParams(0, dp(40), 1f));
    r.addView(bRevHold, lpH); r.addView(bRevIdk, new LinearLayout.LayoutParams(0, dp(40), 1f));
    v.addView(r);
    LinearLayout r2 = new LinearLayout(this); r2.setOrientation(LinearLayout.HORIZONTAL); r2.setPadding(0, dp(8), 0, 0);
    bRevOk = cardBtn(L.t("Понял"), true); bRevNo = cardBtn(L.t("Не понял"), false);
    bRevListen = cardBtn(L.t("Послушать"), false); bRevNext = cardBtn(L.t("Дальше"), true);
    r2.addView(bRevOk, new LinearLayout.LayoutParams(lp1)); r2.addView(bRevNo, new LinearLayout.LayoutParams(0, dp(40), 1f));
    r2.addView(bRevListen, new LinearLayout.LayoutParams(lp1)); r2.addView(bRevNext, new LinearLayout.LayoutParams(0, dp(40), 1f));
    v.addView(r2);
    card.addView(v);
    reviewBox = v; reviewBox.setVisibility(View.GONE);
    bModeEar.setOnClickListener(x -> setRevMode(0));
    bModeSay.setOnClickListener(x -> setRevMode(1));
    bRevPlay.setOnClickListener(x -> revPlay());
    bRevShow.setOnClickListener(x -> reveal());
    bRevOk.setOnClickListener(x -> answer(true));
    bRevNo.setOnClickListener(x -> answer(false));
    bRevIdk.setOnClickListener(x -> { if (revCur == null) return;
      revStopHold();
      android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(revAnswered ? "" : Screen.reviewNext(false, revRecord(false)));
      if (revE != null && revC.kind != Cards.PHRASE) sb.append(sb.length() > 0 ? "\n" : "").append(revExampleText(revE, revC));
      revRu.setText(revTarget); revEx.setText(sb);
      revUi(); });
    bRevListen.setOnClickListener(x -> revPlay());
    bRevNext.setOnClickListener(x -> nextReview());
    // «Вслух»: держат, пока говорят, — как «Скажите сами» в карточке; звук распознаётся и сверяется, в разговор не идёт
    bRevHold.setOnTouchListener((vv, ev) -> {
      if (svc == null || revCur == null || revTarget == null) return false;
      if (ev.getAction() == MotionEvent.ACTION_DOWN) {
        buzz(); svc.humanTouch(); revHolding = true; bRevHold.setPressed(true); bRevHold.setText(L.t("Говорите…"));
        final String key = revCur;
        svc.practiceStart(revTarget, (res, voice) -> revHeard(key, res));
        return true;
      }
      if ((ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_CANCEL) && revHolding) {
        revHolding = false; bRevHold.setPressed(false); svc.pttStop(); return true; }
      return false;
    });
    bRevStart.setOnClickListener(x -> { revOpen = !revOpen; reviewBox.setVisibility(revOpen ? View.VISIBLE : View.GONE);
      bRevStart.setText(revOpen ? L.t("Закрыть") : L.t("▶  Начать"));
      if (revOpen) nextReview(); else revStopHold(); });
    revUi();
    return card;
  }
  /** Кнопка на сливовой карточке: золотая (главная) или белой рамкой. */
  Button cardBtn(String text, boolean gold) {
    Button b = new Button(this); b.setAllCaps(false); b.setText(text); b.setTextSize(14); b.setTypeface(null, Typeface.BOLD);
    b.setStateListAnimator(null); b.setMinHeight(0); b.setMinimumHeight(0); b.setPadding(dp(16), 0, dp(16), 0); b.setOnTouchListener(haptic);
    cardStyle(b, gold);
    return b;
  }
  void cardStyle(Button b, boolean gold) {
    android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
    sl.addState(new int[]{android.R.attr.state_pressed}, rows.round(gold ? 0xFFC99F5E : 0x33FFFFFF, 20, gold ? 0 : 0x66FFFFFF));
    sl.addState(new int[]{}, rows.round(gold ? Look.GOLD : 0, 20, gold ? 0 : 0x66FFFFFF));
    b.setBackground(sl); b.setTextColor(gold ? Look.DEEP : 0xFFFFFFFF);
  }

  /** Какие кнопки видны: «на слух» — «Ещё раз · Показать» и «Понял · Не понял»; «вслух» — «Держите и говорите ·
   *  Не знаю», после ответа — «Послушать · Дальше». */
  void revUi() {
    boolean has = revCur != null, ear = revMode == 0;
    vis(bRevPlay, has && ear); vis(bRevShow, has && ear); vis(bRevOk, has && ear); vis(bRevNo, has && ear);
    vis(bRevHold, has && !ear); vis(bRevIdk, has && !ear && !revAnswered);
    vis(bRevListen, has && !ear && revAnswered); vis(bRevNext, has && !ear && revAnswered);
    if (bRevHold != null && !revHolding) bRevHold.setText(revAnswered ? L.t("Ещё раз — держите") : L.t("Держите и говорите"));
    if (bModeEar != null) { cardStyle(bModeEar, ear); cardStyle(bModeSay, !ear); }
  }
  void setRevMode(int m) {
    if (m == revMode) return;
    revStopHold(); revMode = m; nextReview();
  }
  void revStopHold() { if (revHolding && svc != null) { revHolding = false; if (bRevHold != null) bRevHold.setPressed(false); svc.pttStop(); } }

  /** Карточки по ключу — из последнего разбора (Learn.cards). */
  java.util.Map<String, Cards.Card> cardsByKey() {
    java.util.Map<String, Cards.Card> m = new java.util.HashMap<>();
    Cards.Result r = svc == null || svc.learn == null ? null : svc.learn.cards;
    if (r != null) { for (Cards.Card c : r.words) m.put(c.key, c); for (Cards.Card c : r.phrases) m.put(c.key, c); }
    return m;
  }
  /** Пример для повторения: на слух — с живым голосом, вслух — с переводом; от раза к разу — другой, чтобы
   *  не заучить один кусочек. */
  Cards.Example revExample(Cards.Card c, long answers) {
    if (c.ex.isEmpty()) return null;
    java.util.List<Cards.Example> l = new java.util.ArrayList<>();
    for (Cards.Example e : c.ex) if (revMode == 0 ? e.live() : svc.learn.exampleRu(e) != null) l.add(e);
    if (l.isEmpty()) l = c.ex;
    return l.get((int) (answers % l.size()));
  }
  /** Что звучит и что сказать: фраза — целиком, слово — его пример (из длинного — ±3 слова), без примера — само слово. */
  static String revTargetOf(Cards.Card c, Cards.Example e) {
    return c.kind == Cards.PHRASE || e == null ? c.shown : Practice.target(e.pt, c.key);
  }

  void nextReview() {
    if (svc == null || svc.learn == null) return;
    revStopHold();
    revCur = null; revC = null; revE = null; revTarget = null; revAnswered = false;
    revWord.setTextSize(26); revRu.setText(""); revEx.setText(""); revStat.setText("");
    long now = System.currentTimeMillis();
    java.util.List<String> due = svc.learn.due(now);
    if (svc.learn.cards == null && !due.isEmpty()) {          // разбор ещё не готов — покажем, когда будет (showCards)
      revWord.setText("• • •"); revEx.setText(Screen.cardsHint(Screen.TAB_KNOWN, 0, 0, false)); revUi(); refreshRevSub(); return;
    }
    java.util.Map<String, Cards.Card> byKey = cardsByKey();
    boolean tts = svc.mod(Modules.TTS);
    int left = 0, other = 0;
    for (String k : due) {
      Cards.Card c = byKey.get(k);
      if (c == null && k.startsWith("ru:")) { other++; continue; }      // своей фразы больше нет в разговорах
      if (c == null) c = new Cards.Card(k, Cards.WORD);
      long[] st = svc.learn.statCopy(k);
      Cards.Example e = revExample(c, st == null ? 0 : st[Learn.OK] + st[Learn.FAIL]);
      boolean can = revMode == 0 ? e != null && e.live() || tts : svc.learn.cardRu(c) != null;
      if (!can) { other++; continue; }
      left++;
      if (revCur == null) { revCur = k; revC = c; revE = e; revTarget = revTargetOf(c, e); }
    }
    refreshRevSub();
    if (revCur == null) {
      if (other > 0) {
        revWord.setText(L.t("В этом режиме — всё"));
        revEx.setText(L.f("Ещё %d — %s", other, L.t(revMode == 0 ? "без звука: нет ни живой записи, ни озвучки — повторите вслух" : "без перевода: повторите на слух или подождите, пока переведётся")));
      } else {
        revWord.setText(svc.learn.known.isEmpty() ? L.t("нечего повторять") : L.t("На сегодня всё"));
        revEx.setText(revSub.getText());
      }
      revUi(); return;
    }
    revStat.setText(L.f("Осталось %d", left) + (other > 0 ? L.f(" · ещё %d — %s", other, L.t(revMode == 0 ? "вслух" : "на слух")) : "") + " · " + svc.learn.statOf(revCur));
    if (revMode == 0) {
      revWord.setText("• • •");                       // ответ закрыт: узнать надо на слух
      revEx.setText(revE != null && revE.live() ? Screen.exampleWho(true, revE.t.who, revE.t.chatName) + L.t(" · живой голос") : L.t("голос приложения"));
      if (!revNoPlay) revPlay();
    } else {
      String ru = svc.learn.cardRu(revC);
      revWord.setTextSize(revC.kind == Cards.PHRASE ? 20 : 24); revWord.setText(ru);
      String gap = revC.kind == Cards.PHRASE || revE == null ? null : Practice.gap(revTarget, revC.key);
      if (revC.kind != Cards.PHRASE && gap == null) revTarget = revC.shown;   // слова во фразе не нашлось — говорят само слово
      String exRu = revE == null || revC.kind == Cards.PHRASE ? null : svc.learn.exampleRu(revE);
      revRu.setText(gap == null ? "" : gap);
      revEx.setText((exRu == null || gap == null ? "" : exRu + "\n") + L.t(gap == null ? "Скажите по-португальски — держите кнопку, пока говорите" : "Скажите всю фразу — держите кнопку, пока говорите"));
    }
    revUi();
  }

  /** Звучит живой кусочек примера (нет его — голос приложения). */
  void revPlay() {
    if (svc == null || revCur == null) return;
    if (revE != null && revE.live()) svc.playAudio(revE.t.audio, revE.pt, revE.t.cuts, revE.sent, revE.sents);
    else if (svc.mod(Modules.TTS)) svc.sayWord(revTarget, "pt");
  }

  /** «Показать» на слух: само слово или фраза, перевод и пример, где оно прозвучало. */
  void reveal() {
    if (svc == null || svc.learn == null || revCur == null) return;
    revWord.setTextSize(revC.kind == Cards.PHRASE ? 20 : 26); revWord.setText(revC.shown);
    String ru = svc.learn.cardRu(revC);
    revRu.setText(ru == null ? "" : ru);
    revEx.setText(revE == null ? "" : revExampleText(revE, revC));
  }
  /** Пример на сливовой карточке: слово карточки — жирным и белым, ниже — перевод предложения. */
  CharSequence revExampleText(Cards.Example e, Cards.Card c) {
    android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(e.pt);
    int[] h = c.kind == Cards.PHRASE ? null : Screen.highlight(e.pt, c.key);
    if (h != null) {
      b.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), h[0], h[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      b.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFFFFF), h[0], h[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    String ru = svc.learn.exampleRu(e);
    if (ru != null) b.append("\n").append(ru);
    return b;
  }

  /** Записать ответ в лесенку; вернуть, через сколько дней спросим снова. */
  int revRecord(boolean ok) {
    long now = System.currentTimeMillis();
    svc.learn.review(revCur, ok, now);
    revAnswered = true;
    int d = Learn.daysUntil(svc.learn.dueOf(revCur), now, java.util.TimeZone.getDefault());
    journal("🔁 " + (revMode == 0 ? "на слух" : "вслух") + " «" + revC.shown + "»: " + Screen.reviewNext(ok, d));
    refreshRevSub();
    return d;
  }
  /** «На слух»: понял или нет — и сразу следующее. */
  void answer(boolean ok) {
    if (svc == null || svc.learn == null || revCur == null) return;
    if (!revAnswered) revRecord(ok);
    nextReview();
  }
  /** «Вслух»: распознанное — цветом по словам; первая попытка с ответом решает срок, следующие — упражнение. */
  void revHeard(String key, Practice.Result r) {
    if (svc == null || svc.learn == null || !key.equals(revCur) || revMode != 1) return;      // уже другая карточка или режим
    if (r == null) { revEx.setText(L.t("Не расслышал — держите кнопку, пока говорите")); revUi(); return; }
    android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(r.target);
    for (int k = 0; k < r.spans.size(); k++) {
      int[] sp = r.spans.get(k);
      b.setSpan(new android.text.style.ForegroundColorSpan(r.ok[k] ? Look.MINT : 0xFFF2867A), sp[0], sp[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      b.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), sp[0], sp[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    revRu.setText(b);
    String line = L.f("услышано: «%s»", r.heard.isEmpty() ? "…" : r.heard);
    if (!revAnswered) { boolean ok = r.keyOk(revC.kind == Cards.PHRASE ? "" : revC.key); line = Screen.reviewNext(ok, revRecord(ok)) + "\n" + line; }
    revEx.setText(line);
    revUi();
  }
  void refreshRevSub() {
    if (revSub == null || svc == null || svc.learn == null) return;
    long now = System.currentTimeMillis(), nd = svc.learn.nextDue(now);
    revSub.setText(Screen.reviewLine(svc.learn.due(now).size(), svc.learn.known.size(), nd == 0 ? 0 : Learn.daysUntil(nd, now, java.util.TimeZone.getDefault())));
  }

  /** Строка «Слов» и «Фраз» (шаг 2, разбор 03.10: «слова, вырванные из контекста, невозможно запоминать»):
   *  слово, связка или фраза крупно, сколько раз, перевод, а ниже — первый пример: кто сказал, само
   *  предложение с выделенным словом и его перевод. Значок справа: голос — есть живая запись собеседника,
   *  динамик — есть озвучка. Касание — карточка со всеми примерами, долгое — «знаю» или назад в изучение. */
  class CardRow extends ArrayAdapter<Cards.Card> {
    final boolean known, say;
    CardRow(java.util.List<Cards.Card> l, boolean known) { super(MainActivity.this, 0, l); this.known = known; say = svc != null && svc.mod(Modules.TTS); }
    @Override public View getView(int pos, View cv, ViewGroup parent) {
      Cards.Card c = getItem(pos);
      LinearLayout row = new LinearLayout(MainActivity.this); row.setOrientation(LinearLayout.HORIZONTAL);
      row.setPadding(dp(16), dp(11), dp(14), dp(11));
      android.graphics.drawable.LayerDrawable bl = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{rows.round(look.hair, 0, 0), rows.round(look.bg, 0, 0)});
      bl.setLayerInset(1, 0, 0, 0, Math.max(1, dp(1))); row.setBackground(bl);
      LinearLayout v = new LinearLayout(MainActivity.this); v.setOrientation(LinearLayout.VERTICAL);
      LinearLayout top = new LinearLayout(MainActivity.this); top.setOrientation(LinearLayout.HORIZONTAL); top.setBaselineAligned(true);
      TextView word = new TextView(MainActivity.this);
      word.setText(c.shown); word.setTextSize(c.kind == Cards.PHRASE ? 17 : 20); word.setTypeface(null, Typeface.BOLD); word.setTextColor(look.fg);
      top.addView(word, new LinearLayout.LayoutParams(0, -2, 1f));
      TextView cnt = new TextView(MainActivity.this);
      cnt.setText(known ? L.t("знаю") : c.n + "×"); cnt.setTextSize(12); cnt.setTextColor(look.soft); cnt.setPadding(dp(8), 0, 0, 0);
      top.addView(cnt);
      v.addView(top);
      String ru = svc != null && svc.learn != null ? svc.learn.cardRu(c) : null;
      TextView tr = new TextView(MainActivity.this);
      tr.setText(ru == null ? "…" : ru); tr.setTextSize(15.5f); tr.setTextColor(look.night ? Look.GOLD : Look.PLUM);
      v.addView(tr);
      if (c.kind == Cards.PHRASE && !c.voices.isEmpty()) {
        TextView vo = new TextView(MainActivity.this); vo.setText(Screen.voicesLine(c.voices)); vo.setTextSize(12); vo.setTextColor(look.soft);
        v.addView(vo);
      }
      if (!c.ex.isEmpty()) {
        Cards.Example e = c.ex.get(0);
        TextView who = new TextView(MainActivity.this); who.setTextSize(11.5f); who.setTextColor(look.soft); who.setPadding(0, dp(4), 0, 0);
        who.setText(Screen.exampleWho(e.t.heard, e.t.who, e.t.chatName));
        v.addView(who);
        TextView ex = new TextView(MainActivity.this); ex.setTextSize(13); ex.setTextColor(look.dim); ex.setLineSpacing(0, 1.1f);
        ex.setText(exampleText(e, c)); ex.setMaxLines(4); ex.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.addView(ex);
      }
      row.addView(v, new LinearLayout.LayoutParams(0, -2, 1f));
      boolean live = !c.ex.isEmpty() && c.ex.get(0).live();
      if (live || say) {
        ImageView sp = new ImageView(MainActivity.this); sp.setScaleType(ImageView.ScaleType.CENTER);
        android.graphics.drawable.Drawable d = icon(live ? app.falar.R.drawable.ic_voice : app.falar.R.drawable.ic_speaker, look.night ? Look.GOLD : Look.PLUM); d.setBounds(0, 0, dp(18), dp(18));
        sp.setImageDrawable(d); sp.setBackground(rows.round(look.card, 18, look.line));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(36), dp(36)); sl.topMargin = dp(4); sl.leftMargin = dp(10);
        row.addView(sp, sl);
      }
      return row;
    }
  }

  /** Предложение примера с выделенным словом карточки и под ним — его перевод (или «…», пока фон переводит). */
  CharSequence exampleText(Cards.Example e, Cards.Card c) {
    String ru = svc != null && svc.learn != null ? svc.learn.exampleRu(e) : null;
    android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(e.pt);
    int[] h = c.kind == Cards.PHRASE ? null : Screen.highlight(e.pt, c.key);
    if (h != null) {
      b.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), h[0], h[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      b.setSpan(new android.text.style.ForegroundColorSpan(look.fg), h[0], h[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    b.append("\n").append(ru == null ? "…" : ru);
    return b;
  }

  final java.util.List<Cards.Card> shownCards = new java.util.ArrayList<>();
  int wordsReq = 0;
  /** «Слова»: показать посчитанное и попросить пересчёт — он идёт в затишье (TranslatorService.refreshCards,
   *  правило владельца 03.10: отбор — фоном, вне активной деятельности), и экран обновится сам. */
  void refreshWords() {
    if (svc == null || svc.learn == null) { learnHint.setText(L.t("движок ещё грузится")); return; }
    showCards();
    svc.refreshCards(this::showCards);
  }
  void showCards() {
    if (svc == null || svc.learn == null) return;
    final int tab = wordsTab, min = curMin(), req = ++wordsReq;
    final Cards.Result r = svc.learn.cards;
    if (stepperRow != null) stepperRow.setVisibility(tab == Screen.TAB_KNOWN ? View.GONE : View.VISIBLE);
    final java.util.Set<String> known = new java.util.HashSet<>(svc.learn.knownList());
    java.util.List<Cards.Card> words = new java.util.ArrayList<>(), phrases = new java.util.ArrayList<>(), kn = new java.util.ArrayList<>();
    if (r != null) {
      for (Cards.Card c : r.words) if (known.contains(c.key)) kn.add(c); else if (c.n >= wordsMin) words.add(c);   // все от порога (владелец 05.11)
      for (Cards.Card c : r.phrases) if (known.contains(c.key)) kn.add(c); else if (c.n >= phrasesMin) phrases.add(c);
      java.util.Set<String> have = new java.util.HashSet<>(); for (Cards.Card c : kn) have.add(c.key);
      for (String k : known) if (!have.contains(k)) kn.add(new Cards.Card(k, Cards.WORD));   // известное, которого в разговорах больше нет
    }
    final java.util.List<Cards.Card> l = tab == Screen.TAB_PHRASES ? phrases : tab == Screen.TAB_KNOWN ? kn : words;
    if (req != wordsReq) return;
    Rows.label(segKnown, 0, L.f("Слова · %d", words.size())); Rows.label(segKnown, 1, L.f("Фразы · %d", phrases.size())); Rows.label(segKnown, 2, L.f("Знаю · %d", kn.size()));
    learnHint.setText(Screen.cardsHint(tab, l.size(), min, r != null));
    refreshMetric(); refreshRevSub();
    if (revOpen && revCur == null && r != null) nextReview();
    shownCards.clear(); shownCards.addAll(l);
    wordList.setAdapter(new CardRow(l, tab == Screen.TAB_KNOWN));
    wordList.setOnItemClickListener((p, vv, pos, id) -> { if (pos < shownCards.size()) openCard(shownCards.get(pos)); });
    wordList.setOnItemLongClickListener((p, vv, pos, id) -> {
      if (pos >= shownCards.size() || svc == null || svc.learn == null) return false;
      Cards.Card c = shownCards.get(pos); boolean was = tab == Screen.TAB_KNOWN;
      svc.learn.setKnown(c.key, !was);
      onLog(was ? "«" + c.shown + "» снова в изучении" : "«" + c.shown + "» отмечено как известное");
      showCards();
      return true;
    });
  }

  void refreshMetric() {
    if (metricLbl == null || svc == null || svc.learn == null) return;
    int[] w = svc.learn.week(System.currentTimeMillis());
    metricLbl.setText(Screen.metricLine(w[0], w[1], w[2]));
  }

  /** «Скажите сами»: слова того, что надо было сказать, — зелёные (распознано) и красные (нет), ниже — что
   *  услышал распознаватель. Не расслышал вовсе — так и сказать. */
  CharSequence practiceText(Practice.Result r) {
    if (r == null) return L.t("Не расслышал — держите кнопку, пока говорите");
    android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(r.target);
    for (int k = 0; k < r.spans.size(); k++) {
      int[] sp = r.spans.get(k);
      b.setSpan(new android.text.style.ForegroundColorSpan(r.ok[k] ? look.okFg : look.badFg), sp[0], sp[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      b.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), sp[0], sp[1], android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    b.append("\n").append(L.f("услышано: «%s»", r.heard.isEmpty() ? "…" : r.heard));
    return b;
  }

  /** Карточка: все примеры — кто сказал, предложение с выделенным словом, перевод; «Голос» играет живую
   *  запись собеседника (если реплика из нескольких предложений — пока целиком), «Озвучка» — голос
   *  приложения. Внизу — «знаю» / «снова учить». */
  void openCard(final Cards.Card c) {
    if (svc == null || svc.learn == null) return;
    final boolean known = svc.learn.known.contains(c.key), say = svc.mod(Modules.TTS);
    LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(20), dp(6), dp(20), dp(6));
    String ru = svc.learn.cardRu(c);
    TextView tr = new TextView(this); tr.setTextSize(17); tr.setTextColor(look.night ? Look.GOLD : Look.PLUM);
    tr.setText((ru == null ? "…" : ru) + (c.n > 0 ? "   · " + c.n + "×" : "")); box.addView(tr);
    if (c.kind == Cards.PHRASE && !c.voices.isEmpty()) { TextView vo = new TextView(this); vo.setTextSize(12.5f); vo.setTextColor(look.soft); vo.setText(Screen.voicesLine(c.voices)); box.addView(vo); }
    if (c.kind != Cards.PHRASE && say) {
      Button sw = chip(L.t("Произнести"), app.falar.R.drawable.ic_speaker);
      sw.setOnClickListener(x -> svc.sayWord(c.shown, "pt"));
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34)); lp.topMargin = dp(8); box.addView(sw, lp);
    }
    // «Скажите сами»: фраза — пример (из длинного предложения — кусок вокруг слова) или сама фраза карточки
    final String target = c.kind == Cards.PHRASE ? c.shown : !c.ex.isEmpty() ? Practice.target(c.ex.get(0).pt, c.key) : c.shown;
    TextView sayT = new TextView(this); sayT.setTextSize(12); sayT.setTextColor(look.soft); sayT.setPadding(0, dp(14), 0, dp(2)); sayT.setText(L.t("Скажите сами:"));
    box.addView(sayT);
    final TextView res = new TextView(this); res.setTextSize(16); res.setTextColor(look.fg); res.setLineSpacing(0, 1.1f); res.setText(target);
    box.addView(res);
    LinearLayout prow = new LinearLayout(this); prow.setOrientation(LinearLayout.HORIZONTAL); prow.setPadding(0, dp(6), 0, 0);
    final Button hold = chip(L.t("Держите и говорите"), app.falar.R.drawable.ic_mic);
    final Button mineB = chip(L.t("Вы"), app.falar.R.drawable.ic_voice), theirs = chip(L.t("Они"), c.ex.isEmpty() || !c.ex.get(0).live() ? app.falar.R.drawable.ic_speaker : app.falar.R.drawable.ic_voice);
    mineB.setVisibility(View.GONE);
    final float[][] mine = {null}; final boolean[] holding = {false};
    hold.setOnTouchListener((vv, ev) -> {
      if (ev.getAction() == MotionEvent.ACTION_DOWN) {
        buzz(); svc.humanTouch(); holding[0] = true; hold.setText(L.t("Говорите…"));
        svc.practiceStart(target, (r, voice) -> {
          hold.setText(L.t("Ещё раз — держите")); mine[0] = voice; mineB.setVisibility(voice != null && voice.length > 0 ? View.VISIBLE : View.GONE);
          res.setText(practiceText(r));
          if (r != null && svc != null && svc.learn != null) {
            boolean good = r.keyOk(c.kind == Cards.PHRASE ? "" : c.key);
            boolean first = svc.learn.recordPractice(c.key, good, System.currentTimeMillis());
            journal("🎙 «" + c.shown + "»: " + (good ? "получилось" : "не получилось") + " · распознано " + r.hits + " из " + r.total + (first ? " · первая попытка за день" : ""));
            refreshMetric();
          }
        });
        return true;
      }
      if ((ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_CANCEL) && holding[0]) { holding[0] = false; svc.pttStop(); return true; }
      return false;
    });
    mineB.setOnClickListener(x -> svc.playVoice(mine[0], 16000));
    theirs.setOnClickListener(x -> { Cards.Example e0 = c.ex.isEmpty() ? null : c.ex.get(0);
      if (e0 != null && e0.live()) svc.playAudio(e0.t.audio, e0.pt, e0.t.cuts, e0.sent, e0.sents); else if (svc.mod(Modules.TTS)) svc.sayWord(target, "pt"); });
    LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-2, dp(38)); hp.rightMargin = dp(8);
    prow.addView(hold, hp);
    LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-2, dp(38)); mp.rightMargin = dp(8);
    prow.addView(mineB, mp); prow.addView(theirs, new LinearLayout.LayoutParams(-2, dp(38)));
    box.addView(prow);
    if (c.ex.isEmpty()) { TextView no = new TextView(this); no.setText(L.t("Примеров в разговорах нет")); no.setTextColor(look.soft); no.setPadding(0, dp(12), 0, 0); box.addView(no); }
    for (final Cards.Example e : c.ex) {
      TextView who = new TextView(this); who.setTextSize(12); who.setTextColor(look.soft); who.setPadding(0, dp(14), 0, dp(2));
      boolean whole = e.live() && e.sents > 1 && Clips.range(e.t.cuts, e.sent, e.sents, 16000, Integer.MAX_VALUE) == null;
      who.setText(Screen.exampleWho(e.t.heard, e.t.who, e.t.chatName) + (whole ? L.t(" · играет вся реплика") : ""));
      box.addView(who);
      TextView ex = new TextView(this); ex.setTextSize(15); ex.setTextColor(look.dim); ex.setLineSpacing(0, 1.1f); ex.setText(exampleText(e, c));
      box.addView(ex);
      LinearLayout btns = new LinearLayout(this); btns.setOrientation(LinearLayout.HORIZONTAL); btns.setPadding(0, dp(6), 0, 0);
      if (e.live()) { Button pl = chip(L.t("Голос"), app.falar.R.drawable.ic_voice); pl.setOnClickListener(x -> svc.playAudio(e.t.audio, e.pt, e.t.cuts, e.sent, e.sents));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34)); lp.rightMargin = dp(8); btns.addView(pl, lp); }
      if (say) { Button tt = chip(L.t("Озвучка"), app.falar.R.drawable.ic_speaker); tt.setOnClickListener(x -> svc.sayWord(e.pt, "pt"));
        btns.addView(tt, new LinearLayout.LayoutParams(-2, dp(34))); }
      if (btns.getChildCount() > 0) box.addView(btns);
    }
    ScrollView sc = new ScrollView(this); sc.addView(box);
    new android.app.AlertDialog.Builder(this).setTitle(c.shown).setView(sc)
        .setOnDismissListener(d -> { if (holding[0]) { holding[0] = false; svc.pttStop(); } })   // закрыли, не отпустив кнопку
        .setPositiveButton(L.t("закрыть"), null)
        .setNeutralButton(known ? L.t("снова учить") : L.t("знаю"), (d, w) -> {
          svc.learn.setKnown(c.key, !known);
          onLog(known ? "«" + c.shown + "» снова в изучении" : "«" + c.shown + "» отмечено как известное");
          showCards();
        }).show();
  }

  /** Настройки (прежде «Система»): четыре группы на главном экране — экран разговора, микрофон и
   *  звук, перевод, приложение — и отдельные экраны для редкого: «Модули и файлы», «Облако»,
   *  «Журнал». Раньше это была одна колонка из 23 кнопок, переключателей и ползунков вперемешку с
   *  подписями: «ВКЛ/выкл» — текстом на кнопке во всю ширину, интервалы — нажатием по кругу, и
   *  других значений было не видно (стенд, 30.09). Теперь переключатель — это переключатель, а выбор
   *  из нескольких значений — сегменты. Ничего не убрано: где что теперь — в таблице макета
   *  design/mockups/index.html. Пункты модулей прячутся без модуля, как раньше. */
  View buildSys() {
    Rows r = rows;
    LinearLayout v = r.page();
    // Обновление — первой карточкой: магазина нет, и это единственное место, где видно новую версию.
    // Значок, «Falar X» и «Проверить» — одной строкой вверху карточки (владелец 15.10: «проверить обновления чуть повыше»),
    // ссылки «Что нового» и «Написать разработчику» — под ней.
    updCard = new LinearLayout(this); updCard.setOrientation(LinearLayout.HORIZONTAL); updCard.setGravity(Gravity.TOP);
    updCard.setPadding(dp(14), dp(12), dp(12), dp(12));
    ImageView ui = new ImageView(this); ui.setImageDrawable(icon(app.falar.R.drawable.ic_download, look.night ? Look.GOLD : 0xFF9A6B1F));
    LinearLayout.LayoutParams uip = new LinearLayout.LayoutParams(dp(24), dp(24)); uip.topMargin = dp(8);   // по середине кнопки высотой 40
    updCard.addView(ui, uip);
    LinearLayout ut = new LinearLayout(this); ut.setOrientation(LinearLayout.VERTICAL); ut.setPadding(dp(14), dp(9), dp(8), 0);
    updTitle = new TextView(this); updTitle.setTextSize(15.5f); updTitle.setTextColor(look.fg); updTitle.setTypeface(null, Typeface.BOLD); updTitle.setText("Falar");
    updLbl = new TextView(this); updLbl.setTextSize(12.5f); updLbl.setTextColor(look.dim);
    ut.addView(updTitle); ut.addView(updLbl);
    // «Что нового» снова: окно после обновления закрывают одним касанием, а перечитать хочется потом.
    // С номером установленной: рядом может висеть «Вышла Falar …», и без номера было бы не понять, о какой версии речь.
    TextView news = new TextView(this); news.setTextSize(12.5f); news.setTextColor(look.accent); news.setPadding(0, dp(4), 0, 0);
    String myVer; try { myVer = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { myVer = ""; }
    news.setText(L.f("Что нового в %s ›", myVer)); ut.addView(news);
    ut.setOnClickListener(x -> newsDialog(true));
    // «Написать разработчику» — здесь, под версией и её проверкой (владелец 15.10): об ошибке пишут, глядя на номер
    // версии, а внизу настроек, в «Приложении», кнопку не находили.
    TextView dev = new TextView(this); dev.setTextSize(15); dev.setTypeface(null, Typeface.BOLD); dev.setTextColor(look.accent); dev.setPadding(0, dp(10), 0, dp(2));   // крупнее «Что нового» — владелец 15.10
    dev.setText(L.t("Написать разработчику ›")); dev.setOnClickListener(x -> writeDev()); ut.addView(dev);
    updCard.addView(ut, new LinearLayout.LayoutParams(0, -2, 1f));
    bUpdate = r.button(L.t("Проверить"), false); bUpdateGo = r.button(L.t("Обновить"), true); bUpdateGo.setVisibility(View.GONE);
    updCard.addView(bUpdate, new LinearLayout.LayoutParams(-2, dp(40))); updCard.addView(bUpdateGo, new LinearLayout.LayoutParams(-2, dp(40)));
    LinearLayout.LayoutParams up = new LinearLayout.LayoutParams(-1, -2); up.topMargin = dp(12);
    v.addView(updCard, up);
    bUpdate.setOnClickListener(vv -> { if (svc != null) svc.checkUpdates(true); });
    bUpdateGo.setOnClickListener(vv -> { if (svc != null) svc.installUpdate(); });
    status = new TextView(this); status.setTextSize(12); status.setTextColor(look.soft); status.setPadding(dp(8), dp(8), dp(8), 0);
    status.setText(L.t("Запуск сервиса…")); v.addView(status);

    // ---- язык надписей (владелец 04.10): по умолчанию — как в телефоне, вручную — русский или
    // португальский. Меняются только надписи: разговор, перевод и «Слова» остаются как были.
    // Названия языков — каждое на своём языке, как в настройках Android.
    LinearLayout c0 = r.group(v, L.t("Язык"));
    r.row(c0, app.falar.R.drawable.ic_lang, L.t("Язык интерфейса"), L.t("надписи Falar; перевод разговора не меняется"), null);
    LinearLayout s0 = r.sub(c0, true);
    segUiLang = r.seg(s0, new String[]{L.t("Как в системе"), "Русский", "Português"}, i -> setUiLang(i == 0 ? "" : i == 1 ? L.RU : L.PT));   // по-русски: название языка — на нём самом
    String uc = UiLang.choice(this);
    segUiLang.sel(L.RU.equals(uc) ? 1 : L.PT.equals(uc) ? 2 : 0);

    // ---- экран разговора
    LinearLayout c1 = r.group(v, L.t("Экран разговора"));
    sizeLbl = r.value("");
    r.row(c1, app.falar.R.drawable.ic_textsize, L.t("Размер текста"), null, sizeLbl);
    LinearLayout s1 = r.sub(c1, true);
    LinearLayout prev = new LinearLayout(this); prev.setOrientation(LinearLayout.VERTICAL); prev.setBackground(r.round(look.card, 12, look.line));
    prev.setPadding(dp(12), dp(8), dp(12), dp(10));
    prevPt = new TextView(this); prevPt.setText("Quanto custa?"); prevPt.setTypeface(null, Typeface.BOLD); prevPt.setTextColor(look.fg);
    prevRu = new TextView(this); prevRu.setText("Сколько стоит?");      // по-русски: строка разговора в образце, а не надпись prevRu.setTextColor(look.dim);
    prev.addView(prevPt); prev.addView(prevRu); s1.addView(prev);
    sPt = new SeekBar(this); sPt.setMax(48); sPt.setProgress((int) szPt);
    sRu = new SeekBar(this); sRu.setMax(48); sRu.setProgress((int) szRu);
    s1.addView(sliderRow("PT", sPt)); s1.addView(sliderRow("RU", sRu));
    SeekBar.OnSeekBarChangeListener sl = new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar sb, int p, boolean u) { applySizes(); }
      public void onStartTrackingTouch(SeekBar sb) {}
      public void onStopTrackingTouch(SeekBar sb) { prefs.edit().putFloat("szPt", szPt).putFloat("szRu", szRu).apply(); }
    };
    sPt.setOnSeekBarChangeListener(sl); sRu.setOnSeekBarChangeListener(sl);
    tTranslitOther = r.sw(); tTranslitOther.setChecked(prefs.getBoolean("translit_other", false));
    r.row(c1, app.falar.R.drawable.ic_type, L.t("Транскрипция и у собеседника"), L.t("русскими буквами под словами его реплик"), tTranslitOther);
    tTranslitOther.setOnCheckedChangeListener((vv, on) -> { prefs.edit().putBoolean("translit_other", on).apply(); cribManual = false; showBig(bigText, bigDir, bigRefined); refreshHint(); });
    // Что считать чтением вслух. «Пока видно» по умолчанию не ставим: транскрипция висит на экране
    // до следующей реплики, и в этом положении ответ собеседника пропускается.
    r.row(c1, app.falar.R.drawable.ic_hush, L.t("Пока вы читаете вслух"), L.t("микрофон молчит, чтобы не перевести вас же"), null);
    LinearLayout s2 = r.sub(c1, true);
    segReadGuard = r.seg(s2, new String[]{L.t("Слушать"), L.t("Пока держу"), L.t("Пока видно")}, i -> { if (svc == null) return; svc.setReadGuard(i); refreshReadGuard(); syncGuard(); });
    r.caption(s2, L.t("«Пока держу» — пока палец на крупном тексте; «пока видно» — пока видна транскрипция."));

    // ---- микрофон и звук
    LinearLayout c2 = r.group(v, L.t("Микрофон и звук"));
    // Авто по умолчанию: одна ручка не подходит разом тихому и обычному собеседнику — +24 дБ
    // спасают тихого и портят обычного (results/2026-09-29-mic-gain.md). Ручная остаётся.
    cMicAuto = r.sw(); cMicAuto.setChecked(prefs.getBoolean("micauto", true));
    Rows.Row sens = r.row(c2, app.falar.R.drawable.ic_mic, L.t("Чувствительность — авто"), "", cMicAuto);
    micLbl = sens.sub; micLbl.setVisibility(View.VISIBLE);
    LinearLayout s3 = r.sub(c2, true);
    // Ползунок показывает то, что сервис применяет на самом деле: раньше он рисовал +0 дБ, а
    // работало сохранённое значение — настройка врала о собственном состоянии.
    sMic = new SeekBar(this); sMic.setMax(24); sMic.setProgress((int) prefs.getFloat("micgain", 0)); sMic.setEnabled(!cMicAuto.isChecked());   // 0…+24 дБ
    micVal = new TextView(this);
    s3.addView(sliderRow(L.t("вручную"), sMic, micVal));
    micLabel();
    cMicAuto.setOnCheckedChangeListener((b, on) -> {
      sMic.setEnabled(!on); micLabel();
      if (svc != null) startService(new Intent(this, TranslatorService.class).putExtra("micauto", on ? "1" : "0"));
    });
    sMic.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar sb, int p, boolean u) { micLabel(); }
      public void onStartTrackingTouch(SeekBar sb) {}
      public void onStopTrackingTouch(SeekBar sb) { if (svc != null) startService(new Intent(MainActivity.this, TranslatorService.class)
          .putExtra("micgain", String.valueOf(sb.getProgress()))); }
    });
    r.row(c2, app.falar.R.drawable.ic_phones, L.t("Микрофон"), null, null);
    LinearLayout s4 = r.sub(c2, true);
    segMicSrc = r.seg(s4, new String[]{L.t("Телефона"), L.t("Наушников")}, i -> {
      if (i == 0) { startService(new Intent(this, TranslatorService.class).putExtra("micsrc", "builtin")); return; }
      new android.app.AlertDialog.Builder(this)
          .setTitle(L.t("Микрофон наушников?"))
          .setMessage(L.t("Наушники берут звук по профилю гарнитуры, и тогда вывод в них падает "
                    + "до телефонного качества. Годится, если телефон в кармане, а собеседник рядом с вами."))
          .setPositiveButton(L.t("включить"), (d, w) -> startService(new Intent(this, TranslatorService.class).putExtra("micsrc", "headset")))
          .setNegativeButton(L.t("отмена"), (d, w) -> segMicSrc.sel(0))
          .setOnCancelListener(d -> segMicSrc.sel(0))   // «назад» тоже отмена, иначе выбор врёт
          .show();
    });
    segMicSrc.sel("headset".equals(prefs.getString("micsrc", "builtin")) ? 1 : 0);
    // Пауза до озвучки. Перевод готовится сразу и сразу виден на экране — ждёт только голос,
    // иначе на длинном монологе перевод начинает звучать собеседнику в лицо посреди фразы.
    ttsBox = r.part(c2);
    // Голоса — синтез телефона (SysTts, с 0.38.0): какой голос у каждого языка, скачать недостающий
    rowVoices = r.nav(ttsBox, app.falar.R.drawable.ic_voice, L.t("Голоса"), "", x -> voicesDialog());
    rowVoices.sub.setVisibility(View.VISIBLE);
    // Скорость речи — своя у каждого языка (владелец 10.11: «от 0.5 до 2х»); отпустили ползунок — пробная фраза
    r.row(ttsBox, app.falar.R.drawable.ic_speaker, L.t("Скорость речи"), L.t("у каждого языка своя, от 0,5× до 2×"), null);
    LinearLayout sSp = r.sub(ttsBox, true);
    speedRu = new TextView(this); sSpeedRu = speedBar("ru", speedRu); sSp.addView(sliderRow("RU", sSpeedRu, speedRu));
    speedPt = new TextView(this); sSpeedPt = speedBar("pt", speedPt); sSp.addView(sliderRow("PT", sSpeedPt, speedPt));
    int hold = prefs.getInt("hold", 1500);
    holdLbl = r.value(holdText(hold));
    r.row(ttsBox, app.falar.R.drawable.ic_speaker, L.t("Пауза до озвучки"), L.t("перевод виден сразу, голос ждёт тишины"), holdLbl);
    LinearLayout s5 = r.sub(ttsBox, true);
    sHold = new SeekBar(this); sHold.setMax(24); sHold.setProgress(hold / 250); s5.addView(sHold);   // 0…6,0 с шагом 0,25
    sHold.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar sb, int p, boolean u) { holdLbl.setText(holdText(p * 250)); }
      public void onStartTrackingTouch(SeekBar sb) {}
      public void onStopTrackingTouch(SeekBar sb) {
        prefs.edit().putInt("hold", sb.getProgress() * 250).apply();
        startService(new Intent(MainActivity.this, TranslatorService.class).putExtra("hold", String.valueOf(sb.getProgress() * 250)));
      }
    });
    // Что озвучивать. Куда звучит, решает Android: пока подключены наушники, весь звук идёт в них,
    // и португальский в динамик отдельно не вывести (results/2026-09-13-headphones.md). Поэтому
    // выбор — какой язык звучит; «Авто» в наушниках озвучивает только русский.
    r.row(ttsBox, app.falar.R.drawable.ic_speaker, L.t("Что озвучивать"), L.t("RU — перевод вам, PT — собеседнику"), null);
    LinearLayout s7 = r.sub(ttsBox, true);
    segVoiceWhat = r.seg(s7, L.t(VoiceOut.LABELS), i -> { if (svc == null) return; svc.setVoiceWhat(i); refreshVoiceWhat(); });
    r.caption(s7, L.t("«Авто»: в наушниках — только русский, через динамик — оба. Португальский в ваших наушниках собеседник не услышит, он читает крупный текст."));
    // Звук собеседников (решение владельца 03.10): португальская речь собеседника остаётся в разговоре на
    // телефоне — реплику можно переслушать, а «Слова» покажут живой голос. По умолчанию выключено:
    // приложение не копит молча записи окружающих. В облачную копию не попадает (правила в манифесте).
    cKeepAudio = r.sw(); cKeepAudio.setChecked(prefs.getBoolean("keep_audio", false));
    Rows.Row ka = r.row(c2, app.falar.R.drawable.ic_voice, L.t("Хранить звук собеседников"), "", cKeepAudio);
    audioLbl = ka.sub; audioLbl.setVisibility(View.VISIBLE);
    cKeepAudio.setOnCheckedChangeListener((b, on) -> {
      if (svc == null) { prefs.edit().putBoolean("keep_audio", on).apply(); return; }
      if (svc.keepAudio != on) svc.setKeepAudio(on);
      refreshAudio();
    });
    LinearLayout s8 = r.sub(c2, true);
    r.caption(s8, L.t("Португальская речь собеседника остаётся в разговоре на этом телефоне: реплику можно переслушать из её меню. Удаляется вместе с разговором и в облачную копию не попадает."));
    r.nav(c2, app.falar.R.drawable.ic_trash, L.t("Удалить звук, оставить текст"), null, x -> dropAudioAsk());

    // ---- перевод
    LinearLayout c3 = r.group(v, L.t("Перевод"));
    // Быстрее или точнее: «точнее» перебирает четыре варианта фразы и берёт лучший. На Redmi — на 0,04–0,05 с
    // дольше на фразу, перевод лучше в обе стороны (results/2026-10-03-mt-beam.md). По умолчанию «точнее».
    r.row(c3, app.falar.R.drawable.ic_tune, L.t("Перевод фраз"), L.t("сразу первый вариант или лучший из нескольких"), null);
    LinearLayout s9 = r.sub(c3, true);
    segMtPrefer = r.seg(s9, new String[]{L.t("Быстрее"), L.t("Точнее")}, i -> { if (svc == null) return; svc.setMtQuality(i == 1); refreshIntervals(); });
    r.caption(s9, L.t("«Точнее» — Falar сравнивает четыре варианта фразы: перевод заметно лучше примерно у каждой десятой, ждать чуть дольше."));
    llmBox = r.part(c3);
    tCtx = r.sw(); tCtx.setEnabled(false);
    r.row(llmBox, app.falar.R.drawable.ic_wand, L.t("Уточнитель в фоне"), L.t("переводит заново с учётом разговора"), tCtx);
    r.row(llmBox, app.falar.R.drawable.ic_refresh, L.t("Разбор контекста"), L.t("как часто уточнитель пересматривает реплики"), null);
    LinearLayout s6 = r.sub(llmBox, true);
    final int[] refVals = {0, 1, 3, 10};
    segRefine = r.seg(s6, new String[]{L.t("По кнопке"), "1", "3", "10"}, i -> { if (svc == null) return; svc.setRefineEvery(refVals[i]); refreshIntervals(); });
    r.caption(s6, L.t("реплик между разборами"));
    // Уточнять до озвучки (RefineVoice, владелец 10.11): при «Точнее» голос выбранного языка ждёт уточнитель до 3 с.
    // По умолчанию PT: на ваших разговорах уточнитель переводит лучше по-португальски, по-русски — так же.
    rvBox = r.part(llmBox);
    r.row(rvBox, app.falar.R.drawable.ic_speaker, L.t("Уточнять до озвучки"), L.t("при «Точнее» голос ждёт уточнитель до 3 с"), null);
    LinearLayout sRv = r.sub(rvBox, true);
    segRefineVoice = r.seg(sRv, new String[]{"PT", "RU", L.t("Оба")}, i -> { if (svc == null) return; svc.setRefineVoice(RefineVoice.KEYS[i]); refreshIntervals(); });
    r.caption(sRv, L.t("PT — собеседнику, RU — вам. Не успел за 3 с — звучит перевод фразы, уточнённый текст появится чуть позже."));
    cloudBox = r.part(c3);
    rowCloud = r.nav(cloudBox, app.falar.R.drawable.ic_cloud, L.t("Облако"), "", x -> show(6));

    // ---- экспериментальное: новое, что включают по желанию. «Переспросить» (владелец 01.11) по умолчанию выключено.
    LinearLayout c5 = r.group(v, L.t("Экспериментальное"));
    Switch swAgain = r.sw(); swAgain.setChecked(prefs.getBoolean(RepeatAsk.PREF, false));
    r.row(c5, app.falar.R.drawable.ic_refresh, L.t("Переспросить"),
        L.t("кнопка под репликой собеседника, когда Falar не уверен в словах: просит повторить по-португальски"), swAgain);
    swAgain.setOnCheckedChangeListener((b, on) -> { prefs.edit().putBoolean(RepeatAsk.PREF, on).apply(); refreshAgain(); });
    // Распознавание на NPU (Npu; владелец 09.11 — по умолчанию включено там, где NPU есть). Совет Qualcomm не применять
    // их библиотеки для биометрии и обучения — коротко здесь, подробно в «О приложении» → «Лицензии».
    // MediaTek (POCO X7 Pro 10.11): та же скорость, что у процессора, но в 4,5 раза меньше энергии на фразу и без
    // нагрева, качество — как у fp32 — строка только в сборке с дополнением NeuroPilot (MTK=1).
    // Строка — только там, где NPU возможен: сборка с библиотеками этого чипа и чип проверен (Npu.unsupported); в обычной
    // сборке и на непроверенном чипе переключатель ничего бы не менял.
    if (Npu.unsupported(Npu.chip(), Npu.socModel(), new java.io.File(getApplicationInfo().nativeLibraryDir)) == null) {
      Switch swNpu = r.sw(); swNpu.setChecked(prefs.getBoolean(Npu.PREF, true));
      r.row(c5, app.falar.R.drawable.ic_spark, L.t("Распознавание на NPU"), Npu.snapdragon()
          ? L.t("быстрее на Snapdragon · Qualcomm не советует для биометрии и обучения")
          : L.t("на MediaTek: меньше расход батареи и нагрев · может не заработать — включите «Статистику для разработчика», и мы исправим это в новых версиях"), swNpu);
      swNpu.setOnCheckedChangeListener((b, on) -> { prefs.edit().putBoolean(Npu.PREF, on).apply(); if (svc != null) svc.setNpu(on); });
    }

    // ---- приложение
    LinearLayout c4 = r.group(v, L.t("Приложение"));
    rowMods = r.nav(c4, app.falar.R.drawable.ic_scan, L.t("Модули и файлы"), "", x -> { show(5); refreshModules(); refreshModels(); });
    rowLog = r.nav(c4, app.falar.R.drawable.ic_list, L.t("Журнал"), "", x -> show(7));
    logLast = rowLog.sub; logLast.setVisibility(View.VISIBLE); logLast.setSingleLine(true); logLast.setEllipsize(android.text.TextUtils.TruncateAt.END);
    // Статистика разработчику — только по согласию (окно согласия или здесь); что уходит — «О приложении».
    swTele = r.sw(); swTele.setChecked(Telemetry.YES.equals(prefs.getString("telemetry", Telemetry.ASK)));
    r.row(c4, app.falar.R.drawable.ic_chart, L.t("Статистика для разработчика"),
        L.t("анонимно: телефон, Android, как распознаётся речь — без звука и текстов"), swTele);
    swTele.setOnCheckedChangeListener((b, on) -> { if (!uiSync) setTele(on ? Telemetry.YES : Telemetry.NO); });
    r.nav(c4, app.falar.R.drawable.ic_info, L.t("О приложении"), L.t("что отправляет Falar, отказ от ответственности"), x -> aboutDialog());

    ScrollView outer = new ScrollView(this); outer.setBackgroundColor(look.page); outer.addView(v);
    return outer;
  }

  /** Ползунок скорости речи языка: 0,5–2× с шагом 0,1 (TtsVoices.speedAt). Отпустили — служба запоминает скорость и
   *  говорит пробную фразу; шаги без касания (TalkBack, клавиши) — через 0,7 с после последнего. Пока шаг ждёт,
   *  ползунок помечен (tag) — refreshVoices его не трогает. */
  SeekBar speedBar(String lang, TextView val) {
    final SeekBar sb = new SeekBar(this); sb.setMax(TtsVoices.SPEED_STEPS);
    float x = svc != null ? svc.ttsSpeed(lang) : TtsVoices.speed(prefs.getFloat("tts_speed_" + lang, 1f));
    sb.setProgress(TtsVoices.speedPos(x)); val.setText(TtsVoices.speedLabel(x));
    sb.setContentDescription("ru".equals(lang) ? L.t("Скорость речи: русский") : L.t("Скорость речи: португальский"));
    final Runnable apply = () -> {
      sb.setTag(null); float v = TtsVoices.speedAt(sb.getProgress());
      if (svc != null) svc.setTtsSpeed(lang, v); else prefs.edit().putFloat("tts_speed_" + lang, v).apply();
    };
    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      boolean drag;
      public void onProgressChanged(SeekBar b, int p, boolean user) {
        val.setText(TtsVoices.speedLabel(TtsVoices.speedAt(p)));
        if (user && !drag) { b.setTag(Boolean.TRUE); b.removeCallbacks(apply); b.postDelayed(apply, 700); }
      }
      public void onStartTrackingTouch(SeekBar b) { drag = true; b.setTag(Boolean.TRUE); b.removeCallbacks(apply); }
      public void onStopTrackingTouch(SeekBar b) { drag = false; apply.run(); }
    });
    return sb;
  }
  /** Ползунок скорости — как у службы (её могли сменить стендом или до загрузки синтеза). */
  void syncSpeed(SeekBar sb, TextView val, String lang) {
    if (sb == null || svc == null || sb.getTag() != null) return;
    float x = svc.ttsSpeed(lang); int p = TtsVoices.speedPos(x);
    if (sb.getProgress() != p) sb.setProgress(p);
    val.setText(TtsVoices.speedLabel(x));
  }

  /** Ползунок с подписью слева и значением справа. */
  View sliderRow(String label, SeekBar sb) { return sliderRow(label, sb, null); }
  View sliderRow(String label, SeekBar sb, TextView val) {
    LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
    row.setPadding(0, dp(6), 0, 0);
    TextView l = new TextView(this); l.setText(label); l.setTextSize(13); l.setTextColor(look.dim); l.setMinWidth(dp(36));
    row.addView(l);
    row.addView(sb, new LinearLayout.LayoutParams(0, -2, 1f));
    if (val != null) { val.setTextSize(13); val.setTypeface(null, Typeface.BOLD); val.setTextColor(look.fg); val.setMinWidth(dp(44)); val.setGravity(Gravity.END); row.addView(val); }
    return row;
  }

  /** Строки модулей в «Модулях и файлах»: переключатель, размер, метка состояния, полоса загрузки. */
  static final class ModRow { Switch sw; TextView size, pill, barLbl; ProgressLine bar; View barBox; }
  static int modIcon(String m) {
    switch (m) {
      case Modules.TTS: return app.falar.R.drawable.ic_speaker;
      case Modules.OCR: return app.falar.R.drawable.ic_scan;
      case Modules.LLM: return app.falar.R.drawable.ic_wand;
      case Modules.CLOUD: return app.falar.R.drawable.ic_cloud;
      case Modules.SPEAKER: return app.falar.R.drawable.ic_voice;
      case Modules.DENOISE: return app.falar.R.drawable.ic_denoise;
      case Modules.CORPUS: return app.falar.R.drawable.ic_books;
      default: return app.falar.R.drawable.ic_mic;
    }
  }

  /** «Модули и файлы»: что лежит на телефоне. Сверху одна строка — «Все модели установлены ·
   *  14 из 14» или ход докачки со «Стоп» (владелец 30.09: пояснения «всё на месте» отдельной
   *  карточкой не нужны). У каждого модуля — своя полоса загрузки. Выключенный модуль прячет свои
   *  кнопки и не держит память; его файлы остаются, пока их не удалить отдельной кнопкой
   *  (решение владельца 28.09). */
  View buildMods() {
    Rows r = rows;
    LinearLayout v = r.page();
    TextView h = new TextView(this); h.setText(L.t("Модули")); h.setTextSize(13); h.setTypeface(null, Typeface.BOLD); h.setTextColor(r.ink());
    h.setPadding(dp(8), dp(16), dp(8), dp(6)); v.addView(h);
    LinearLayout sum = new LinearLayout(this); sum.setOrientation(LinearLayout.HORIZONTAL); sum.setGravity(Gravity.CENTER_VERTICAL);
    sum.setPadding(dp(8), 0, dp(4), dp(8));
    modsSum = new TextView(this); modsSum.setTextSize(13); modsSum.setTextColor(look.dim); modsSum.setCompoundDrawablePadding(dp(8));
    sum.addView(modsSum, new LinearLayout.LayoutParams(0, -2, 1f));
    bModelsStop = r.button(L.t("Стоп"), false); bModelsStop.setVisibility(View.GONE);
    sum.addView(bModelsStop, new LinearLayout.LayoutParams(-2, dp(34)));
    v.addView(sum);
    modelsLbl = new TextView(this); modelsLbl.setTextSize(12); modelsLbl.setTextColor(look.soft); modelsLbl.setPadding(dp(8), 0, dp(8), dp(8));
    modelsLbl.setVisibility(View.GONE); v.addView(modelsLbl);
    modBox = new LinearLayout(this); modBox.setOrientation(LinearLayout.VERTICAL); modBox.setBackground(r.round(look.bg, 16, look.line));
    v.addView(modBox);
    java.util.List<String> all = new java.util.ArrayList<>(); all.add(Modules.BASE); all.addAll(Modules.CHOICE);
    for (final String m : all) {
      if (modBox.getChildCount() > 0) r.divider(modBox);
      ModRow mr = new ModRow();
      LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setPadding(dp(14), dp(13), dp(12), dp(13));
      ImageView tile = new ImageView(this); tile.setScaleType(ImageView.ScaleType.CENTER);
      tile.setImageDrawable(icon(modIcon(m), r.ink())); tile.setBackground(r.round(look.tint, 12, 0));
      row.addView(tile, new LinearLayout.LayoutParams(dp(40), dp(40)));
      LinearLayout t = new LinearLayout(this); t.setOrientation(LinearLayout.VERTICAL); t.setPadding(dp(12), 0, dp(8), 0);
      TextView name = new TextView(this); name.setText(Modules.title(m).replaceFirst("^[^\\p{L}]+", "")); name.setTextSize(15.5f); name.setTypeface(null, Typeface.BOLD); name.setTextColor(look.fg);
      TextView what = new TextView(this); what.setText(Modules.what(m)); what.setTextSize(12.5f); what.setTextColor(look.dim); what.setLineSpacing(0, 1.1f);
      t.addView(name); t.addView(what);
      LinearLayout meta = new LinearLayout(this); meta.setOrientation(LinearLayout.HORIZONTAL); meta.setGravity(Gravity.CENTER_VERTICAL); meta.setPadding(0, dp(7), 0, 0);
      mr.size = new TextView(this); mr.size.setTextSize(12); mr.size.setTextColor(look.soft); mr.size.setPadding(0, 0, dp(8), 0);
      mr.pill = r.pill();
      meta.addView(mr.size); meta.addView(mr.pill); t.addView(meta);
      LinearLayout bb = new LinearLayout(this); bb.setOrientation(LinearLayout.VERTICAL); bb.setPadding(0, dp(9), 0, 0);
      mr.bar = new ProgressLine(this).colors(r.ink(), look.line, r.ink(), look.line);
      bb.addView(mr.bar, new LinearLayout.LayoutParams(-1, dp(7)));
      mr.barLbl = new TextView(this); mr.barLbl.setTextSize(12); mr.barLbl.setTextColor(look.soft); mr.barLbl.setPadding(0, dp(4), 0, 0);
      bb.addView(mr.barLbl); bb.setVisibility(View.GONE); mr.barBox = bb;
      t.addView(bb);
      row.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
      mr.sw = r.sw();
      LinearLayout.LayoutParams swp = new LinearLayout.LayoutParams(-2, -2); swp.topMargin = dp(6);
      row.addView(mr.sw, swp);
      modBox.addView(row);
      modRows.put(m, mr);
      if (Modules.BASE.equals(m)) { mr.sw.setChecked(true); mr.sw.setEnabled(false); continue; }   // перевод речи нужен всегда
      modChecks.put(m, mr.sw);
      mr.sw.setOnCheckedChangeListener((vv, on) -> {
        if (uiSync || svc == null) return;
        if (on && svc.store != null && svc.store.bytes(m) > 0 && !svc.store.onPhone(m))
          onLog("🧩 " + Modules.title(m) + ": включён, докачивается " + ModelStore.mb(svc.store.bytes(m)) + " МБ"
                + (prefs.getBoolean("models_any_net", false) ? "" : " — по Wi-Fi"));
        svc.setModule(m, on); applyModules();
      });
    }
    LinearLayout c = r.group(v, L.t("Загрузка"));
    tAnyNet = r.sw(); tAnyNet.setChecked(prefs.getBoolean("models_any_net", false));
    r.row(c, app.falar.R.drawable.ic_download, L.t("Качать и по мобильной сети"), L.t("иначе — только по Wi-Fi"), tAnyNet);
    tAnyNet.setOnCheckedChangeListener((vv, on) -> setAnyNet(on));
    LinearLayout s = r.sub(c, false);
    FlowLayout btns = new FlowLayout(this);
    bModelsVerify = r.button(L.t("Проверить файлы"), false); bModelsVerify.setEnabled(false);
    bUnused = r.button(L.t("Удалить неиспользуемые"), false);
    // Появляется, когда у перевода есть файлы полегче, а на телефоне — прежние (обновление 0.23).
    bModelsUp = r.button(L.t("Облегчить перевод"), false); bModelsUp.setVisibility(View.GONE);
    for (Button b : new Button[]{bModelsVerify, bUnused, bModelsUp}) {
      FrameLayout w = new FrameLayout(this); w.setPadding(0, dp(4), dp(8), dp(4));
      w.addView(b, new FrameLayout.LayoutParams(-2, dp(40))); btns.addView(w);
    }
    s.addView(btns);
    bModelsUp.setOnClickListener(vv -> upgradeDialog());
    bModelsStop.setOnClickListener(vv -> { if (svc != null) svc.cancelModels(); });
    bModelsVerify.setOnClickListener(vv -> { if (svc != null) svc.verifyModels(); });
    bUnused.setOnClickListener(vv -> unusedDialog());
    ScrollView outer = new ScrollView(this); outer.setBackgroundColor(look.page); outer.addView(v);
    return outer;
  }

  /** «Облако»: ключи OpenRouter — у каждого своё состояние и своя кнопка «убрать» (владелец 30.09:
   *  «удалить ключ перенести к ключу, сделать возможность добавить несколько ключей»), куда пойдёт
   *  запрос, как часто пересматривать разговор и что облаку важнее. */
  View buildCloud() {
    Rows r = rows;
    LinearLayout v = r.page();
    TextView note = new TextView(this); note.setTextSize(12.5f); note.setTextColor(look.dim); note.setLineSpacing(0, 1.1f);
    note.setText(L.t("Falar ходит только к бесплатным моделям OpenRouter (:free, цена 0 в каждом запросе). Деньги с ключей не списываются."));
    note.setPadding(dp(12), dp(10), dp(12), dp(10));
    android.graphics.drawable.GradientDrawable nb = r.round(look.bg, 12, 0);
    android.graphics.drawable.LayerDrawable nl = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{r.round(Look.GOLD, 12, 0), nb});
    nl.setLayerInset(1, dp(3), 0, 0, 0); note.setBackground(nl);
    LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2); np.topMargin = dp(12);
    v.addView(note, np);
    LinearLayout c = r.group(v, L.t("Ключи"));
    keysBox = new LinearLayout(this); keysBox.setOrientation(LinearLayout.VERTICAL); c.addView(keysBox);
    r.divider(c);
    TextView add = new TextView(this); add.setText(L.t("Добавить ключ")); add.setTextSize(15); add.setTypeface(null, Typeface.BOLD); add.setTextColor(r.ink());
    add.setCompoundDrawablePadding(dp(12)); add.setCompoundDrawables(r.icon(app.falar.R.drawable.ic_plus, r.ink(), 22), null, null, null);
    add.setPadding(dp(14), dp(13), dp(14), dp(13)); add.setBackground(r.press(0)); add.setClickable(true);
    c.addView(add);
    addBox = new LinearLayout(this); addBox.setOrientation(LinearLayout.HORIZONTAL); addBox.setGravity(Gravity.CENTER_VERTICAL);
    addBox.setPadding(dp(14), 0, dp(14), dp(12));
    keyIn = new EditText(this); keyIn.setHint("sk-or-…"); keyIn.setSingleLine(true); keyIn.setTextSize(14.5f);
    keyIn.setBackground(r.round(look.card, 22, look.line)); keyIn.setPadding(dp(16), dp(8), dp(16), dp(8));
    addBox.addView(keyIn, new LinearLayout.LayoutParams(0, dp(44), 1f));
    bKey = r.button(L.t("Сохранить"), true); bKey.setEnabled(false);
    LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(-2, dp(44)); kp.leftMargin = dp(8);
    addBox.addView(bKey, kp);
    addBox.setVisibility(View.GONE); c.addView(addBox);
    add.setOnClickListener(x -> addBox.setVisibility(addBox.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
    // Состояние ключей и ответ на последнее действие видны всегда. Поле после сохранения очищается,
    // и без этой строки отличить «сохранён» от «не сохранился» было нельзя — ключ вводили повторно.
    LinearLayout ks = r.sub(c, false);
    keyState = new TextView(this); keyState.setTextSize(12.5f); keyState.setTextColor(look.accent); ks.addView(keyState);
    r.caption(ks, L.t("Запрос идёт с первого рабочего ключа; если OpenRouter его не принял — со следующего. "
        + "Лимит бесплатных запросов OpenRouter считает на аккаунт: второй ключ его не поднимет."));
    bKeyHelp = r.nav(c, app.falar.R.drawable.ic_key, L.t("Как получить ключ"), "openrouter.ai → Keys → Create Key", null).v;
    LinearLayout c2 = r.group(v, L.t("Куда пойдёт запрос"));
    rowRoute = r.nav(c2, app.falar.R.drawable.ic_cloud, L.t("Модели и маршрут"), "", null);
    bModels = rowRoute.v;
    // Как часто разбирать разговор в облаке. 0 — только по кнопке «Улучшить».
    LinearLayout c3 = r.group(v, L.t("Пересмотр разговора"));
    LinearLayout s3 = r.sub(c3, false); s3.setPadding(dp(14), dp(14), dp(14), dp(14));
    final int[] cloudVals = {0, 5, 10, 20};
    segCloudEvery = r.seg(s3, new String[]{L.t("По кнопке"), "5", "10", "20"}, i -> {
      if (svc == null) return;
      final int next = cloudVals[i];
      if (next > 0 && !svc.cloudConsent()) { consentDialog(() -> { svc.setCloudEvery(next); refreshIntervals(); }); refreshIntervals(); }
      else { svc.setCloudEvery(next); refreshIntervals(); }
    });
    r.caption(s3, L.t("реплик между пересмотрами. Разговор уходит в облако целиком, до 6000 знаков с конца; согласие спрашивается один раз."));
    // Что важнее облаку: быстрый ответ или точный. «Точнее» ставит вперёд крупные модели — ответ
    // приходит за полминуты, зато правок и деталей в памяти больше.
    LinearLayout c4 = r.group(v, L.t("Облако выбирает"));
    LinearLayout s4 = r.sub(c4, false); s4.setPadding(dp(14), dp(14), dp(14), dp(14));
    segPrefer = r.seg(s4, new String[]{L.t("Быстрее"), L.t("Точнее")}, i -> { if (svc == null) return; svc.setCloudQuality(i == 1); refreshIntervals(); });
    r.caption(s4, L.t("«Точнее» — сначала крупные модели: ответ до полуминуты, зато больше правок и деталей в памяти разговора."));
    ScrollView outer = new ScrollView(this); outer.setBackgroundColor(look.page); outer.addView(v);
    return outer;
  }

  /** «Журнал» — отдельным экраном: это отладочная лента, а ответ приложения на последнее действие
   *  виден и без него — последней строкой в пункте «Журнал» настроек. */
  View buildLog() {
    logView = new TextView(this); logView.setTextSize(13); logView.setTextColor(look.dim); logView.setTextIsSelectable(true);
    logView.setPadding(dp(16), dp(12), dp(16), dp(24)); logView.setLineSpacing(0, 1.1f);
    logScroll = new ScrollView(this); logScroll.setBackgroundColor(look.bg); logScroll.addView(logView);
    return logScroll;
  }
  int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
  int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

  /** Ключи: у каждого — состояние и своя корзина. Опознаётся по началу и хвосту, целиком на экране
   *  не нужен. Первый — рабочий, остальные — запасные; ключ, который OpenRouter не принял, — с
   *  пометкой. Ниже — куда пойдёт следующий запрос: маршрут считается сам, и не видеть его нельзя. */
  String keyNoteText = "";
  void refreshKey(String note) {
    if (keyState == null) return;
    Cloud c = svc == null ? null : svc.cloud;
    java.util.List<String> ks = c == null ? new java.util.ArrayList<>() : c.keys();
    keysBox.removeAllViews();
    for (int i = 0; i < ks.size(); i++) {
      final String k = ks.get(i); String n = c.note(k);
      if (i > 0) rows.divider(keysBox);
      LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
      row.setPadding(dp(14), dp(10), dp(6), dp(10));
      View dot = new View(this); dot.setBackground(rows.round(!n.isEmpty() ? 0xFFC8245A : i == 0 ? (look.night ? Look.MINT : 0xFF1E9E77) : Look.GOLD, 5, 0));
      row.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
      LinearLayout t = new LinearLayout(this); t.setOrientation(LinearLayout.VERTICAL); t.setPadding(dp(14), 0, dp(8), 0);
      TextView a = new TextView(this); a.setText(L.f("Ключ %s", Cloud.idOf(k))); a.setTextSize(15.5f); a.setTextColor(look.fg);
      TextView b = new TextView(this); b.setTextSize(12.5f); b.setTextColor(look.dim);
      b.setText(!n.isEmpty() ? n : i == 0 ? L.t("рабочий · запросы идут с него") : L.t("запасной"));
      t.addView(a); t.addView(b);
      row.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
      ImageView del = new ImageView(this); del.setScaleType(ImageView.ScaleType.CENTER); del.setContentDescription(L.t("Убрать ключ"));
      del.setImageDrawable(icon(app.falar.R.drawable.ic_trash, rows.ink())); del.setBackground(rows.press(0)); del.setClickable(true);
      del.setOnClickListener(x -> new android.app.AlertDialog.Builder(this).setTitle(L.f("Убрать ключ %s?", Cloud.idOf(k)))
          .setMessage(ks.size() > 1 ? L.t("Запросы пойдут со следующего ключа. Ключ на сайте OpenRouter останется — его можно вставить снова.")
                                    : L.t("Облако перестанет работать: «Улучшить» облаком, пересмотр разговора и названия разговоров. "
                                    + "Ключ на сайте OpenRouter останется — его можно вставить снова."))
          .setPositiveButton(L.t("убрать"), (d, w) -> new Thread(() -> { final String r = svc.removeCloudKey(k);
              runOnUiThread(() -> refreshKey(r)); }).start())
          .setNegativeButton(L.t("отмена"), null).show());
      row.addView(del, new LinearLayout.LayoutParams(dp(44), dp(44)));
      keysBox.addView(row);
    }
    if (ks.isEmpty()) {
      TextView none = new TextView(this); none.setText(L.t("Ключа нет — названия разговоров и «Улучшить» облаком выключены"));
      none.setTextSize(13); none.setTextColor(look.dim); none.setPadding(dp(14), dp(12), dp(14), dp(12));
      keysBox.addView(none);
      if (addBox != null) addBox.setVisibility(View.VISIBLE);
    }
    // Ответ на последнее действие с ключом держится до следующего: журнал облака его не стирает.
    if (note != null) keyNoteText = note;
    keyState.setText(keyNoteText); keyState.setVisibility(keyNoteText.isEmpty() ? View.GONE : View.VISIBLE);
    if (rowRoute != null) {
      boolean any = c != null && c.modelCount() > 0;
      rowRoute.title.setText(!any ? L.t("Моделей нет — сначала ключ") : L.f(c.auto() ? "Авто → %s" : "Закреплена %s", c.next().replace(":free", "")));
      rowRoute.sub.setText(!any ? "" : L.f("бесплатных моделей: %d", c.modelCount()) + (c.lastUsed.isEmpty() ? "" : L.f(" · последней отвечала %s", c.lastUsed.replace(":free", ""))));
      rowRoute.sub.setVisibility(any ? View.VISIBLE : View.GONE);
      bModels.setEnabled(any);
    }
    refreshCloudRow();
  }

  /** Как получить ключ OpenRouter и что даёт пополнение. Лимиты — по справке OpenRouter на
   *  29.09.2026: бесплатные модели — 20 запросов в минуту и 50 в сутки; после покупки кредитов
   *  на $10 и больше (за всё время) — 1000 в сутки, навсегда. Falar ходит только к моделям с
   *  нулевой ценой (Cloud: суффикс :free и max_price 0 в каждом запросе), так что пополнение
   *  поднимает лимит, а не тратится. */
  void keyHelpDialog() {
    TextView t = new TextView(this); t.setTextSize(15); t.setPadding(48, 24, 48, 8);
    t.setText(L.t("1. Зарегистрируйтесь на openrouter.ai — можно через Google.\n"
        + "2. Откройте «Keys» и нажмите «Create Key». Лимит расходов ключа можно поставить 0,01 $: "
        + "Falar ходит только к бесплатным моделям, лимит лишь страхует.\n"
        + "3. Скопируйте ключ (sk-or-…), вставьте в поле и нажмите «сохранить».\n\n"
        + "Бесплатно: до 50 запросов в сутки и 20 в минуту. Один ключ можно дать нескольким людям, "
        + "но лимит у них общий — вдвоём-втроём его хватает на пересмотр разговоров, но не с запасом.\n\n"
        + "Если один раз пополнить счёт на 10 $ (с комиссией около 11 $), бесплатных запросов станет "
        + "1000 в сутки — в 20 раз больше, и насовсем, даже когда деньги на счёте кончатся. Отказов «превышен лимит» "
        + "станет намного меньше, и облако будет отвечать почти всегда. Деньги Falar при этом не тратит."));
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Ключ OpenRouter")).setView(t)
        .setPositiveButton(L.t("открыть openrouter.ai"), (d, w) -> {
          try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://openrouter.ai/keys"))); }
          catch (Exception e) { onLog("не открылось: " + e); }
        })
        .setNegativeButton(L.t("закрыть"), null).show();
  }

  /** Список моделей в том порядке, в котором их будет пробовать маршрутизация, с причиной порядка.
   *  Нажатие закрепляет модель, повторное — возвращает авто. Видеть список нужно потому, что
   *  «бесплатных 19» ничего не говорит: среди них визуальные и отраслевые ветки тех же семейств. */
  void showModels() {
    Cloud c = svc == null ? null : svc.cloud;
    if (c == null || c.modelCount() == 0) { refreshKey(L.t("моделей нет — сначала сохраните ключ")); return; }
    final String[] ord = c.order();
    final String[] rows = new String[ord.length + 1];
    rows[0] = L.t("авто") + (c.auto() ? " ✓" : "");
    for (int i = 0; i < ord.length; i++) {
      Cloud.M m = c.metaOf(ord[i]);
      StringBuilder b = new StringBuilder(ord[i].replace(":free", ""));
      b.append("\n");
      b.append(L.t(m.image ? "принимает картинки" : "текстовая"));
      if (Cloud.domainish(ord[i])) b.append(L.t(" · отраслевая"));
      if (m.ok + m.fail > 0) b.append(L.f(" · ответов %d, отказов %d", m.ok, m.fail));
      if (m.ms > 0) b.append(" · ").append(L.f("%.1f с", m.ms / 1000.0));
      if (ord[i].equals(c.pick)) b.append(L.t(" · закреплена"));
      rows[i + 1] = b.toString();
    }
    new android.app.AlertDialog.Builder(this)
        .setTitle(L.t(c.preferQuality ? "Куда пойдёт запрос · точнее" : "Куда пойдёт запрос · быстрее"))
        .setItems(rows, (d, w) -> {
          c.choose(w == 0 ? "" : ord[w - 1]);
          onLog(w == 0 ? "☁ маршрут авто → " + c.next() : "☁ закреплена модель " + c.next());
          refreshKey(null);
        })
        .setNegativeButton(L.t("закрыть"), null).show();
  }

  static int cycle(int cur, int[] opts) { for (int k = 0; k < opts.length; k++) if (opts[k] == cur) return opts[(k + 1) % opts.length]; return opts[0]; }
  static String holdText(int ms) {
    return ms == 0 ? L.t("Пауза до озвучки: нет — говорить сразу")
                   : L.f("Пауза до озвучки: %.2f с тишины", ms / 1000.0);
  }

  void applySizes() {
    szPt = Math.max(12, sPt.getProgress()); szRu = Math.max(10, sRu.getProgress());
    showBig(bigText, bigDir, bigRefined); smallRu.setTextSize(szRu);
    if (histList != null && histList.getAdapter() != null) refreshHist();
    sizeLbl.setText((int) szPt + " · " + (int) szRu);
    if (prevPt != null) { prevPt.setTextSize(szPt); prevRu.setTextSize(szRu); }
  }

  void startSvc() {
    if (svcStarted) return; svcStarted = true;
    Intent i = new Intent(this, TranslatorService.class);
    // Переносим все добавки без разбора: список имён молча терял новые флаги, и снаружи это
    // выглядело как «интент не работает».
    if (getIntent().getExtras() != null) i.putExtras(getIntent().getExtras());
    i.putExtra("fromUi", true);      // обычный запуск: сервис сбросит стендовые режимы
    svcStart(i); bindSvc();
  }
  /** Поднять службу с экрана. Экран на виду — приложение на переднем плане, и обычный startService можно: он
   *  не обязывает службу за секунды выйти на передний план. startForegroundService обязывает, а служба, которая
   *  не может (микрофон из фона запрещён), останавливается — и Android закрывает приложение: «startForegroundService()
   *  did not then call startForeground()» (телеметрия 16–19.10: Redmi — два падения и зависание, POCO — зависание,
   *  всё из onResume). Из фона startService запрещён (IllegalStateException) — тогда по-старому. */
  void svcStart(Intent i) {
    try { startService(i); }
    catch (IllegalStateException e) { startForegroundService(i); }
  }
  /** Связь с сервисом — только пока экран виден. Сервис, к которому кто-то подключён, не
   *  останавливается даже по собственной команде, а на Android 12+ экран после «назад» не
   *  уничтожается: связь держалась бы вечно, и сервис никогда не отдавал бы память. */
  boolean bound = false, started = false;
  void bindSvc() { if (!bound) { bound = bindService(new Intent(this, TranslatorService.class), conn, Context.BIND_AUTO_CREATE); } }
  void unbindSvc() {
    if (!bound) return;
    if (svc != null) { svc.setListener(null); svc.cardsDone = null; }
    try { unbindService(conn); } catch (Throwable ignore) {}
    bound = false; svc = null;
  }
  @Override protected void onStart() {
    super.onStart();
    started = true;
    // Первый старт делает startSvc() из onCreate и уже привязан; повторный запуск здесь сбросил
    // бы стендовые флаги первого (например, беззвучный режим прогона записей). Только возвращение.
    if (!svcStarted || bound) return;
    // Сервис мог уйти сам, пока экран был свёрнут: поднимаем его снова, и именно запущенным, а не
    // только привязанным, — иначе слушать в кармане после сворачивания он не сможет. Но запускает его
    // onResume: с fromUi (сброс стендовых режимов) или без — видно только после onNewIntent, а он
    // приходит после onStart (onRestart → onStart → onNewIntent → onResume, сверено на Redmi 02.10).
    bindSvc(); uiStartPending = true;
  }
  /** Запуск стенда: am start -n … --es … — без действия и с добавками (лаунчер шлёт ACTION_MAIN,
   *  уведомление — без добавок). При погашенном экране или после «домой» окно останавливается и
   *  отвязывается, и следующий запуск стенда (подача записи) приходит через onRestart → onStart →
   *  onNewIntent. Раньше onStart тут же поднимал сервис с fromUi, и тот сбрасывал молчаливый режим и
   *  закреплённое направление посреди прогона: 02.10 записи near-ru слушались как португальские, а
   *  far-pt и noisy-pt шли с озвучкой вслух. Флаг и отложенный запуск живут до onResume или onStop. */
  boolean standStart, uiStartPending;
  @Override protected void onStop() {
    started = false;
    standStart = uiStartPending = false;   // окно ушло, не показавшись: запуска не будет, решит следующий onResume
    unbindSvc();
    super.onStop();
  }
  /** Спрашиваем по имени, а не по первому ответу: когда микрофон уже разрешён и запрашиваются
   *  одни уведомления, отказ от них не должен мешать приложению запуститься. */
  @Override public void onRequestPermissionsResult(int rc, String[] p, int[] r) {
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startSvc();
    else {
      status.setText(L.t("Нужен доступ к микрофону"));
      // Ответ пришёл без диалога — «больше не спрашивать»: дальше только настройки приложения.
      micForever = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO);
    }
    refreshSetup();
  }
  /** Экран ушёл — глушить микрофон больше не за что: палец с текста снят, а в положении
   *  «молчать, пока видна транскрипция» иначе приложение осталось бы глухим в кармане. */
  @Override protected void onPause() {
    super.onPause();
    resumed = false; Telemetry.onScreen = false;
    holdingRead = false;
    if (svc != null) svc.setReadingAloud(false);
  }
  @Override protected void onResume() {
    super.onResume();
    if (uiStartPending) {    // отложенный запуск из onStart: человек вернулся — сброс стендовых режимов, стенд — без сброса
      uiStartPending = false;
      Intent si = new Intent(this, TranslatorService.class);
      if (!standStart) si.putExtra("fromUi", true);
      svcStart(si);
    }
    standStart = false;      // запуск стенда при видимом окне onStart не вызывает — флаг не должен дожить до человека
    resumed = true; Telemetry.onScreen = true; meter();
    syncGuard();
    if (setupView != null && setupView.getVisibility() == View.VISIBLE) {   // вернулись из настроек приложения
      if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { micForever = false; startSvc(); }
      refreshSetup();
    }
  }
  /** Стенд: нажатая позиция кнопки удержания без записи — микрофон не открывается, в разговор
   *  ничего не попадает. Экран держится включённым, пока идёт показ. Кнопка в доке видна всегда —
   *  режима, который надо включать для показа, больше нет. */
  void micDemo(String kind, String sec) {
    long ms = 1000L * (sec == null ? 15 : Integer.parseInt(sec));
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    show(0);
    if ("meter".equals(kind)) { meterDemo(ms); return; }
    if ("live".equals(kind)) { liveDemo(ms); return; }
    bMic.demo(kind, ms, () -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
  }
  /** Стенд: снимок экрана самим приложением (--es uishot <имя> [--es uiscreen talk|drawer|words|settings|mods|cloud|log|setup]).
   *  setup — экран первого запуска: шапки у него нет, и под строкой состояния — свой отступ (insets).
   *  Вид раскладывается на размер окна и рисуется в files/<имя>.png. Работает и при погашенном
   *  заблокированном экране, когда системе снимать нечего, а разблокировать чужой телефон нельзя.
   *  Тени и остальное, что рисует только видеокарта, в снимок не попадают. Разговор на снимке —
   *  владельца: снимок остаётся на телефоне и на столе, в репозиторий не идёт. */
  void uiShot(String name, String which) {
    // За блокировкой экран остановлен и от сервиса отключён — без разговора снимать нечего. На время
    // снимка подключаемся (сервис сам отдаёт экрану разговор) и потом отключаемся, если экран всё ещё
    // не виден: связь, которую держит невидимый экран, не даёт сервису отпустить память.
    final boolean tmp = !bound;
    if (tmp) bindSvc();
    boolean dr = "drawer".equals(which); final int was = screen;
    show("words".equals(which) ? 1 : "settings".equals(which) ? 2 : "mods".equals(which) ? 5 : "cloud".equals(which) ? 6 : "log".equals(which) ? 7
        : "setup".equals(which) ? 4 : 0);
    if (screen == 5) { refreshModules(); refreshModels(); }
    if (screen == 4) refreshSetup();
    if (screen == 1) refreshWords();
    if (sidePanel != null) {
      sidePanel.animate().cancel(); scrim.animate().cancel();
      if (dr) ui.postDelayed(this::refreshChats, tmp ? 2000 : 0);
      sidePanel.setVisibility(dr ? View.VISIBLE : View.GONE); sidePanel.setTranslationX(0); scrim.setVisibility(dr ? View.VISIBLE : View.GONE); scrim.setAlpha(1);
      if (dr) refreshChats();
    }
    ui.postDelayed(() -> {
      android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
      int sb = 0, id = getResources().getIdentifier("status_bar_height", "dimen", "android");
      if (id > 0) sb = getResources().getDimensionPixelSize(id);
      int w = rootView.getWidth() > 0 ? rootView.getWidth() : dm.widthPixels, h = rootView.getHeight() > 0 ? rootView.getHeight() : dm.heightPixels - sb;
      // В ListView строки появляются при раскладке — поэтому раскладка дважды.
      for (int k = 0; k < 2; k++) {
        rootView.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        rootView.layout(0, 0, w, h);
      }
      android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
      rootView.draw(new android.graphics.Canvas(bm));
      java.io.File f = new java.io.File(getExternalFilesDir(null), (name == null || name.isEmpty() ? "uishot" : name) + ".png");
      try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) { bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out); onLog("🧪 снимок экрана: " + f.getName() + " " + w + "×" + h); }
      catch (Exception e) { onLog("🧪 снимок экрана не записан: " + e); }
      // Подписи того же экрана — рядом файлом <имя>.txt, по строке на вид: их сверяет стенд (test_lang_device.sh)
      // и за погашенным экраном, где ни журнал «на экране», ни uiautomator не видят остановленный экран.
      StringBuilder tx = new StringBuilder(); shotTexts(rootView, tx);
      try { java.nio.file.Files.write(new java.io.File(f.getParentFile(), f.getName().replace(".png", ".txt")).toPath(), tx.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
      catch (Exception e) { onLog("🧪 подписи экрана не записаны: " + e); }
      bm.recycle();
      if (dr) { sidePanel.setVisibility(View.GONE); scrim.setVisibility(View.GONE); }
      if (screen != was) show(was);                // снимок не оставляет экран на чужом разделе
      if (tmp && !started) unbindSvc();
    }, tmp ? 2500 : 700);
  }
  /** Стенд: что видно на экране сейчас — подписи видимых видов одной строкой в журнал
   *  («🧪 на экране: …», --es uitexts 1); у выключенного вида — «[выкл]» («Улучшить [выкл]»).
   *  uiautomator снимает дерево, только когда экран затих, а во время загрузки он обновляется дважды
   *  в секунду: снимок приходил уже после конца хода (test_modules D4). Журнал («Журнал») не
   *  перечисляется — он и так в at.log. */
  /** Работает и за погашенным экраном: служба подключается на время (как uiShot), видимое пишется в журнал
   *  обходом видимости видов, а не isShown — у остановленного экрана он ложен. Звук «на слух» стенд не
   *  включает: телефон может лежать в кармане владельца. */
  void standWords(final String tab, final String review) {
    final boolean tmp = !bound;
    if (tmp) bindSvc();
    ui.postDelayed(() -> {
      show(1);
      if (tab != null) { int t = "phrases".equals(tab) ? Screen.TAB_PHRASES : "known".equals(tab) ? Screen.TAB_KNOWN : Screen.TAB_WORDS;
        wordsTab = t; segKnown.sel(t); if (minVal != null) minVal.setText(String.valueOf(curMin())); }
      refreshWords();
      if (review != null) {
        boolean open = !"close".equals(review);
        revNoPlay = true;
        try { if (open != revOpen) bRevStart.performClick(); if (open) setRevMode("say".equals(review) ? 1 : 0); }
        finally { revNoPlay = false; }
      }
      ui.postDelayed(() -> {
        StringBuilder b = new StringBuilder(); visibleTexts(learnView, b);
        journal("🧪 «Слова»: " + b);
        if (tmp && !started) unbindSvc();
      }, 1500);
    }, tmp ? 2500 : 300);
  }
  void visibleTexts(View v, StringBuilder b) {
    if (v == null || v.getVisibility() != View.VISIBLE) return;
    if (v instanceof TextView) {
      CharSequence t = ((TextView) v).getText();
      if (t != null && t.length() > 0) b.append(b.length() == 0 ? "" : " | ").append(t.toString().replace('\n', ' '));
    }
    if (v instanceof ViewGroup && !(v instanceof ListView)) { ViewGroup g = (ViewGroup) v; for (int k = 0; k < g.getChildCount(); k++) visibleTexts(g.getChildAt(k), b); }
  }
  void uiTexts() {
    StringBuilder b = new StringBuilder();
    texts(rootView, b);
    String line = "🧪 на экране: " + b;   // журнал
    if (svc != null) svc.log(line); else onLog(line);
  }
  /** Подписи снимка uiShot: по строке на вид — текст, подсказка поля, описание для TalkBack; по видимости,
   *  а не isShown (у остановленного экрана он ложен), и строки списков тоже. */
  static void shotTexts(View v, StringBuilder b) {
    if (v == null || v.getVisibility() != View.VISIBLE) return;
    if (v instanceof TextView) {
      CharSequence t = ((TextView) v).getText();
      if (t != null && t.length() > 0) b.append(t.toString().replace('\n', ' ')).append('\n');
      CharSequence h = ((TextView) v).getHint();
      if (h != null && h.length() > 0) b.append(h.toString().replace('\n', ' ')).append('\n');
    }
    CharSequence d = v.getContentDescription();
    if (d != null && d.length() > 0) b.append(d.toString().replace('\n', ' ')).append('\n');
    if (v instanceof ViewGroup) { ViewGroup g = (ViewGroup) v; for (int k = 0; k < g.getChildCount(); k++) shotTexts(g.getChildAt(k), b); }
  }
  void texts(View v, StringBuilder b) {
    if (v == null || !v.isShown() || v == logView) return;
    if (v instanceof TextView) {
      CharSequence t = ((TextView) v).getText();
      if (t != null && t.length() > 0) b.append(b.length() == 0 ? "" : " | ").append(t.toString().replace('\n', ' ')).append(v.isEnabled() ? "" : " [выкл]");   // журнал
    }
    if (v instanceof ViewGroup) { ViewGroup g = (ViewGroup) v; for (int k = 0; k < g.getChildCount(); k++) texts(g.getChildAt(k), b); }
  }
  /** Стенд: кольцо «как слышно» вокруг «Слушать» с уровнем, похожим на речь, — тем же опросом
   *  5 раз в секунду, но без микрофона. Цена кольца на экране (measure_mic_anim.sh, вид meter). */
  void meterDemo(long ms) {
    bListen.setState(true, false);
    final long end = android.os.SystemClock.uptimeMillis() + ms; final java.util.Random rnd = new java.util.Random(7);
    ui.post(new Runnable() { float lv = -50; public void run() {
      if (android.os.SystemClock.uptimeMillis() >= end) {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        markListen(); return;
      }
      lv = Math.max(-55, Math.min(-12, lv + (float) rnd.nextGaussian() * 6));   // слоги то громче, то тише
      bListen.setLevel(lv, (float) Hearing.quality(lv, lv + 48), lv > -38);
      ui.postDelayed(this, 200);
    }});
  }
  /** Стенд: кнопка удержания нажата, уровень и цвет — как у речи, без микрофона: по 3 с тишина
   *  (красный, свечение у края), тихая речь (жёлтый) и хорошая (зелёный, свечение вширь), по кругу.
   *  Снимки экрана и цена свечения (measure_mic_anim.sh, вид live). */
  void liveDemo(long ms) {
    bMic.demo("pulse30", ms, () -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
    final long t0 = android.os.SystemClock.uptimeMillis(), end = t0 + ms; final java.util.Random rnd = new java.util.Random(7);
    ui.post(new Runnable() { public void run() {
      long t = android.os.SystemClock.uptimeMillis();
      if (t >= end) return;
      int phase = (int) ((t - t0) / 3000 % 3);
      float q = phase == 0 ? 0 : phase == 1 ? 0.45f : 1, lv = phase == 0 ? -62 : (phase == 1 ? -42 : -22) + (float) rnd.nextGaussian() * 5;
      bMic.setLevel(lv, q);
      ui.postDelayed(this, 100);
    }});
  }
  boolean ptt(MotionEvent e, String dir) {
    if (svc == null) return false;
    // Кнопкам удержания отклик ставим здесь: общий обработчик касания у них затирается своим.
    if (e.getAction() == MotionEvent.ACTION_DOWN) { buzz(); svc.humanTouch(); svc.pttStart(dir); return true; }
    if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) { svc.pttStop(); return true; }
    return false;
  }
  /** Стенд: тема на время проверки — день или ночь, как бы ни стояла система (--es uitheme
   *  day|night|system). Ночной режим телефона — настройка системы, и у владельца он включён: без этого
   *  дневную тему на стенде было не увидеть (0.26.0 вышла с непроверенным днём). Держится до конца
   *  процесса; экран при смене пересоздаётся. Только для уже открытого экрана: из onNewIntent. */
  // ---- «Что нового» после обновления ----------------------------------------------------------
  /** Пункты whatsnew.txt из APK, разобранные один раз. Не разобрался — пусто, и окна нет: показывать
   *  половину нельзя, а сам файл проверяет настольный тест (WhatsNewTest). */
  java.util.List<WhatsNew.Entry> newsAll;
  /** Открытое окно «Что нового»; null — закрыто. */
  android.app.AlertDialog newsBox;
  java.util.List<WhatsNew.Entry> newsAll() {
    if (newsAll != null) return newsAll;
    try (java.io.InputStream in = getAssets().open("whatsnew.txt")) {
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[1 << 14]; int n;
      while ((n = in.read(b)) > 0) bo.write(b, 0, n);
      newsAll = WhatsNew.parse(new String(bo.toByteArray(), "UTF-8"));
    } catch (Exception e) {
      newsAll = new java.util.ArrayList<>();
      String line = "🆕 whatsnew.txt не прочёлся: " + e.getMessage();   // журнал
      if (svc != null) svc.log(line); else onLog(line);
    }
    return newsAll;
  }
  android.content.pm.PackageInfo pkg() {
    try { return getPackageManager().getPackageInfo(getPackageName(), 0); } catch (Exception e) { return null; }
  }
  /** Первый запуск после обновления: запомнить, с какой версии пришли, и показать, что изменилось с
   *  неё — по всем пропущенным версиям. Номер прошлого запуска — «ran_code»; прежние версии его не
   *  писали (WhatsNew.previous). Окно держится до «Понятно»: пересозданный экран покажет его снова. */
  void checkNews() {
    android.content.pm.PackageInfo p = pkg(); if (p == null) return;
    int stored = prefs.getInt("ran_code", 0);
    if (stored != p.versionCode) {
      int from = WhatsNew.previous(stored, p.firstInstallTime == p.lastUpdateTime, p.versionCode);
      boolean any = !WhatsNew.notes(newsAll(), from, p.versionCode, p.versionName).isEmpty();
      prefs.edit().putInt("ran_code", p.versionCode).putString("ran_name", p.versionName)
          .putInt("news_from", from).putString("news_from_name", stored > 0 ? prefs.getString("ran_name", "") : "")
          .putBoolean("news_show", any).putBoolean("news_logged", !any).apply();
    }
    if (prefs.getBoolean("news_show", false)) newsDialog(false); else maybeAskTelemetry();
  }
  /** Окно: сначала «Новое», потом «Исправлено»; у пунктов версия, если версий несколько. Из «Настроек»
   *  (manual) без обновления — пункты установленной версии. */
  void newsDialog(boolean manual) {
    android.content.pm.PackageInfo p = pkg(); if (p == null || newsBox != null) return;
    int from = prefs.getInt("news_from", 0);
    boolean upd = from > 0 && from < p.versionCode;
    WhatsNew.Notes n = upd ? WhatsNew.notes(newsAll(), from, p.versionCode, p.versionName) : new WhatsNew.Notes();
    String since = upd ? WhatsNew.since(prefs.getString("news_from_name", "")) : "";
    if (n.isEmpty() && manual) { n = WhatsNew.own(newsAll(), p.versionCode, p.versionName); since = ""; }
    if (n.isEmpty()) {
      prefs.edit().putBoolean("news_show", false).apply();
      if (manual) onLog("🆕 для " + p.versionName + " записей нет");
      return;
    }
    android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
    if (!since.isEmpty()) {
      sb.append(since).append("\n");
      sb.setSpan(new android.text.style.ForegroundColorSpan(look.soft), 0, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    newsSection(sb, L.t("Новое"), n.added);
    newsSection(sb, L.t("Исправлено"), n.fixed);
    TextView tv = new TextView(this); tv.setText(sb); tv.setTextSize(15); tv.setTextColor(look.fg); tv.setLineSpacing(0, 1.12f);
    tv.setPadding(dp(24), dp(4), dp(24), dp(4)); tv.setTextIsSelectable(true);
    ScrollView sv = new ScrollView(this); sv.addView(tv);
    final android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
        .setTitle(L.f("Что нового в Falar %s", p.versionName)).setView(sv)
        .setPositiveButton(L.t("Понятно"), null).create();
    // Закрыли — «Понятно», «назад» или касанием мимо — значит, видели: само больше не показывается.
    d.setOnDismissListener(x -> { if (newsBox == d) { newsBox = null; prefs.edit().putBoolean("news_show", false).apply(); maybeAskTelemetry(); } });
    newsBox = d; d.show();
  }
  /** Раздел окна: заголовок цветом акцента и пункты точками; перенесённая строка пункта встаёт под текст. */
  void newsSection(android.text.SpannableStringBuilder sb, String head, java.util.List<WhatsNew.Item> items) {
    if (items.isEmpty()) return;
    if (sb.length() > 0) sb.append("\n");
    int a = sb.length(); sb.append(head).append("\n");
    sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), a, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    sb.setSpan(new android.text.style.ForegroundColorSpan(look.accent), a, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    for (WhatsNew.Item i : items) {
      int s0 = sb.length(); sb.append(L.t(i.text)).append("\n");    // пункт whatsnew.txt — ключ словаря ui_pt.txt
      sb.setSpan(new android.text.style.BulletSpan(dp(10), look.accent), s0, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
  }
  /** Та же сводка — в журнал, один раз на обновление: окно закрывают одним касанием, а журнал хранит
   *  её и в at.log. */
  void logNews() {
    if (svc == null || prefs.getBoolean("news_logged", true)) return;
    android.content.pm.PackageInfo p = pkg(); if (p == null) return;
    WhatsNew.Notes n = WhatsNew.notes(newsAll(), prefs.getInt("news_from", 0), p.versionCode, p.versionName);
    if (!n.isEmpty()) svc.log(WhatsNew.plain(n, prefs.getString("news_from_name", ""), p.versionName));
    prefs.edit().putBoolean("news_logged", true).apply();
  }
  /** Стенд «Что нового» (test_whatsnew_device.sh, test_all_device.sh). ran:<код> — будто прошлый запуск
   *  был той версией: экран пересоздаётся и проходит настоящую проверку при запуске. forget — записи
   *  нет, как после версии без окна. show — открыть, как из «Настроек». put:<снимок> — вернуть
   *  состояние из строки «снимок …» (с «ждёт 0» и закрыть окно — так прогон проверок прячет его до
   *  возврата). Итог — строкой в журнал. */
  void newsStand(String a) {
    String s = a == null ? "" : a.trim();
    android.content.pm.PackageInfo p = pkg(); if (p == null) return;
    try {
      if (s.startsWith("ran:")) {
        int code = Integer.parseInt(s.substring(4).trim()); String name = String.valueOf(code);
        for (WhatsNew.Entry e : newsAll()) if (e.code == code) name = e.name;
        prefs.edit().putInt("ran_code", code).putString("ran_name", name).commit();
        recreate(); return;
      }
      if (s.equals("forget")) { prefs.edit().remove("ran_code").remove("ran_name").commit(); recreate(); return; }
      if (s.startsWith("put:")) {
        String[] f = s.substring(4).split("\\|", -1);
        prefs.edit().putInt("ran_code", Integer.parseInt(f[0])).putString("ran_name", f[1]).putInt("news_from", Integer.parseInt(f[2]))
            .putString("news_from_name", f[3]).putBoolean("news_show", "1".equals(f[4])).putBoolean("news_logged", "1".equals(f[5])).commit();
        if (!"1".equals(f[4]) && newsBox != null) { android.app.AlertDialog d = newsBox; newsBox = null; d.dismiss(); }
      }
      if (s.equals("show")) newsDialog(true);
    } catch (RuntimeException e) { onLog("🧪 что нового: не понял «" + s + "» — " + e); return; }
    String line = "🧪 что нового: прошлый запуск " + prefs.getInt("ran_code", 0) + " · с " + prefs.getInt("news_from", 0)   // журнал
        + " · окно " + (newsBox != null ? 1 : 0) + " · ждёт " + (prefs.getBoolean("news_show", false) ? 1 : 0)   // журнал
        + " · в журнале " + (prefs.getBoolean("news_logged", true) ? 1 : 0)   // журнал
        + " · снимок " + prefs.getInt("ran_code", 0) + "|" + prefs.getString("ran_name", "") + "|" + prefs.getInt("news_from", 0)   // журнал
        + "|" + prefs.getString("news_from_name", "") + "|" + (prefs.getBoolean("news_show", false) ? 1 : 0) + "|" + (prefs.getBoolean("news_logged", true) ? 1 : 0);
    if (svc != null) svc.log(line); else onLog(line);
  }

  /** Сменить язык надписей: экран строится заново на новом языке и остаётся тем же разделом
   *  (onSaveInstanceState). С Android 13 пересоздаёт система — выбор у неё общий с настройками Android. */
  void setUiLang(String choice) {
    String was = L.lang;
    boolean bySystem = UiLang.set(this, choice);
    String line = "🌐 язык надписей: " + (choice.isEmpty() ? "как в системе (" + UiLang.system(this) + ")" : choice) + " → " + L.lang;   // журнал
    if (svc != null) svc.log(line); else onLog(line);
    if (svc != null) svc.uiLangChanged();
    // С Android 13 видимый экран пересоздаёт система. Остановленный (за погашенным экраном) она пересоздаст
    // только при включении, а надписи сервиса сменились бы уже сейчас — его пересоздаём сами.
    if (!was.equals(L.lang) && (!bySystem || !started)) recreate();
  }

  static int themeTest = 0;      // 0 — как система, 1 — день, 2 — ночь
  @Override protected void attachBaseContext(Context base) {
    super.attachBaseContext(base);
    if (themeTest == 0) return;
    android.content.res.Configuration c = new android.content.res.Configuration();
    c.uiMode = themeTest == 1 ? android.content.res.Configuration.UI_MODE_NIGHT_NO : android.content.res.Configuration.UI_MODE_NIGHT_YES;
    applyOverrideConfiguration(c);
  }
  /** Стенд: --es keepscreen 1|0 — не гасить экран, пока Falar на виду (FLAG_KEEP_SCREEN_ON). Для проверок по отладке
   *  через Wi-Fi: телефон не на зарядке и гаснет за минуты, а слушать Android даёт только Falar, открытому на
   *  разблокированном экране (POCO владельца, 10.11). Настройки телефона не трогаются; ушло окно — ушёл и запрет. */
  void keepScreen(Intent i) {
    if (i == null || !i.hasExtra("keepscreen")) return;
    if ("1".equals(i.getStringExtra("keepscreen"))) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  }

  @Override protected void onNewIntent(Intent i) { super.onNewIntent(i);
    keepScreen(i);
    if (voiceIntent(i)) return;
    standStart = i.getAction() == null && i.getExtras() != null && !i.getExtras().isEmpty();
    if (i.hasExtra("uitheme")) {
      String t = i.getStringExtra("uitheme");
      themeTest = "day".equals(t) ? 1 : "night".equals(t) ? 2 : 0;
      String line = "🧪 тема: " + (themeTest == 1 ? "день" : themeTest == 2 ? "ночь" : "как в системе");   // журнал
      if (svc != null) svc.log(line); else onLog(line);       // в журнал сервиса — его ждёт стенд
      recreate(); return;
    }
    // Стенд: язык надписей — pt, ru или system; как выбор в «Настройках».
    if (i.hasExtra("uilang")) { String v = i.getStringExtra("uilang"); setUiLang("pt".equals(v) || "ru".equals(v) ? v : ""); return; }
    if (i.hasExtra("micanim")) { micDemo(i.getStringExtra("micanim"), i.getStringExtra("micsec")); return; }
    if (i.hasExtra("linkdry")) {
      linkDryUntil = "0".equals(i.getStringExtra("linkdry")) ? 0 : SystemClock.elapsedRealtime() + 15 * 60_000L;
      journal("🧪 ссылки: " + (linkDry() ? "только в журнал" : "открываются")); return;
    }
    // Стенд: перерисовать окно целиком. Перерисовка обычно частичная — только то, что сдвинулось, —
    // и вылезшее за свои границы видно не всегда: проверка прокрутки (test_scroll_device.sh) один
    // раз прошла на сборке с ошибкой. Целиком — вылезшее видно всегда.
    if (i.hasExtra("redraw")) { getWindow().getDecorView().invalidate(); return; }
    if (i.hasExtra("uishot")) { uiShot(i.getStringExtra("uishot"), i.getStringExtra("uiscreen")); return; }
    if (i.hasExtra("uitexts")) { uiTexts(); return; }
    // Стенд: «Слова» — вкладка (--es words words|phrases|known) и повторение (--es review ear|say|close), как
    // касанием; что на экране — --es uitexts 1. Ответов стенд не даёт: лесенка — данные владельца.
    if (i.hasExtra("words") || i.hasExtra("review")) { standWords(i.getStringExtra("words"), i.getStringExtra("review")); return; }
    if (i.hasExtra("whatsnew")) { newsStand(i.getStringExtra("whatsnew")); return; }
    // Стенд: снимок, как будто его только что вернула камера, — тем же путём (photoArrived): во время загрузки
    // он встаёт в очередь. Файл — в files/ приложения.
    if (i.hasExtra("photopick")) { photoArrived(android.net.Uri.fromFile(new java.io.File(i.getStringExtra("photopick"))), false); return; }
    if (i.hasExtra("ctx") && svc != null) { tCtx.setChecked(true); }
    if (i.getExtras() != null && !i.getExtras().isEmpty()) startService(new Intent(this, TranslatorService.class).putExtras(i));
    else startService(new Intent(this, TranslatorService.class).putExtra("fromUi", true)); }
  /** Модели грузятся, а говорить, удерживать, снимать и набирать уже можно (владелец 03.10): кнопки — те же,
   *  только тусклее, пока не поднялось всё. Сказанное копится и переводится, как поднимется перевод. */
  @Override public void onEarly() {
    if (svc == null) return;
    bMic.setEnabled(true); bInput.setEnabled(true); bListen.setEnabled(true);
    dimInputs(true);
    uiSync = true; tListenPt.setChecked(svc.listenPt); tListenRu.setChecked(svc.listenRu); uiSync = false;
    markListen();
    setHint(svc.listenPt || svc.listenRu ? L.t("Можно говорить — переведу, как загружусь") : L.t("Удерживайте и говорите — переведу, как загружусь"));
  }
  /** Тусклые, но рабочие: пока грузятся модели. */
  void dimInputs(boolean dim) {
    float a = dim ? 0.5f : 1f;
    if (bMic != null) bMic.setAlpha(a); if (bInput != null) bInput.setAlpha(a); if (bListen != null) bListen.setAlpha(a);
  }
  /** Сказанное во время загрузки распознано: показать, что услышано, — перевод придёт следом. */
  @Override public void onHeard(String dir, String text) {
    if (svc != null && svc.eng != null) return;        // уже загрузились — сейчас придёт сама реплика
    setHint(L.f("Услышано: «%s» — переведу, как загружусь", text));
  }
  @Override public void onReady() {
    maybeAskNpuData();                                  // NPU на MediaTek отказал ещё до моделей (npuFirst) — спросить
    if (!pendingVoices.isEmpty() && svc != null && svc.eng != null) {   // голосовые ждали движков — по порядку
      for (String[] v : pendingVoices) svc.voiceMessage(new java.io.File(v[0]), v[1]);
      setHint(L.t("🎙 голосовое: распознаю…")); pendingVoices.clear();
    }
    if (!pendingPhotos.isEmpty() && svc != null && svc.eng != null) {   // снимки ждали движков — теперь читаем, по порядку
      for (int k = 0; k < pendingPhotos.size(); k++) {
        final android.net.Uri u = pendingPhotos.get(k); final boolean c = pendingClouds.get(k);
        new Handler(Looper.getMainLooper()).post(() -> handlePhoto(u, c));
      }
      pendingPhotos.clear(); pendingClouds.clear();
    }
    dimInputs(svc == null || svc.eng == null);
    bPin.setEnabled(true); bBetter.setEnabled(true);
    tCtx.setEnabled(true); bClear.setEnabled(true); bKey.setEnabled(true); bWord.setEnabled(true);
    bMic.setEnabled(true); bInput.setEnabled(true); bListen.setEnabled(true);
    uiSync = true;
    tCtx.setChecked(svc != null && svc.contextMode);
    if (svc != null) { tListenPt.setChecked(svc.listenPt); tListenRu.setChecked(svc.listenRu); }
    uiSync = false;
    markListen();
    // Текущий разговор показываем сразу: при запуске список реплик оставался пустым, хотя
    // разговор продолжается — выглядело так, будто вся история пропала.
    if (svc != null && svc.chats != null) showChat(svc.chats.current, svc.chats.load(svc.chats.current));
    if (bigText.length() < 2)
      setHint(svc != null && (svc.listenPt || svc.listenRu) ? L.t("Pode falar · здесь появится перевод")
                                                            : L.t("Микрофон выключен — включите «Слушать» или удержание"));
    refreshChats(); refreshKey(null); markListen(); refreshBetter(); refreshIntervals(); refreshReadGuard(); refreshVoiceWhat(); applyModules();
    onUpdate(svc == null ? "" : svc.updateState);
    if (screen == 1) refreshWords();   // «Слова» открыли, пока движок грузился, — там висело «движок ещё грузится»
  }
  @Override public void onStatus(String s) { status.setText(s); }
  /** Журнал сам прокручивается к последней строке. Без этого он показывал три строки запуска
   *  и больше ничего: ответы приложения уходили за нижний край, и снаружи это выглядело так,
   *  будто кнопки молчат — именно так «потерялся» сохранённый ключ OpenRouter. */
  @Override public void onLog(String s) {
    if (s.startsWith("⚡ NPU отказал")) ui.post(this::maybeAskNpuData);   // MediaTek: попросить статистику, чтобы исправить
    logView.append(s + "\n\n");
    if (logLast != null) logLast.setText(s.replace('\n', ' '));   // свёрнутый журнал всё равно показывает последний ответ
    if (logScroll != null && screen == 7) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    if (s.startsWith("🧠") && tCtx != null && svc != null && tCtx.isChecked() != svc.contextMode) { uiSync = true; tCtx.setChecked(svc.contextMode); uiSync = false; }
    if (s.startsWith("☁") && keyState != null && svc != null && svc.cloud != null) refreshKey(null);
    if (s.startsWith("☁") || s.startsWith("🧠")) refreshBetter();
  }
  @Override public void onHint(String s) { if (s != null) setHint(s); refreshBetter(); }
  @Override public void onHistory() { refreshHist(); refreshHint(); refreshChats(); refreshBetter(); refreshAgain(); if (bigText.length() >= 2) setWho(bigDir); }
  @Override public void onAsked() { showLastTurn(); refreshAgain(); }
  @Override public void onNames(java.util.List<String[]> names, boolean manual) {
    if (isFinishing() || isDestroyed()) return;
    if (manual) namesDialog(names);
    else onLog("📝 имена от модели: " + names.size() + " — долгое нажатие на подсказку, чтобы добавить в свои слова");
  }
  @Override public void onUpdate(String state) {
    if (updLbl == null) return;
    boolean has = svc != null && svc.update != null;
    // Если обновление уже найдено, строка берётся из него, а не из последнего сообщения: сообщение
    // может быть пустым после перезапуска сервиса, и тогда экран противоречил бы собственной кнопке.
    String line = state == null || state.isEmpty()
        ? (has ? Updates.describe(svc.myCode(), svc.update) : L.t("обновления проверяются раз в сутки"))
        : state;
    // Вышла новая версия — карточка золотая, кнопка «Обновить»; иначе — «Проверить».
    updTitle.setText(has ? L.f("Вышла Falar %s", svc.update.name) : "Falar " + (svc == null ? "" : svc.myName()));
    updLbl.setText(line);
    bUpdateGo.setVisibility(has && !svc.updateBusy ? View.VISIBLE : View.GONE);
    bUpdate.setVisibility(has && !svc.updateBusy ? View.GONE : View.VISIBLE);
    bUpdate.setEnabled(svc != null && !svc.updateBusy);
    updCard.setBackground(rows.round(has ? (look.night ? 0xFF2E2416 : 0xFFFBF3E4) : look.bg, 16, has ? (look.night ? 0xFF5A4520 : 0xFFEBD6AE) : look.line));
  }
  @Override public void onModels(ModelStore.State s) {
    mst = s; refreshSetup(); refreshModels(); refreshModules();
    // Обязательное на месте и микрофон разрешён — первый экран больше не нужен; движки грузит сервис.
    if (setupView.getVisibility() == View.VISIBLE && s.checked && s.coreMissing == 0 && !s.busy()
        && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { show(0); setHint(L.t("Загружаю движки…")); }
  }

  @Override public void onModules() { applyModules(); }

  static void vis(View v, boolean on) { if (v != null) v.setVisibility(on ? View.VISIBLE : View.GONE); }

  /** Спрятать или показать всё, что принадлежит модулям. Выключенный модуль не должен оставлять
   *  кнопку, которая на нажатие отвечает ошибкой «нет модели». */
  void applyModules() {
    if (svc == null) return;
    java.util.Set<String> on = svc.modules;
    boolean tts = on.contains(Modules.TTS), cloud = on.contains(Modules.CLOUD), llm = on.contains(Modules.LLM);
    vis(ttsBox, tts);
    // Повторение озвучки не требует: на слух звучит живой голос, вслух говорите вы (без того и другого — пропуск)
    if (revOpen && revCur == null) nextReview();
    vis(cloudBox, cloud); vis(llmBox, llm);   // группа «Перевод» видна всегда: в ней «быстрее / точнее»
    // Без чтения снимков и облака снимать нечем — кнопка дока только набирает фразу.
    boolean photo = Modules.photo(on);
    if (inputIcon != null) {
      inputIcon.setImageDrawable(icon(photo ? app.falar.R.drawable.ic_camera : app.falar.R.drawable.ic_kbd, look.night ? Look.GOLD : Look.PLUM));
      inputLbl.setText(photo ? L.t("Снимок, текст") : L.t("Набрать"));
    }
    vis(bBetter, Modules.better(on));
    refreshModules(); refreshBetter();
    refreshVoices();                     // и без страницы модулей: голоса и скорость речи — в «Настройках»
  }

  /** Модули: переключатель, размер по манифесту, метка состояния и полоса загрузки — по размерам
   *  файлов на диске, без хэшей: экран перерисовывается часто. */
  void refreshModules() {
    if (svc == null || svc.store == null || modRows.isEmpty()) return;
    ModelStore.State s = mst; boolean busy = s != null && s.busy(), wait = s != null && ModelStore.WAIT.equals(s.phase);
    ModelStore.Item cur = s == null || s.file == null || s.file.isEmpty() ? null : svc.store.byPath(s.file);
    int keys = svc.cloud == null ? 0 : svc.cloud.keys().size();
    uiSync = true;
    for (java.util.Map.Entry<String, ModRow> e : modRows.entrySet()) {
      String m = e.getKey(); ModRow r = e.getValue();
      boolean on = Modules.BASE.equals(m) || svc.mod(m);
      if (!Modules.BASE.equals(m)) r.sw.setChecked(on);
      if (Modules.TTS.equals(m)) {                     // синтез телефона: файлов нет, есть голоса
        SysTts st = svc.sysTts(); boolean loaded = svc.eng != null && !svc.ttsLoading;
        String[] pill = Screen.modPillTts(on, loaded, st != null, st != null && st.has("ru"), st != null && st.has("pt"));
        rows.pill(r.pill, pill[0], pill[1]); r.size.setVisibility(View.GONE); r.barBox.setVisibility(View.GONE);
        r.pill.setOnClickListener("wait".equals(pill[1]) || "no".equals(pill[1]) && on ? x -> voicesDialog() : null);
        continue;
      }
      if (Modules.DENOISE.equals(m)) {                 // модель в самом APK: качать нечего
        r.size.setText(Screen.modSize(Modules.DENOISE_BYTES)); r.size.setVisibility(View.VISIBLE);
        String[] pill = Screen.modPillApk(on); rows.pill(r.pill, pill[0], pill[1]); r.barBox.setVisibility(View.GONE);
        continue;
      }
      long b = svc.store.bytes(m);
      r.size.setText(Screen.modSize(b));
      r.size.setVisibility(b == 0 ? View.GONE : View.VISIBLE);
      boolean onPhone = b > 0 && svc.store.onPhone(m), loading = cur != null && m.equals(cur.module) && busy;
      String[] pill = Screen.modPill(on, b, onPhone, loading, wait, busy, keys);
      rows.pill(r.pill, pill[0], pill[1]);
      // Полоса — у включённого модуля, файлов которого ещё нет: сколько уже на телефоне.
      boolean bar = Screen.modBar(on, b, onPhone);
      r.barBox.setVisibility(bar ? View.VISIBLE : View.GONE);
      if (bar) {
        long d = Math.min(b, svc.store.doneBytes(m));
        r.bar.set(1, 0, d / (float) b);
        r.barLbl.setText(Screen.modBarLabel(d, b));
      }
    }
    uiSync = false;
    refreshVoices();
    long unused = svc.unusedBytes();
    if (bUnused != null) {
      bUnused.setEnabled(unused > 0);
      bUnused.setText(unused > 0 ? L.f("Удалить неиспользуемые · %s МБ", ModelStore.mb(unused)) : L.t("Неиспользуемых нет"));
    }
    if (rowMods != null) {
      int n = 0; for (String m : Modules.CHOICE) if (svc.mod(m)) n++;
      rowMods.sub.setText(L.f("включено %d из %d", n, Modules.CHOICE.size()) + (s == null || !s.checked ? "" : L.t(busy ? " · докачивается" : s.coreMissing == 0 && s.autoMissing == 0 ? " · все модели установлены" : " · не всё скачано")));
      rowMods.sub.setVisibility(View.VISIBLE);
    }
  }

  /** Подпись «Голоса»: какой голос у языка или чего не хватает. */
  void refreshVoices() {
    if (rowVoices == null || svc == null) return;
    syncSpeed(sSpeedRu, speedRu, "ru"); syncSpeed(sSpeedPt, speedPt, "pt");
    SysTts s = svc.sysTts();
    if (s == null) { rowVoices.sub.setText(svc.eng != null && !svc.ttsLoading && svc.mod(Modules.TTS) ? L.t("синтез речи телефона не поднялся") : L.t("голоса телефона, без сети")); return; }
    StringBuilder b = new StringBuilder();
    for (String lang : SysTts.LANGS) {
      if (b.length() > 0) b.append(" · ");
      b.append("ru".equals(lang) ? "RU " : "PT ");
      if (!s.has(lang)) { b.append(L.t(s.missing.getOrDefault(lang, "нет голоса"))); continue; }
      java.util.List<TtsVoices.V> vs = s.choices.get(lang); int k = 0;
      if (vs != null) for (int i = 0; i < vs.size(); i++) if (vs.get(i).name.equals(s.voiceName(lang))) k = i;
      b.append(L.f("голос %d", k + 1));
    }
    rowVoices.sub.setText(b.toString());
  }

  /** «Голоса»: голоса синтеза телефона без сети для русского и португальского — выбранный сразу звучит пробной
   *  фразой. Голоса нет — «скачать» открывает окно движка (у Google — голоса без сети). Синтеза нет вовсе —
   *  настройки синтеза речи Android. */
  void voicesDialog() {
    final SysTts s = svc == null ? null : svc.sysTts();
    if (s == null) {
      new android.app.AlertDialog.Builder(this).setTitle(L.t("Голоса"))
          .setMessage(L.t("Синтез речи телефона не поднялся — перевод виден только на экране. В настройках синтеза речи Android выберите движок, например Google, и скачайте голоса русского и португальского (Бразилия)."))
          .setPositiveButton(L.t("Настройки синтеза"), (d, w) -> openTts(null)).setNegativeButton(L.t("Закрыть"), null).show();
      return;
    }
    final java.util.List<String> labels = new java.util.ArrayList<>(); final java.util.List<String[]> act = new java.util.ArrayList<>();
    for (String lang : SysTts.LANGS) {
      String title = "ru".equals(lang) ? L.t("Русский") : L.t("Португальский");
      java.util.List<TtsVoices.V> vs = s.choices.get(lang);
      if (vs == null || vs.isEmpty()) { labels.add(title + " — " + L.t(s.missing.getOrDefault(lang, "нет голоса")) + L.t(" · скачать")); act.add(new String[]{"install"}); continue; }
      for (int k = 0; k < vs.size(); k++) {
        String n = vs.get(k).name;
        labels.add(title + " · " + L.f("голос %d", k + 1) + (n.equals(s.voiceName(lang)) ? "  ✓" : ""));
        act.add(new String[]{lang, n});
      }
    }
    labels.add(L.t("Скачать другие голоса…")); act.add(new String[]{"install"});
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Голоса озвучки"))
        .setItems(labels.toArray(new String[0]), (d, w) -> { String[] a = act.get(w); if ("install".equals(a[0])) openTts(s); else svc.setTtsVoice(a[0], a[1]); })
        .setNegativeButton(L.t("Закрыть"), null).show();
  }
  /** Окно движка «скачать голоса» или, если его нет, настройки синтеза речи Android. */
  void openTts(SysTts s) {
    try { if (s != null) { startActivity(s.installIntent()); return; } } catch (Throwable ignore) {}
    try { startActivity(new Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
    catch (Throwable t) { setHint(L.t("Не открылись настройки синтеза речи — найдите их в настройках Android: «Синтез речи»")); }
  }

  /** «Удалить неиспользуемые модели» — файлы выключенных модулей. Отдельным действием с вопросом:
   *  выключить модуль и удалить его файлы — разные решения (владелец, 28.09). */
  void unusedDialog() {
    if (svc == null || svc.store == null) return;
    long b = svc.unusedBytes(); if (b == 0) { refreshModules(); return; }
    StringBuilder names = new StringBuilder();
    for (String m : Modules.CHOICE) if (!svc.mod(m) && svc.store.bytes(m) > 0 && svc.store.onPhone(m)) names.append(names.length() > 0 ? ", " : "").append(Modules.title(m));
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Удалить неиспользуемые модели?"))
        .setMessage(L.f("Файлы выключенных модулей: %s. Освободится %s МБ. "
                  + "Если модуль потом включить, его файлы скачаются заново.", names.length() > 0 ? names : L.t("частично скачанные"), ModelStore.mb(b)))
        .setPositiveButton(L.t("удалить"), (d, w) -> svc.removeUnusedModels())
        .setNegativeButton(L.t("отмена"), null).show();
  }

  // ---- первый запуск и файлы моделей ------------------------------------------------------
  /** Быстрая проверка по манифесту из APK: наличие и размер, без хэшей — решить, показывать ли первый экран. */
  boolean quickModelsOk() {
    try (java.io.InputStream in = getAssets().open("models_manifest.json")) {
      java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); byte[] b = new byte[1 << 14]; int n;
      while ((n = in.read(b)) > 0) bo.write(b, 0, n);
      ModelStore ms = new ModelStore(new java.io.File(getExternalFilesDir(null), "models"), new String(bo.toByteArray(), "UTF-8"), () -> false, null, x -> {});
      return ms.quick("core").complete();
    } catch (Throwable t) { return true; }
  }
  View buildSetup() {
    ScrollView sv = new ScrollView(this);
    LinearLayout v = new LinearLayout(this); v.setOrientation(LinearLayout.VERTICAL); v.setPadding(40, 40, 40, 40); sv.addView(v);
    TextView t = new TextView(this); t.setText("Falar"); t.setTextSize(34); t.setTypeface(null, Typeface.BOLD); v.addView(t);
    TextView sub = new TextView(this); sub.setTextSize(16); sub.setText(L.t("Переводчик разговора: бразильский португальский ↔ русский, без интернета.")); v.addView(sub);
    TextView warn = new TextView(this); warn.setTextSize(15); warn.setPadding(0, 24, 0, 24);
    warn.setText(L.t("Приложение слушает микрофон и распознаёт речь всех, кто рядом, — предупредите собеседника. "
               + "Распознавание, перевод и голос работают на телефоне: в интернет ничего не уходит, кроме загрузки моделей сейчас, "
               + "облачного пересмотра и статистики для разработчика — их включают отдельно и только с вашего согласия."));
    v.addView(warn);
    TextView h1 = new TextView(this); h1.setTextSize(17); h1.setTypeface(null, Typeface.BOLD); h1.setText(L.t("1. Микрофон")); v.addView(h1);
    setupMic = new TextView(this); setupMic.setTextSize(15); v.addView(setupMic);
    bSetupMic = new Button(this); bSetupMic.setText(L.t("разрешить микрофон")); v.addView(bSetupMic);
    // Модули: что ставить. Отмечено под этот телефон (Modules.defaults); всё меняется потом
    // в «Системе» → «Модули», и включённое туда же докачивается само.
    TextView hm = new TextView(this); hm.setTextSize(17); hm.setTypeface(null, Typeface.BOLD); hm.setPadding(0, 24, 0, 0); hm.setText(L.t("2. Что нужно")); v.addView(hm);
    TextView base = new TextView(this); base.setTextSize(15); base.setPadding(0, 8, 0, 0);
    base.setText("✓ " + Modules.title(Modules.BASE) + " — " + Modules.what(Modules.BASE)); v.addView(base);
    java.util.Set<String> pre = Modules.defaults(totalRam());
    for (String m : Modules.CHOICE) {
      CheckBox cb = new CheckBox(this); cb.setTextSize(15); cb.setText(Modules.title(m)); cb.setChecked(pre.contains(m)); v.addView(cb); setupChecks.put(m, cb);
      TextView w = new TextView(this); w.setTextSize(12); w.setTextColor(look.soft); w.setPadding(dp(32), 0, 0, dp(4)); w.setText(Modules.what(m)); v.addView(w);
      cb.setOnCheckedChangeListener((vv, on) -> refreshSetup());
    }
    TextView h2 = new TextView(this); h2.setTextSize(17); h2.setTypeface(null, Typeface.BOLD); h2.setPadding(0, 24, 0, 0); h2.setText(L.t("3. Модели")); v.addView(h2);
    setupText = new TextView(this); setupText.setTextSize(15); v.addView(setupText);
    tSetupAny = new ToggleButton(this); tSetupAny.setTextOn(L.t("качать и по мобильной сети: ВКЛ")); tSetupAny.setTextOff(L.t("качать и по мобильной сети: выкл"));
    tSetupAny.setChecked(prefs.getBoolean("models_any_net", false)); v.addView(tSetupAny);
    tSetupAny.setOnCheckedChangeListener((vv, on) -> setAnyNet(on));
    LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL);
    bSetupDl = new Button(this); bSetupDl.setText(L.t("скачать")); bSetupDl.setEnabled(false); row.addView(bSetupDl, new LinearLayout.LayoutParams(0, -2, 1f));
    bSetupStop = new Button(this); bSetupStop.setText(L.t("стоп")); bSetupStop.setVisibility(View.GONE); row.addView(bSetupStop, new LinearLayout.LayoutParams(-2, -2));
    v.addView(row);
    setupBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); setupBar.setMax(1000); setupBar.setVisibility(View.GONE); v.addView(setupBar);
    setupProg = new TextView(this); setupProg.setTextSize(14); setupProg.setTextColor(look.dim); v.addView(setupProg);
    for (Button b : new Button[]{bSetupMic, bSetupDl, bSetupStop}) style(b);
    bSetupMic.setOnClickListener(vv -> askMic());
    bSetupDl.setOnClickListener(vv -> { if (svc != null) svc.setupModules(setupChoice()); });
    bSetupStop.setOnClickListener(vv -> { if (svc != null) svc.cancelModels(); });
    return sv;
  }
  /** Отмеченное на первом экране. */
  java.util.Set<String> setupChoice() {
    java.util.Set<String> on = new java.util.LinkedHashSet<>();
    for (String m : Modules.CHOICE) { CheckBox cb = setupChecks.get(m); if (cb != null && cb.isChecked()) on.add(m); }
    return on;
  }
  long totalRam() {
    try { android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo(); getSystemService(android.app.ActivityManager.class).getMemoryInfo(mi); return mi.totalMem; }
    catch (Throwable t) { return 0; }
  }
  void askMic() {
    if (micForever) {   // отказано с «больше не спрашивать» — система диалог не покажет
      startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + getPackageName())));
      return;
    }
    java.util.List<String> perms = new java.util.ArrayList<>();
    perms.add(Manifest.permission.RECORD_AUDIO);
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) perms.add("android.permission.POST_NOTIFICATIONS");
    requestPermissions(perms.toArray(new String[0]), 1);
  }
  void setAnyNet(boolean on) {
    prefs.edit().putBoolean("models_any_net", on).apply();
    if (svc != null) svc.setAnyNet(on);
    if (tAnyNet != null && tAnyNet.isChecked() != on) tAnyNet.setChecked(on);
    if (tSetupAny != null && tSetupAny.isChecked() != on) tSetupAny.setChecked(on);
  }
  String progressLine(ModelStore.State s) {
    String d = ModelStore.describe(s);
    if (ModelStore.WAIT.equals(s.phase)) d += "\n" + L.t("Нужен Wi-Fi без учёта трафика — или включите «качать и по мобильной сети»");
    if (!s.errors.isEmpty() && !s.busy()) d += "\n" + String.join("\n", s.errors);
    return d;
  }
  void refreshSetup() {
    if (setupView == null) return;
    boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    setupMic.setText(mic ? L.t("✓ разрешён") : micForever ? L.t("Доступ запрещён — включите микрофон в настройках приложения.") : L.t("Без микрофона слушать нечем. Разрешение спросит система."));
    bSetupMic.setText(micForever && !mic ? L.t("открыть настройки приложения") : L.t("разрешить микрофон")); bSetupMic.setVisibility(mic ? View.GONE : View.VISIBLE);
    ModelStore.State s = mst; boolean busy = s != null && s.busy();
    if (!setupSynced && svc != null && svc.modulesChosen) {       // выбор уже был (загрузку прервали) — показать его, а не умолчания
      setupSynced = true;
      for (String m : Modules.CHOICE) { CheckBox cb = setupChecks.get(m); if (cb != null) cb.setChecked(svc.mod(m)); }
    }
    long need = svc != null && svc.store != null ? svc.store.needBytes(setupChoice()) : 0;
    if (!mic) setupText.setText(L.t("Модели — после разрешения микрофона: перевод речи и выбранные модули."));
    else if (svc == null || s == null || !s.checked) setupText.setText(L.t("Проверяю, что уже лежит на телефоне…"));
    else if (s.coreMissing == 0 && !busy) setupText.setText(L.t("✓ модели на месте"));
    else setupText.setText(L.f("Скачать %s МБ: перевод речи и отмеченные модули. Качается с Hugging Face один раз; "
                         + "по умолчанию только по Wi-Fi. Можно остановить и продолжить позже с того же места.", ModelStore.mb(need)));
    bSetupDl.setEnabled(mic && svc != null && s != null && s.checked && !busy && s.coreMissing > 0);
    bSetupDl.setText(s != null && ModelStore.PAUSED.equals(s.phase) ? L.t("продолжить") : need > 0 ? L.f("скачать %s МБ", ModelStore.mb(need)) : L.t("скачать"));
    bSetupStop.setVisibility(busy ? View.VISIBLE : View.GONE);
    setupBar.setVisibility(s != null && (busy || ModelStore.PAUSED.equals(s.phase)) ? View.VISIBLE : View.GONE);
    if (s != null && s.total > 0) setupBar.setProgress((int) (s.done * 1000 / s.total));
    setupProg.setText(s == null ? "" : progressLine(s));
  }
  /** Строка над модулями: «Все модели установлены · 14 из 14» или ход докачки со «Стоп». */
  void refreshModels() {
    if (modsSum == null) return;
    ModelStore.State s = mst;
    int core = svc == null || svc.store == null ? 0 : svc.store.tier("core").size();
    int col = look.night ? Look.MINT : 0xFF1E9E77;
    android.graphics.drawable.Drawable ok = icon(app.falar.R.drawable.ic_check, col), dl = icon(app.falar.R.drawable.ic_download, rows.ink());
    ok.setBounds(0, 0, dp(18), dp(18)); dl.setBounds(0, 0, dp(18), dp(18));
    if (s == null || !s.checked) {
      modsSum.setText(L.t("Проверяю файлы…")); modsSum.setCompoundDrawables(null, null, null, null);
      bModelsVerify.setEnabled(false); bModelsStop.setVisibility(View.GONE); modelsLbl.setVisibility(View.GONE); return;
    }
    boolean busy = s.busy(), check = ModelStore.CHECK.equals(s.phase);
    String[] sum = Screen.modelsSum(true, check, busy, ModelStore.WAIT.equals(s.phase), s.done, s.total, s.coreMissing, s.autoMissing, core, s.coreBytes, s.autoBytes);
    modsSum.setText(sum[0]); modsSum.setCompoundDrawables("ok".equals(sum[1]) ? ok : dl, null, null, null);
    // Ошибки и остановка — строкой под ней: причина видна там, где смотрят.
    String extra = !s.errors.isEmpty() && !busy ? String.join("\n", s.errors) : ModelStore.PAUSED.equals(s.phase) ? s.message : "";
    modelsLbl.setText(extra); modelsLbl.setVisibility(extra.isEmpty() ? View.GONE : View.VISIBLE);
    bModelsUp.setVisibility(s.upgrade > 0 && !busy ? View.VISIBLE : View.GONE);
    bModelsUp.setText(L.f("Облегчить перевод · %s МБ", ModelStore.mb(s.upgradeBytes)));
    bModelsStop.setVisibility(busy && !check ? View.VISIBLE : View.GONE);
    bModelsVerify.setEnabled(!busy);
    bModelsVerify.setText(check ? L.t("Проверяю…") : L.t("Проверить файлы"));
    refreshModules();
  }
  /** «Облегчить перевод»: новые файлы перевода вместо прежних — перевод занимает на полгигабайта меньше
   *  памяти, и уточнитель чаще помещается рядом. Качается по выбору: 305 МБ — не мелочь. */
  void upgradeDialog() {
    if (svc == null || svc.store == null) return;
    ModelStore.State s = mst; long mb = s == null ? 0 : s.upgradeBytes;
    new android.app.AlertDialog.Builder(this).setTitle(L.t("Облегчить перевод"))
        .setMessage(L.f("Перевод займёт примерно на 500 МБ меньше памяти телефона, а уточнителю чаще хватит места рядом с ним. "
                  + "Скачать %s МБ; после проверки прежние файлы перевода удалятся и освободят около 736 МБ. "
                  + "Новый способ заработает при следующем запуске приложения. Переводы те же почти всегда: на проверке совпали 96 %% фраз.", ModelStore.mb(mb)))
        .setPositiveButton(L.t("скачать"), (d, w) -> { if (svc != null) new Thread(svc::downloadUpgrade, "upgrade").start(); })
        .setNegativeButton(L.t("не сейчас"), null).show();
  }
  /** Португальская сторона всегда крупно, русская мелко — независимо от направления перевода. */
  @Override public void onTurn(String dir, String src, String dst, boolean refined) {
    boolean srcIsPt = dir.startsWith("pt");
    String pt = srcIsPt ? src : dst, ru = srcIsPt ? dst : src;
    refreshHist();                      // список строится из самого разговора, а не копится в строке
    TranslatorService.Doubt ld = svc == null ? null : svc.lastDoubt;
    int[] dz = ld == null ? new int[0] : ld.of(src);
    setDoubt(srcIsPt, src, dz, 0);
    showBig(pt, dir, refined);
    smallRu.setText(srcIsPt ? ru : doubtful(ru, dz, 0)); setWho(dir); refreshAgain();
    String wl = lastWhoLabel();
    setHint((wl.isEmpty() ? L.t(srcIsPt ? "собеседник" : "вы") : wl) + (refined ? L.t(" · уточнено") : ""));
    refreshBetter();
  }

  /** Ход работы. Живой перевод и уточнитель относятся к реплике — их ход в ней самой: отрезки
   *  «распознаю · перевожу · уточняю» и подпись этапа на месте её кнопок (решение владельца 01.10).
   *  Облако пересматривает весь разговор, загрузка — модели, поэтому их ход — в шапке: подпись вместо
   *  строки состояния и полоса по её нижнему краю. Полосы стоят на месте и меняются только с ходом:
   *  бегущая полоса перерисовывала весь экран на каждом кадре. */
  String convBusy; long cloudFrom; long cloudTypical;
  /** Загрузка движков: этап, их число, что грузится, когда этап начался; сколько этапы шли в прошлый
   *  раз (load_ms, пишет сервис): по ним отрезок идёт и внутри этапа, а в подписи — «ещё ≈ N с». */
  int loadK = -1, loadN; String loadWhat; long loadFrom; long[] loadMs;
  final Runnable loadTick = new Runnable() { public void run() {
    if (loadK < 0) return;
    long[] ms = loadMs; int n = loadN, k = Math.min(loadK, n - 1);
    long el = android.os.SystemClock.uptimeMillis() - loadFrom;
    stageBar.set(n, k, Screen.loadFrac(ms, n, k, el));
    busyLbl.setText(Screen.NPU_STAGE.equals(loadWhat) ? Screen.npuCaption(el, ms[0]) : Screen.loadCaption(loadWhat, Screen.loadLeft(ms, n, k, el)));
    ui.postDelayed(this, 500);
  }};
  final Runnable cloudTick = new Runnable() { public void run() {
    if (cloudFrom == 0) return;
    long ms = android.os.SystemClock.uptimeMillis() - cloudFrom;
    // Точного хода у облака нет — это один запрос (Screen.cloudFrac, cloudCaption).
    stageBar.set(1, 0, Screen.cloudFrac(ms, cloudTypical));
    busyLbl.setText(Screen.cloudCaption(ms, cloudTypical));
    ui.postDelayed(this, 1000);
  }};
  @Override public void onBusy(String kind, String what, int done, int total) {
    if (busyRow == null) return;
    // Загрузка движков — тем же видом, что ход перевода и снимка (владелец 01.10: «надо сохранить
    // стиль»): отрезки этапов «распознавание · перевод · озвучка · словарь» на месте кнопок реплики и
    // подпись с тем, сколько осталось.
    if (what != null && "load".equals(kind)) {
      busyRow.setVisibility(View.VISIBLE); chipsRow.setVisibility(View.INVISIBLE);
      if (loadK < 0) {
        // первая сборка графа NPU — свой этап: ждать столько, сколько шла прошлая (TranslatorService.npuFirst)
        loadMs = Screen.NPU_STAGE.equals(what) ? new long[]{prefs.getLong("npu_build_ms", Screen.NPU_BUILD_EXPECT_MS)}
                                               : Screen.loadExpect(prefs.getString("load_ms", ""), total);
        ui.post(loadTick);
      }
      if (done != loadK) { loadK = done; loadFrom = android.os.SystemClock.uptimeMillis(); }
      loadN = Math.max(1, total); loadWhat = what;
      return;
    }
    if (loadK >= 0) { loadK = -1; ui.removeCallbacks(loadTick); }
    // Улучшение облаком — там же и так же, как загрузка и перевод (владелец 01.10: «переделать
    // индикатор аналогично»): отрезок по времени ответа модели и подпись «Улучшаю в облаке · ещё ≈ N с».
    int at = Screen.where(kind, what);
    boolean reply = at == Screen.REPLY, cloud = reply && "cloud".equals(kind), models = at == Screen.BAR;
    busyRow.setVisibility(reply ? View.VISIBLE : View.INVISIBLE);
    chipsRow.setVisibility(reply ? View.INVISIBLE : View.VISIBLE);
    if (reply && !cloud) {
      // Этап — по тому, что идёт: распознавание (и чтение снимка), перевод, уточнение.
      stageBar.set(3, Screen.stage(kind, what), Screen.stageFrac(done, total));
      busyLbl.setText(Screen.stageCaption(what, done, total));
    }
    if (cloud) {
      if (cloudFrom == 0) {
        cloudFrom = android.os.SystemClock.uptimeMillis();
        long typ = 0;
        try { Cloud c = svc == null ? null : svc.cloud; if (c != null) typ = c.metaOf(c.next()).ms; } catch (Throwable t) { typ = 0; }
        cloudTypical = Screen.cloudTypical(typ);
        ui.post(cloudTick);
      }
    } else { cloudFrom = 0; ui.removeCallbacks(cloudTick); }
    // Загрузки моделей — в шапке: они идут минутами и закрыли бы кнопки реплики на всё это время.
    if (models) { convBusy = Screen.busyText(what); abProg.set(1, 0, total > 0 ? done / (float) total : 0f); } else convBusy = null;
    refreshHint();
  }
  @Override protected void onDestroy() {
    // Окно «Что нового» уходит вместе с экраном, но не считается прочитанным: пересозданный экран
    // (поворот, тема, камера) покажет его снова. Иначе оно терялось бы при первом же повороте.
    if (newsBox != null) { android.app.AlertDialog d = newsBox; newsBox = null; d.dismiss(); }
    unbindSvc(); super.onDestroy();
  }
}
