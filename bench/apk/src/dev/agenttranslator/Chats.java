package dev.agenttranslator;

import java.io.*;
import java.util.*;
import org.json.*;

/** Разговоры — по одному на собеседника, а не «сессия до сброса». Встретили того же человека
 *  снова — открыли его разговор и продолжили с того места, вместе с накопленным контекстом.
 *
 *  Отсюда два следствия в устройстве:
 *  — разговор пишется на диск после каждой реплики, а не при закрытии: переключение должно быть
 *    мгновенным и безопасным, а приложение может умереть в любой момент;
 *  — открытие разговора возвращает его реплики в работу, чтобы уточнитель видел прежний контекст.
 *
 *  Улучшение переводов задним числом делается для разговора, из которого ушли: первая реплика
 *  переводилась вслепую, а когда разговор дочитан целиком, видно, о чём шла речь.
 *
 *  Кроме реплик разговор держит **тему** (`topic`, короткая строка от облака) и **глоссарий**
 *  (`terms`, пары слов от облака или инструктивной модели): они нужны уточнителю и следующему
 *  облачному запросу, а не OPUS-MT, до которого подсказки не доходят. Оба поля необязательные —
 *  старый файл без них читается как раньше. Облачные пары других разговоров уточнитель тоже видит
 *  (pastTerms): новый разговор начинается с пустого глоссария, а термины у одних и тех же людей повторяются.
 *
 *  **Память** (`memo`, `memoBy`) — ключевые детали разговора для уточнителя: роли, место,
 *  договорённости. Пишет её облачный пересмотр, дополняя прежнюю, или человек; написанное
 *  человеком автоматика не перезаписывает (см. Memo). Поле тоже необязательное.
 *
 *  Реплика: `dir`, `src`, `dst`, `at`, необязательно `fixed` (улучшенный перевод), `by` (кто
 *  улучшил: user/cloud/llm) и `who` (номер голоса разговора, если голос опознан: «2» —
 *  собеседник 2). Правка человека (`by=user`) для автоматики неприкосновенна.
 *
 *  **Голоса** (`voices`, с 0.27) — слепки тех, кто говорил в этом разговоре кнопкой FALAR (Voices):
 *  по ним слушание отличает участников от чужих голосов вокруг. Живут только в файле разговора и
 *  удаляются вместе с ним. Поле необязательное.
 *
 *  Реплика со снимка (с 0.24) несёт ещё `photo`: имя файла в files/photos, размер снимка и
 *  абзацы с их прямоугольниками — по ним перевод рисуется поверх фото (PhotoView). Это не
 *  диалог: в рабочую историю уточнителя, в облачный пересмотр и в «кто говорит» такие реплики
 *  не идут (dialog(), tail()). Файл снимка удаляется вместе с репликой и с разговором.
 *
 *  **Живой звук** (`audio`, с 0.29) — имя файла в files/audio: португальская речь собеседника, какой
 *  её слышал распознаватель (ClipCodec). Пишется, только если человек включил «Хранить звук
 *  собеседников»; удаляется вместе с репликой и разговором, как снимок. Имя, а не метка `at`: правка
 *  исходника даёт реплике новую метку, а перенос в другой разговор не должен терять звук. При звуке может
 *  быть `cuts` — где реплика делится на предложения, мс от начала звука (Clips.cuts): по ним «Слова» играют
 *  живой голос одного предложения.
 *
 *  **Сомнительные слова** (`doubt`, с 0.35) — где в исходнике распознаватель сам не уверен (WordConf): пары
 *  «начало-конец» знаков через запятую, «5-9,17-23». Экран красит эти слова цветом. Правка исходника человеком
 *  поле стирает: пометки распознавателя к новому тексту не относятся.
 *
 *  **Переспросили** (`again`, метка времени, с 0.36) — по этой реплике собеседника попросили повторить
 *  (RepeatAsk, экспериментально): в списке она с «🔁», «Слова» её не берут — расслышана плохо; в ряду all() — поле
 *  11, метка времени (пусто — не переспрашивали).
 *
 *  **Стенд** (`stand: 1`, с 0.29) — реплика пришла со стендового прогона (подача записи, комнатный
 *  прогон в молчаливом режиме). Из разговора не удаляется, но «Слова» её не считают: на 02.10 треть
 *  реплик в разговорах владельца была корпусом прогонов, и частоты врали.
 *
 *  Всё лежит на устройстве: это транскрипты приватных разговоров людей, которые не знают,
 *  что их записывают (§7 плана). */
public class Chats {
  public static final int KEEP = 500;
  public static final String BY_USER = "user", BY_CLOUD = "cloud", BY_LLM = "llm";
  final File dir;
  public long current;
  public String name = "";
  public volatile String topic = "";
  /** Ключевые детали разговора и кто их написал: cloud, llm или user. */
  public volatile String memo = "", memoBy = "";
  JSONArray turns = new JSONArray();          // в Android у JSONArray нет clear(), пересоздаём
  JSONArray terms = new JSONArray();
  /** Голоса разговора (см. Voices); свой замок у самого списка. */
  public volatile Voices voices = new Voices();

  public Chats(File filesDir) {
    dir = new File(filesDir, "chats");
    dir.mkdirs();                             // каталог создаёт приложение: от adb он был бы недоступен
    List<String[]> l = list();
    if (l.isEmpty()) { current = System.currentTimeMillis(); save(); }
    else { open(Long.parseLong(l.get(0)[0])); }   // продолжаем последний, а не начинаем пустой
  }

  /** Пустой разговор, из которого уходят, не нужен: он не про человека, а про случайное нажатие.
   *  Удаляем при уходе — это плата за то, что новый пишется на диск сразу. */
  synchronized void dropIfEmpty() { if (turns.length() == 0 && name.isEmpty()) file(current).delete(); }

  /** Достигнут ли потолок на прошлой записи — сервису, чтобы сказать об этом вслух. */
  public volatile boolean rolled = false;

  public synchronized void add(String dirn, String src, String dst) { add(dirn, src, dst, null, System.currentTimeMillis()); }

  /** `at` приходит снаружи: служба создаёт рабочую реплику с той же меткой, по ней потом сшиваются правки. */
  public synchronized void add(String dirn, String src, String dst, String who, long at) {
    try { add(turn(dirn, src, dst, who, at)); } catch (JSONException ignore) {}
  }

  synchronized void add(JSONObject x) {
    // Потолок был тихим: на 500-й реплике добавление просто переставало работать, и всё
    // сказанное дальше исчезало без единого слова. Теперь разговор продолжается в новом,
    // с тем же именем и пометкой, — данные не теряются, а файл не растёт без предела.
    if (turns.length() >= KEEP) {
      String was = name, m = memo, mb = memoBy, tp = topic; JSONArray tm = terms; Voices vs = voices;
      newChat(was.isEmpty() ? "" : was + L.t(" · продолжение"));
      // Продолжение — тот же разговор: память, тема и глоссарий переходят в него. Иначе на 500-й
      // реплике уточнитель посреди разговора начинал бы с чистого листа.
      memo = m; memoBy = mb; topic = tp; terms = tm; voices = vs;   // и те же люди
      rolled = true;
    }
    turns.put(x);
    save();
  }

  static JSONObject turn(String dirn, String src, String dst, String who, long at) throws JSONException {
    JSONObject x = new JSONObject().put("dir", dirn).put("src", src).put("dst", dst).put("at", at);
    if (who != null && !who.isEmpty()) x.put("who", who);
    return x;
  }

  /** Реплика, сказанная в разговоре `id`, — туда и пишется, даже если за время распознавания
   *  человек уже переключился на другой. Раньше она попадала в новый разговор: окно около двух
   *  секунд, и чужая фраза портила контекст обоим. */
  public synchronized boolean addTo(long id, String dirn, String src, String dst, String who, long at) {
    try { return addTurn(id, turn(dirn, src, dst, who, at)); } catch (JSONException e) { return false; }
  }

  /** Реплика готовым объектом — например, со снимком — в разговор `id`, как addTo. */
  public synchronized boolean addTurn(long id, JSONObject x) {
    if (id == current) { add(x); return true; }
    try {
      JSONObject o = load(id);
      if (o == null) return false;                    // разговор удалили — реплике некуда лечь
      JSONArray t = o.optJSONArray("turns"); if (t == null) t = new JSONArray();
      t.put(x);
      o.put("turns", t).put("saved", System.currentTimeMillis());
      write(file(id), o.toString());
      return true;
    } catch (Exception e) { return false; }
  }

  /** Фраза кнопкой FALAR в текущем разговоре: чей это голос (Voices.enroll). Новый голос получает
   *  номер после всех, что уже встречались в репликах: номера забытых голосов не переиспользуются,
   *  иначе «собеседник 1» в старых репликах и новый «собеседник 1» были бы разными людьми. */
  public synchronized Voices.Voice enroll(float[] e, String lang, long at) {
    Voices.Voice v = voices.enroll(e, lang, at, nextVoice());
    placeFirst(v); save(); return v;
  }
  /** Номер для нового голоса: после всех голосов и всех номеров в репликах. */
  int nextVoice() {
    int next = voices.maxN();
    for (int k = 0; k < turns.length(); k++) {
      JSONObject x = turns.optJSONObject(k); String w = x == null ? "" : x.optString("who", "");
      if (w.matches("\\d{1,4}")) next = Math.max(next, Integer.parseInt(w));
    }
    return next + 1;
  }
  /** Слушание: принятый кусок голоса v (null — новый человек) — в голоса текущего разговора (Voices.heard).
   *  Файл здесь не пишется: реплика ложится следом (addTurn) и пишет его сама. Номер, который голос получил
   *  сейчас, ставится и его первой реплике. */
  public synchronized Voices.Voice heard(float[] e, Voices.Voice v, String lang, long at) {
    Voices.Voice r = voices.heard(e, v, lang, at, nextVoice());
    placeFirst(r); return r;
  }
  /** Голос получил номер — его первой реплике слушания тоже (метка first). Номер ставится один раз: реплики
   *  уже нет — метка всё равно снимается. true — подпись поставлена. */
  boolean placeFirst(Voices.Voice v) {
    if (v == null || v.n <= 0 || v.first == 0) return false;
    long at = v.first; v.first = 0;
    for (int k = turns.length() - 1; k >= 0; k--) {
      JSONObject x = turns.optJSONObject(k);
      if (x == null || x.optLong("at", -1) != at) continue;
      if (!x.optString("who", "").isEmpty()) return false;       // подпись уже есть — не трогаем
      try { x.put("who", String.valueOf(v.n)); return true; } catch (JSONException e) { return false; }
    }
    return false;
  }
  /** Номер голоса у реплики текущего разговора по её метке: голос фразы кнопкой узнаётся уже после
   *  того, как реплика легла, — перевод отпечатка не ждёт. false — такой реплики уже нет. */
  public synchronized boolean setWho(long at, String who) {
    for (int k = turns.length() - 1; k >= 0; k--) {
      JSONObject x = turns.optJSONObject(k);
      if (x == null || x.optLong("at", -1) != at) continue;
      try { x.put("who", who); } catch (JSONException e) { return false; }
      save(); return true;
    }
    return false;
  }
  /** Забыть голоса текущего разговора; номера в репликах остаются подписями. Сколько было. */
  public synchronized int clearVoices() { int n = voices.clear(); save(); return n; }
  /** Имя голоса: by = user — вписал человек (автоматика его не трогает), auto — нашлось в разговоре. */
  public synchronized boolean nameVoice(int n, String nm, String by) { boolean ok = voices.name(n, nm, by); if (ok) save(); return ok; }
  /** О чём говорит каждый голос — от пересмотра разговора: номер → строка. */
  public synchronized int voiceSays(Map<Integer, String> m) {
    int n = 0; for (Map.Entry<Integer, String> x : m.entrySet()) if (voices.says(x.getKey(), x.getValue())) n++;
    if (n > 0) save(); return n;
  }

  /** Каталог снимков при репликах «📷»: рядом с разговорами, внутри файлов приложения. */
  public File photos() { return new File(dir.getParentFile(), "photos"); }

  /** Снимок реплики idx текущего разговора — {file, w, h, blocks} — или null. */
  public synchronized JSONObject photo(int idx) {
    JSONObject x = idx < 0 || idx >= turns.length() ? null : turns.optJSONObject(idx);
    JSONObject p = x == null ? null : x.optJSONObject("photo");
    try { return p == null ? null : new JSONObject(p.toString()); } catch (JSONException e) { return null; }
  }

  /** Удалить файлы снимков у реплик массива: вместе с репликой или разговором уходит и фото —
   *  иначе копии чужих вывесок и переписок копились бы в приложении без видимой ссылки. */
  void dropPhotos(JSONArray t, int from, int to) {
    for (int k = from; k < to && t != null && k < t.length(); k++) {
      JSONObject x = t.optJSONObject(k), p = x == null ? null : x.optJSONObject("photo");
      String f = p == null ? "" : p.optString("file", "");
      if (!f.isEmpty() && !f.contains("/")) new File(photos(), f).delete();
    }
  }

  /** Каталог живого звука реплик (поле `audio`): рядом с разговорами и снимками. */
  public File audio() { return new File(dir.getParentFile(), "audio"); }

  /** Файл звука реплики idx текущего разговора, если он записан (в любом формате, Clips.find); иначе null. */
  public synchronized File audioOf(int idx) {
    JSONObject x = idx < 0 || idx >= turns.length() ? null : turns.optJSONObject(idx);
    return x == null ? null : Clips.find(audio(), x.optString("audio", ""));
  }

  /** Где реплика idx текущего разговора делится на предложения (поле `cuts`, мс от начала звука) или null. */
  public synchronized int[] cutsOf(int idx) {
    JSONObject x = idx < 0 || idx >= turns.length() ? null : turns.optJSONObject(idx);
    JSONArray a = x == null ? null : x.optJSONArray("cuts");
    if (a == null) return null;
    int[] out = new int[a.length()]; for (int k = 0; k < out.length; k++) out[k] = a.optInt(k);
    return out;
  }

  /** Звук, удалённый вместе с репликой раньше, чем его успели записать (запись идёт в фоне после
   *  реплики): запись его не оставит (claimAudio). Без этого файл появлялся уже без реплики. */
  final Set<String> droppedAudio = new HashSet<>();
  /** Растёт на каждом «Удалить звук»: запись, начатая до него, своё не оставляет. */
  public volatile int audioGen = 0;

  /** Удалить звук у реплик массива — вместе с репликой или разговором, как снимок; в любом формате и
   *  недописанный. Файла ещё нет — имя запоминается, и фоновая запись его не оставит. */
  synchronized void dropAudio(JSONArray t, int from, int to) {
    for (int k = from; k < to && t != null && k < t.length(); k++) {
      JSONObject x = t.optJSONObject(k); String f = x == null ? "" : x.optString("audio", "");
      if (f.isEmpty() || f.contains("/")) continue;
      String b = Clips.base(f); boolean had = false;
      for (String e : Clips.EXTS) {
        had |= new File(audio(), b + "." + e).delete();
        new File(audio(), b + "." + e + ".part").delete();
      }
      if (!had) droppedAudio.add(b);
    }
  }

  /** Фоновая запись звука закончилась: оставить ли файл. false — реплику удалили, пока он писался. */
  public synchronized boolean claimAudio(String name) { return !droppedAudio.remove(Clips.base(name)); }

  /** Имена звука (без расширения, Clips.base), на которые ссылаются реплики всех разговоров. Замок
   *  разговоров — только на время чтения каждого: уборка идёт в фоне, а экран ждать не должен. */
  Set<String> audioRefs() {
    Set<String> out = new HashSet<>();
    List<String[]> l; long cur; String own;
    synchronized (this) { l = list(); cur = current; own = turns.toString(); }
    for (String[] c : l) {
      long id = Long.parseLong(c[0]);
      JSONArray t;
      try { if (id == cur) t = new JSONArray(own); else { JSONObject o = load(id); t = o == null ? null : o.optJSONArray("turns"); } }
      catch (JSONException e) { t = null; }
      for (int k = 0; t != null && k < t.length(); k++) {
        JSONObject x = t.optJSONObject(k); String f = x == null ? "" : x.optString("audio", "");
        if (!f.isEmpty()) out.add(Clips.base(f));
      }
    }
    return out;
  }

  /** Убрать файлы звука, на которые не ссылается ни одна реплика: стенд удаляет свои разговоры
   *  мимо приложения (adb), а прерванная запись оставляет «.part». Свежее minAgeMs не трогается —
   *  его, может быть, ещё дописывают. Файлов нет — разговоры не читаются вовсе. Возвращает {файлов, байт}. */
  public long[] sweepAudio(long minAgeMs) {
    File[] fs = audio().listFiles();
    if (fs == null || fs.length == 0) return new long[]{0, 0};
    Set<String> refs = audioRefs();
    long now = System.currentTimeMillis(), n = 0, bytes = 0;
    for (File f : fs) {
      if (refs.contains(Clips.base(f.getName())) || now - f.lastModified() < minAgeMs) continue;
      long len = f.length();
      if (f.delete()) { n++; bytes += len; }
    }
    return new long[]{n, bytes};
  }

  /** Сколько занимает живой звук: {реплик со звуком, байт}. Реплика — по имени без расширения: её
   *  недописанный файл и готовый — одна реплика. */
  public long[] audioSize() {
    File[] fs = audio().listFiles();
    Set<String> names = new HashSet<>(); long bytes = 0;
    for (int k = 0; fs != null && k < fs.length; k++) if (fs[k].isFile()) { names.add(Clips.base(fs[k].getName())); bytes += fs[k].length(); }
    return new long[]{names.size(), bytes};
  }

  /** «Удалить звук, оставить текст»: у реплик всех разговоров снимается `audio`, файлы удаляются.
   *  Возвращает, сколько было: {реплик со звуком, байт}. */
  public synchronized long[] dropAllAudio() {
    audioGen++;
    for (String[] c : list()) {
      long id = Long.parseLong(c[0]);
      try {
        if (id == current) { if (unsetAll(turns, "audio") > 0) save(); continue; }
        JSONObject o = load(id); JSONArray t = o == null ? null : o.optJSONArray("turns");
        if (t != null && unsetAll(t, "audio") > 0) write(file(id), o.toString());
      } catch (Exception ignore) {}
    }
    long[] was = audioSize();
    File[] fs = audio().listFiles();
    for (int k = 0; fs != null && k < fs.length; k++) fs[k].delete();
    return was;
  }

  static int unsetAll(JSONArray t, String key) {
    int n = 0;
    for (int k = 0; k < t.length(); k++) { JSONObject x = t.optJSONObject(k); if (x != null && x.has(key)) { x.remove(key); n++; } }
    return n;
  }

  /** Пометить реплики стенда: разговор → метки `at`. Возвращает, сколько реплик получили метку. */
  public synchronized int markStand(Map<Long, Set<Long>> ats) {
    int n = 0;
    for (Map.Entry<Long, Set<Long>> e : ats.entrySet()) {
      long id = e.getKey();
      try {
        JSONObject o = id == current ? null : load(id);
        JSONArray t = id == current ? turns : o == null ? null : o.optJSONArray("turns");
        int m = 0;
        for (int k = 0; t != null && k < t.length(); k++) {
          JSONObject x = t.optJSONObject(k);
          if (x != null && e.getValue().contains(x.optLong("at", -1)) && x.optInt("stand", 0) != 1) { x.put("stand", 1); m++; }
        }
        if (m == 0) continue;
        n += m;
        if (id == current) save(); else write(file(id), o.toString());
      } catch (Exception ignore) {}
    }
    return n;
  }

  /** Снять все метки стенда — на случай, если метка легла на настоящую реплику. Возвращает, сколько снято. */
  public synchronized int unmarkStand() {
    int n = 0;
    for (String[] c : list()) {
      long id = Long.parseLong(c[0]);
      try {
        if (id == current) { int m = unsetAll(turns, "stand"); if (m > 0) { n += m; save(); } continue; }
        JSONObject o = load(id); JSONArray t = o == null ? null : o.optJSONArray("turns");
        int m = t == null ? 0 : unsetAll(t, "stand");
        if (m > 0) { n += m; write(file(id), o.toString()); }
      } catch (Exception ignore) {}
    }
    return n;
  }

  public synchronized int size() { return turns.length(); }
  /** Метка последней реплики текущего разговора; 0, если реплик нет. Служба сверяет по ней,
   *  какую правку показать крупно и произнести — а не по памяти о последней озвучке, которая
   *  после открытия разговора пуста. */
  public synchronized long lastAt() { JSONObject x = turns.length() == 0 ? null : turns.optJSONObject(turns.length() - 1); return x == null ? 0 : x.optLong("at", 0); }

  /** Начать разговор с новым человеком. Прежний остаётся на диске и открывается обратно. */
  public synchronized long newChat(String who) {
    long left = turns.length() > 0 ? current : 0;
    if (left == 0) dropIfEmpty(); else save();
    // Номер — время, но не занятый: два новых разговора в одну миллисекунду (переход через KEEP сразу
    // после «＋ новый», стенд) давали один файл, и save() молча затирал реплики первого пустым списком.
    long id = System.currentTimeMillis();
    while (file(id).exists()) id++;
    current = id;
    name = who == null ? "" : who;
    turns = new JSONArray(); terms = new JSONArray(); topic = ""; memo = ""; memoBy = ""; voices = new Voices();
    save();
    return left;
  }

  /** Открыть прежний разговор и продолжить его. Возвращает номер того, из которого ушли. */
  public synchronized long open(long id) {
    long left = current != id && turns.length() > 0 ? current : 0;
    if (current != id) { if (turns.length() == 0) dropIfEmpty(); else save(); }
    JSONObject o = load(id);
    current = id;
    turns = o == null ? new JSONArray() : o.optJSONArray("turns");
    if (turns == null) turns = new JSONArray();
    name = o == null ? "" : o.optString("name", "");
    topic = o == null ? "" : o.optString("topic", "");
    memo = o == null ? "" : o.optString("memo", "");
    memoBy = memo.isEmpty() ? "" : o.optString("memoBy", "");
    terms = o == null ? null : o.optJSONArray("terms");
    if (terms == null) terms = new JSONArray();
    voices = Voices.fromJson(o == null ? null : o.optJSONArray("voices"));
    return left;
  }

  /** Переименование вручную. Помечаем «named»: после этого модель название не перезаписывает —
   *  человек уже сказал, как правильно. */
  public synchronized boolean rename(long id, String who) {
    try {
      JSONObject o = load(id);
      if (o == null) return false;
      o.put("name", who == null ? "" : who).put("named", true);
      write(file(id), o.toString());
      if (id == current) name = who == null ? "" : who;
      return true;
    } catch (Exception e) { return false; }
  }

  /** Все реплики текущего разговора для показа и правки: направление, исходник, перевод, номер,
   *  признак правки, кто правил, метка времени, кто говорил. Номер строки — это и есть индекс в разговоре,
   *  по нему потом удаляют, переносят и правят. */
  public synchronized List<String[]> all() {
    List<String[]> out = new ArrayList<>();
    for (int k = 0; k < turns.length(); k++) {
      JSONObject x = turns.optJSONObject(k);
      if (x == null) continue;
      out.add(row(x, k));
    }
    return out;
  }
  static String[] row(JSONObject x, int k) {
    return new String[]{x.optString("dir", "pt2ru"), x.optString("src", ""),
                        x.optString("fixed", x.optString("dst", "")), String.valueOf(k),
                        x.optString("fixed", "").isEmpty() ? "" : "1", x.optString("by", ""),
                        String.valueOf(x.optLong("at", 0)), x.optString("who", ""),
                        x.has("photo") ? PHOTO : x.has("voice") ? VOICE : "", x.optString("audio", ""),
                        x.optString("doubt", ""), x.has("again") ? String.valueOf(x.optLong("again")) : ""};
  }
  /** Метка реплики со снимком в ряду all() (поле 8). */
  public static final String PHOTO = "📷";
  /** Метка реплики из голосового мессенджера (поле 8; в JSON — "voice": длительность, с). Голосовое — речь
   *  собеседника, поэтому в диалоге для уточнителя и облака оно остаётся, в отличие от снимка. */
  public static final String VOICE = "🎙";

  /** Реплики разговора без снимков: сам диалог — для уточнителя, облака и «кто говорит».
   *  Текст вывески не сказан ни одной из сторон, и «obrigada» на ней — не про собеседницу. */
  public synchronized List<String[]> dialog() {
    List<String[]> out = new ArrayList<>();
    for (String[] r : all()) if (r[8].isEmpty()) out.add(r);
    return out;
  }
  /** Одна реплика тем же рядом, что и в all(); null, если такой нет. */
  public synchronized String[] turn(int idx) {
    if (idx < 0 || idx >= turns.length()) return null;
    JSONObject x = turns.optJSONObject(idx);
    return x == null ? null : row(x, idx);
  }

  /** По реплике попросили повторить (RepeatAsk): метка `again`. false — нет такой реплики. */
  public synchronized boolean markAgain(int idx, long at) {
    if (idx < 0 || idx >= turns.length()) return false;
    JSONObject x = turns.optJSONObject(idx);
    if (x == null) return false;
    try { x.put("again", at); } catch (JSONException e) { return false; }
    save(); return true;
  }

  /** Выбросить одну реплику. Нужно не для порядка, а ради контекста: случайная фраза из комнаты
   *  или чужой разговор, попавший в запись, потом уходит и в уточнение перевода, и в разбор слов. */
  public synchronized boolean deleteTurn(int idx) {
    if (idx < 0 || idx >= turns.length()) return false;
    dropPhotos(turns, idx, idx + 1); dropAudio(turns, idx, idx + 1);
    turns.remove(idx);
    save(); return true;
  }

  /** Заменить реплику на месте после правки исходника человеком. Метка `at` **новая** намеренно:
   *  уточнитель, ушедший считать до правки, вернётся с переводом прежнего текста и по старой метке
   *  пришил бы его к новому исходнику (saveRefined сшивает по `at`); свежая метка такую склейку
   *  отбрасывает сама. Прежняя правка `fixed` относится к старому тексту и снимается. */
  public synchronized long replaceTurn(int idx, String src, String dst) {
    if (idx < 0 || idx >= turns.length()) return 0;
    JSONObject x = turns.optJSONObject(idx);
    if (x == null) return 0;
    try {
      long at = System.currentTimeMillis();
      // Правка текста — правка человека: он сказал, что имел в виду. Раньше пометка «человек»
      // здесь стиралась, реплика с новой меткой времени выглядела свежей машинной, и уточнитель
      // через несколько секунд переводил её заново — поверх только что сделанного исправления
      // («Posso oferecer uvas e maçãs» → «Posso sugerir…», журнал 20.09). Снаружи это выглядело
      // как «два перевода подряд».
      x.put("src", src).put("dst", dst).put("at", at).put("by", BY_USER); x.remove("fixed");
      x.remove("doubt");                    // пометки распознавателя к исправленному тексту не относятся
      save(); return at;
    } catch (JSONException e) { return 0; }
  }

  /** Улучшенный перевод в реплику по индексу. Правка человека (`by=user`) неприкосновенна:
   *  облако и уточнитель её не перезаписывают, иначе следующий проход стирал бы то, что поправили
   *  руками. Возвращает false и в этом случае, и если перевод не изменился. */
  public synchronized boolean fixTurn(int idx, String fixed, String by) {
    if (idx < 0 || idx >= turns.length()) return false;
    return fix(turns.optJSONObject(idx), fixed, by);
  }
  /** То же по метке времени: облачный ответ нумерует реплики снимка, а за время запроса они могли
   *  удалиться или переехать, поэтому применяем по `at`, а не по индексу. */
  /** Реплика с такой меткой правлена человеком — автоматика её не трогает. */
  public synchronized boolean humanAt(long at) {
    for (int k = 0; k < turns.length(); k++) {
      JSONObject x = turns.optJSONObject(k);
      if (x != null && x.optLong("at", -1) == at) return BY_USER.equals(x.optString("by", ""));
    }
    return false;
  }
  public synchronized boolean fixByAt(long at, String fixed, String by) {
    for (int k = 0; k < turns.length(); k++) {
      JSONObject x = turns.optJSONObject(k);
      if (x != null && x.optLong("at", -1) == at) return fix(x, fixed, by);
    }
    return false;
  }
  boolean fix(JSONObject x, String fixed, String by) {
    if (x == null || fixed == null || fixed.trim().isEmpty()) return false;
    if (BY_USER.equals(x.optString("by", "")) && !BY_USER.equals(by)) return false;
    String cur = x.optString("fixed", x.optString("dst", ""));
    if (Phrasebook.norm(fixed).equals(Phrasebook.norm(cur))) return false;   // «правка» без изменений — не правка и не галочка
    try { x.put("fixed", fixed.trim()).put("by", by == null ? "" : by); } catch (JSONException e) { return false; }
    save(); return true;
  }

  /** Перенести реплику в другой разговор — тем же порядком, что и была: разговоры разделены
   *  по людям, и реплика, сказанная не тем человеком, портит контекст обоим. */
  public synchronized boolean moveTurn(int idx, long to) {
    if (idx < 0 || idx >= turns.length() || to == current) return false;
    JSONObject x = turns.optJSONObject(idx);
    if (x == null) return false;
    try {
      JSONObject o = load(to);
      if (o == null) { o = new JSONObject().put("id", to).put("name", ""); }
      x = new JSONObject(x.toString());
      if (x.optString("who", "").matches("\\d{1,4}")) x.remove("who");   // номер голоса — этого разговора, там он чужой
      JSONArray t = o.optJSONArray("turns");
      if (t == null) t = new JSONArray();
      t.put(x);
      o.put("turns", t).put("saved", System.currentTimeMillis());
      write(file(to), o.toString());
    } catch (Exception e) { return false; }
    turns.remove(idx);
    save(); return true;
  }

  /** Записать улучшенный перевод в последнюю реплику с таким исходником. */
  public synchronized boolean fixLast(String src, String fixed, String by) {
    if (src == null || fixed == null) return false;
    for (int k = turns.length() - 1; k >= 0; k--) {
      JSONObject x = turns.optJSONObject(k);
      if (x == null || !src.equals(x.optString("src", ""))) continue;
      return fix(x, fixed, by);
    }
    return false;
  }

  // ---- тема и глоссарий разговора

  public synchronized void setTopic(String t) {
    topic = t == null ? "" : t.trim();
    save();
  }
  /** Тема становится названием по тем же правилам, что у автоматического названия: разговор,
   *  названный человеком, не трогаем никогда; автоматическое имя меняем, только если разговор
   *  с тех пор вырос вдвое — иначе модель меняла хорошее название на худшее каждые пять реплик. */
  public synchronized boolean nameFromTopic(String t) {
    if (t == null || t.trim().isEmpty()) return false;
    try {
      JSONObject o = load(current);
      if (o == null) return false;
      if (o.optBoolean("named", false)) return false;
      String was = o.optString("name", "");
      // Имя без nameTurns дано при создании (продолжение после потолка, разговор с указанным
      // человеком) — оно не автоматическое, тема его не трогает.
      if (!was.isEmpty() && o.optInt("nameTurns", 0) == 0) return false;
      if (!was.isEmpty() && turns.length() < 2 * o.optInt("nameTurns", 0)) return false;
      if (was.equals(t.trim())) return false;
      name = t.trim();
      o.put("name", name).put("nameTurns", turns.length());
      write(file(current), o.toString());
      return true;
    } catch (Exception e) { return false; }
  }
  /** Пары глоссария: {pt, ru, источник}. */
  public synchronized List<String[]> terms() {
    List<String[]> out = new ArrayList<>();
    for (int k = 0; k < terms.length(); k++) {
      JSONObject x = terms.optJSONObject(k);
      if (x != null) out.add(new String[]{x.optString("pt", ""), x.optString("ru", ""), x.optString("src", "")});
    }
    return out;
  }
  /** Добавить пары; повтор по португальской стороне заменяет старую пару. Возвращает, сколько новых. */
  public synchronized int addTerms(List<String[]> pairs, String src) {
    int added = 0;
    try {
      for (String[] p : pairs) {
        if (p == null || p.length < 2 || p[0].trim().isEmpty() || p[1].trim().isEmpty()) continue;
        String pt = p[0].trim(), ru = p[1].trim();
        boolean found = false;
        for (int k = 0; k < terms.length(); k++) {
          JSONObject x = terms.optJSONObject(k);
          if (x != null && x.optString("pt", "").equalsIgnoreCase(pt)) { x.put("ru", ru).put("src", src); found = true; break; }
        }
        if (!found) { terms.put(new JSONObject().put("pt", pt).put("ru", ru).put("src", src)); added++; }
      }
    } catch (JSONException ignore) {}
    if (added > 0 || !pairs.isEmpty()) save();
    return added;
  }
  public synchronized int clearTerms() { int n = terms.length(); terms = new JSONArray(); save(); return n; }

  /** Кэш пар глоссария по имени файла: {время изменения, размер, пары}. Разбирается только изменившийся файл. */
  final Map<String, Object[]> termsCache = new HashMap<>();

  /** Глоссарий прошлых разговоров — пары {pt, ru} всех разговоров, кроме текущего. Повтор по португальской
   *  стороне — пара более нового разговора на месте прежней. Пары уточнителя на телефоне (by=llm) не берутся:
   *  проверены только облачные (results/2026-11-01-mt-cloud-memory.md, шаг 2: pt→ru +0,018 COMET на фразах
   *  с такими терминами). */
  public synchronized List<String[]> pastTerms() {
    Map<String, String[]> out = new LinkedHashMap<>();
    File[] fs = dir.listFiles((d, n) -> n.endsWith(".json"));
    if (fs == null) return new ArrayList<>();
    Arrays.sort(fs, Comparator.comparingLong(Chats::idOf));   // от старых к новым: новый перекрывает
    Set<String> seen = new HashSet<>();
    for (File f : fs) {
      seen.add(f.getName());
      if (idOf(f) == current) continue;
      Object[] c = termsCache.get(f.getName());
      if (c == null || (Long) c[0] != f.lastModified() || (Long) c[1] != f.length()) {
        List<String[]> pairs = new ArrayList<>();
        try {
          JSONArray t = new JSONObject(read(f)).optJSONArray("terms");
          for (int k = 0; t != null && k < t.length(); k++) {
            JSONObject x = t.optJSONObject(k);
            if (x == null || BY_LLM.equals(x.optString("src", ""))) continue;
            String pt = x.optString("pt", "").trim(), ru = x.optString("ru", "").trim();
            if (!pt.isEmpty() && !ru.isEmpty()) pairs.add(new String[]{pt, ru});
          }
        } catch (Exception ignore) {}
        c = new Object[]{f.lastModified(), f.length(), pairs};
        termsCache.put(f.getName(), c);
      }
      @SuppressWarnings("unchecked") List<String[]> pairs = (List<String[]>) c[2];
      for (String[] p : pairs) out.put(Phrasebook.norm(p[0]), p);
    }
    termsCache.keySet().retainAll(seen);
    return new ArrayList<>(out.values());
  }

  /** Номер разговора по имени файла; чужое имя — по времени изменения. */
  static long idOf(File f) {
    try { return Long.parseLong(f.getName().substring(0, f.getName().length() - 5)); } catch (Exception e) { return f.lastModified(); }
  }

  /** Пары {pt, ru}, чья сторона исходника стоит в тексте целыми словами, — как подсказка уточнителю
   *  (TranslatorService.terms): по порядку, без пар с португальской стороной из skip (Phrasebook.norm), не больше
   *  max. Пара на выходе — {сторона исходника, перевод}. */
  static List<String[]> matching(List<String[]> pairs, String src, String text, Set<String> skip, int max) {
    List<String[]> out = new ArrayList<>();
    String low = " " + Phrasebook.norm(text) + " ";
    for (String[] t : pairs) {
      if (out.size() >= max) break;
      if (skip != null && skip.contains(Phrasebook.norm(t[0]))) continue;
      String a = src.equals("pt") ? t[0] : t[1], c = src.equals("pt") ? t[1] : t[0];
      if (!a.isEmpty() && !c.isEmpty() && low.contains(" " + Phrasebook.norm(a) + " ")) out.add(new String[]{a, c});
    }
    return out;
  }

  /** Записать ключевые детали. Написанное человеком автоматика не перезаписывает; пустая строка
   *  от человека возвращает память автоматике. false — не записано: защищено или не изменилось. */
  public synchronized boolean setMemo(String text, String by) {
    String t = text == null ? "" : text.trim(), b = by == null ? "" : by;
    if (BY_USER.equals(memoBy) && !BY_USER.equals(b)) return false;
    if (t.equals(memo) && (t.isEmpty() || b.equals(memoBy))) return false;
    memo = t; memoBy = t.isEmpty() ? "" : b;
    save(); return true;
  }

  /** Последние реплики текущего разговора — их сервис возвращает в рабочую историю при открытии:
   *  направление, исходник, перевод (улучшенный, если есть), метка времени. */
  public synchronized List<String[]> tail(int n) {
    List<String[]> out = new ArrayList<>();
    for (int k = turns.length() - 1; k >= 0 && out.size() < n; k--) {
      JSONObject x = turns.optJSONObject(k);
      if (x == null || x.has("photo")) continue;      // снимок — не реплика диалога (см. dialog())
      out.add(0, new String[]{x.optString("dir", "pt2ru"), x.optString("src", ""),
                              x.optString("fixed", x.optString("dst", "")), String.valueOf(x.optLong("at", 0))});
    }
    return out;
  }

  /** Пишем и пустой разговор. Раньше здесь стоял отбой «нет реплик — нет файла», а боковой список
   *  строится по файлам: только что созданный разговор в нём не появлялся, и нажатие «＋ новый»
   *  выглядело так, будто ничего не произошло. Пустые убираются при уходе, см. dropIfEmpty. */
  synchronized void save() {
    try {
      JSONObject o = load(current);
      if (o == null) o = new JSONObject();
      o.put("id", current).put("name", name).put("saved", System.currentTimeMillis()).put("turns", turns);
      if (topic.isEmpty()) o.remove("topic"); else o.put("topic", topic);
      if (memo.isEmpty()) { o.remove("memo"); o.remove("memoBy"); } else o.put("memo", memo).put("memoBy", memoBy);
      if (terms.length() == 0) o.remove("terms"); else o.put("terms", terms);
      if (voices.none()) o.remove("voices"); else o.put("voices", voices.toJson());
      write(file(current), o.toString());
    } catch (Exception ignore) {}
  }

  File file(long id) { return new File(dir, id + ".json"); }

  /** Кэш строк списка по имени файла: {время изменения, размер, строка}. Панель ☰ и ползунок частот
   *  читали и разбирали каждый файл целиком в потоке интерфейса; теперь разбирается только то,
   *  что изменилось с прошлого раза. */
  final Map<String, Object[]> listCache = new HashMap<>();

  /** Список: номер, сколько реплик, заголовок (имя либо первая португальская фраза), улучшен ли. */
  public synchronized List<String[]> list() {
    List<String[]> out = new ArrayList<>();
    File[] fs = dir.listFiles((d, n) -> n.endsWith(".json"));   // .json.tmp под условие не подходит
    if (fs == null) return out;
    Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    Set<String> seen = new HashSet<>();
    for (File f : fs) {
      seen.add(f.getName());
      Object[] c = listCache.get(f.getName());
      if (c != null && (Long) c[0] == f.lastModified() && (Long) c[1] == f.length()) { out.add((String[]) c[2]); continue; }
      try {
        JSONObject o = new JSONObject(read(f));
        JSONArray t = o.optJSONArray("turns");
        String title = o.optString("name", "");
        for (int k = 0; t != null && k < t.length() && title.isEmpty(); k++) {
          JSONObject x = t.getJSONObject(k);
          title = x.optString("dir", "").startsWith("pt") ? x.optString("src", "") : x.optString("dst", "");
        }
        String[] row = {o.optString("id"), String.valueOf(t == null ? 0 : t.length()), title,
                        o.optBoolean("refined", false) ? "1" : "0"};
        listCache.put(f.getName(), new Object[]{f.lastModified(), f.length(), row});
        out.add(row);
      } catch (Exception ignore) {}
    }
    listCache.keySet().retainAll(seen);
    return out;
  }

  /** Отпечаток набора файлов: по нему кэшируется разбор слов для изучения. */
  public synchronized long fingerprint() {
    File[] fs = dir.listFiles((d, n) -> n.endsWith(".json"));
    if (fs == null) return 0;
    long h = fs.length;
    for (File f : fs) h = h * 31 + f.lastModified() + f.length();
    return h;
  }

  /** Удалить разговор. Нужно по-настоящему, а не пометкой: по этим разговорам потом идёт разбор
   *  слов для заучивания, и мусорные диалоги портили бы частоты. */
  public synchronized boolean delete(long id) {
    JSONObject gone = id == current ? null : load(id);
    JSONArray t = id == current ? turns : gone == null ? null : gone.optJSONArray("turns");
    if (t != null && file(id).exists()) { dropPhotos(t, 0, t.length()); dropAudio(t, 0, t.length()); }
    boolean ok = file(id).delete();
    if (ok && id == current) {                    // удалили тот, в котором сидим — начинаем чистый
      current = System.currentTimeMillis(); name = ""; turns = new JSONArray(); terms = new JSONArray(); topic = ""; memo = ""; memoBy = "";
      save();                                     // иначе замена существует только в памяти и в списке её нет
    }
    return ok;
  }

  public synchronized JSONObject load(long id) {
    try { return new JSONObject(read(file(id))); } catch (Exception e) { return null; }
  }

  /** Сохранить результат улучшения — **слиянием, а не заменой файла**.
   *
   *  Уточнитель читает разговор, уходит считать на минуты и возвращается со своей копией. Если
   *  за это время человек удалил реплику или перенёс её в другой разговор, запись копии целиком
   *  вернула бы удалённое обратно: у нас это тот самый конфликт «удаление против редактирования».
   *  Поэтому берём с диска свежее состояние и переносим в него только то, чем владеет уточнитель:
   *  улучшенный перевод каждой реплики (по метке времени) и название разговора. Реплики,
   *  поправленные человеком, не трогаем. */
  public synchronized boolean saveRefined(long id, JSONObject o, boolean markRefined) {
    try {
      JSONObject cur = load(id);
      // Разговор удалили (или файл нечитаем), пока уточнитель считал — писать некуда. Раньше
      // здесь его копия записывалась как новый файл: удалённый разговор воскресал со всеми
      // репликами, возвращался в список с галочкой и снова шёл в разбор слов. Диалог удаления
      // при этом обещает «Удаление окончательное».
      if (cur == null) return false;
      JSONArray mine = o.optJSONArray("turns"), now = cur.optJSONArray("turns");
      if (mine != null && now != null) {
        Map<Long, String[]> fixed = new HashMap<>();          // метка -> {перевод, источник}
        for (int k = 0; k < mine.length(); k++) {
          JSONObject x = mine.optJSONObject(k);
          if (x == null) continue;
          String f = x.optString("fixed", ""), by = x.optString("by", "");
          if (!f.isEmpty() && !BY_USER.equals(by)) fixed.put(x.optLong("at", -k), new String[]{f, by.isEmpty() ? BY_LLM : by});
        }
        for (int k = 0; k < now.length(); k++) {
          JSONObject x = now.optJSONObject(k);
          if (x == null || BY_USER.equals(x.optString("by", ""))) continue;
          String[] f = fixed.get(x.optLong("at", Long.MIN_VALUE));
          if (f != null) x.put("fixed", f[0]).put("by", f[1]);   // источник сохраняем: правка облака не становится «от уточнителя»
        }
      }
      // Название берём из своей копии, только если на диске его до сих пор нет и его не задавал
      // человек. Иначе переименование, сделанное во время счёта, откатывалось обратно —
      // а «named» оставался, и разговор тут же переименовывала модель.
      String diskName = cur.optString("name", "");
      if (o.has("name") && diskName.isEmpty() && !cur.optBoolean("named", false)) {
        cur.put("name", o.optString("name", ""));
        if (o.has("nameTurns")) cur.put("nameTurns", o.optInt("nameTurns", 0));
      }
      if (markRefined) cur.put("refined", true);      // галочка означает улучшенный перевод, а не «его назвали»
      write(file(id), cur.toString());
      if (id == current) { JSONArray t = cur.optJSONArray("turns"); if (t != null) turns = t; name = cur.optString("name", ""); }
      return true;
    } catch (Exception ignore) { return false; }
  }

  static String read(File f) throws IOException {
    try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
      StringBuilder b = new StringBuilder(); String s;
      while ((s = r.readLine()) != null) b.append(s);
      return b.toString();
    }
  }
  /** Через временный файл и переименование: разговор переписывается целиком после каждой реплики,
   *  и обрыв посреди записи оставлял бы обрезанный JSON — то есть терял весь разговор. */
  static void write(File f, String s) throws IOException {
    File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
    try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")) { w.write(s); }
    if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.delete(); throw new IOException("не переименовать " + tmp); } }
  }
}
