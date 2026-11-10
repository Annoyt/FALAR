package dev.agenttranslator;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Модели по манифесту: что лежит, чего нет, докачка с продолжением, sha256 каждого файла,
 *  распаковка голосов. Класс без Android: сеть, журнал и прогресс — через интерфейсы, поэтому
 *  тот же код гоняется на столе (bench/apk/test/ModelStoreTest.java) против локального сервера
 *  с обрывами, битыми файлами и 404, а на телефоне — против Hugging Face.
 *
 *  Манифест — models/manifest.json, вшитый в APK ресурсом (build.sh сверяет его версию с
 *  версией приложения и хэши файлов из репозитория). Пути — относительно каталога моделей.
 *
 *  Проверка без хэширования при каждом запуске: .verified.json помнит размер, mtime и sha256
 *  уже сверенных файлов; файл с теми же размером и mtime считается тем же. Файлы, положенные
 *  снаружи (adb), хэшируются один раз при первом старте. «Проверить файлы» хэширует всё заново.
 *
 *  Докачка: <путь>.part, при обрыве — повтор с Range: bytes=<есть>-, с удвоением паузы до 60 с.
 *  Сервер, ответивший 200 вместо 206, обнуляет .part. Хэш не сошёлся — файл выбрасывается,
 *  ошибка запоминается, остальные качаются дальше. Архив после проверки распаковывается
 *  по одной записи через временный файл, пути с «..» отвергаются, потом сверяются check-файлы.
 *
 *  Замена файлов (replaces у элемента): новый файл заменяет прежние. Пока прежние на месте и
 *  верны, обязательный новый считается имеющимся — приложение работает прежним путём и никого не
 *  заставляет качать; новый предлагается отдельно («облегчить»). Когда новый скачан и сверен,
 *  прежние удаляются (cleanObsolete). Новой установке прежние не качаются вовсе. Так перевод
 *  перешёл с трёх файлов на направление на два (0.23.0). */
public class ModelStore {
  public interface Net { boolean allowed(); }
  public interface Log { void log(String s); }
  public interface Watch { void onState(State s); }

  public static class Item {
    public final String path, sha256, tier, url, name; public final long size;
    /** Модуль (Modules): base — нужен всегда, остальные — когда модуль включён. */
    public String module = "";
    /** Чип, под который файл (поле chip: модели NPU у Snapdragon и MediaTek свои — npuFor); пусто — любой. */
    public String chip = "";
    /** Готовый граф NPU — только для этого чипа (Build.SOC_MODEL, поле soc манифеста); пусто — для любого. */
    public String soc = "";
    /** Запасной готовый граф поколения NPU (поле htp: «68», «73»…) — для чипа этого поколения без своего графа. */
    public String htp = "";
    public final boolean archive; public final String unpackTo; public final List<String[]> check;
    /** Файлы, которые этот заменяет: {путь, размер, sha256}. */
    public final List<String[]> replaces;
    Item(String path, long size, String sha256, String tier, String[] src, boolean archive, String unpackTo, List<String[]> check, List<String[]> replaces) {
      this.path = path; this.size = size; this.sha256 = sha256; this.tier = tier; this.url = src[0]; this.name = src[1];
      this.archive = archive; this.unpackTo = unpackTo; this.check = check; this.replaces = replaces;
    }
    public boolean core() { return "core".equals(tier); }
    /** Что качается: файл по пути или zip рядом с каталогом. */
    File target(File dir) { return new File(dir, archive ? path + ".zip" : path); }
    @Override public String toString() { return path; }
  }

  /** Снимок состояния для экрана и уведомления. Меняется только под замком, наружу — копией. */
  public static class State {
    public String phase = IDLE, tier = "", file = "", message = "";
    public long done, total, bps; public int retryIn;
    public List<String> errors = new ArrayList<>();
    /** Итог последней проверки: чего не хватает по ярусам; checked — проверка уже была (до неё
     *  нули ничего не значат, и экран первого запуска по ним прятаться не должен). */
    public boolean checked; public int coreMissing, optMissing; public long coreBytes, optBytes;
    /** Замены, которые можно скачать: прежние файлы на месте, новых нет. */
    public int upgrade; public long upgradeBytes;
    /** Недостающее из яруса auto: докачивается само в фоне и запуск не держит. */
    public int autoMissing; public long autoBytes;
    public boolean busy() { return DOWN.equals(phase) || WAIT.equals(phase) || RETRY.equals(phase) || UNPACK.equals(phase) || CHECK.equals(phase); }
    public State copy() {
      State s = new State();
      s.phase = phase; s.tier = tier; s.file = file; s.message = message; s.done = done; s.total = total; s.bps = bps; s.retryIn = retryIn;
      s.errors = new ArrayList<>(errors); s.checked = checked; s.coreMissing = coreMissing; s.optMissing = optMissing; s.coreBytes = coreBytes; s.optBytes = optBytes;
      s.upgrade = upgrade; s.upgradeBytes = upgradeBytes; s.autoMissing = autoMissing; s.autoBytes = autoBytes;
      return s;
    }
  }
  /** Метка загрузки файлов включённых модулей в фоне (состояние tier) — см. autos(). */
  public static final String AUTO = "auto";
  public static final String IDLE = "idle", CHECK = "check", WAIT = "wait", DOWN = "down", RETRY = "retry", UNPACK = "unpack",
                             DONE = "done", PAUSED = "paused", ERROR = "error";

  public static class Plan {
    public final List<Item> need = new ArrayList<>(); public long bytes; public int have;
    public boolean complete() { return need.isEmpty(); }
  }

  public final File dir; public final String app; public final List<Item> items = new ArrayList<>();
  final Net net; final Watch watch; final Log log;
  /** Стенд: все адреса заменяются на base/<имя файла> — локальный сервер вместо Hugging Face. Не сохраняется. */
  public volatile String baseOverride;
  /** Сколько байт прохэшировано за всё время — тесты проверяют, что повторная проверка не читает файлы. */
  public volatile long hashedBytes;
  /** Первая пауза перед повтором, мс; тесты уменьшают. */
  public volatile int backoffMs = 2000, maxBackoffMs = 60000, connectMs = 15000, readMs = 30000, waitMs = 2000;
  /** Запас места сверх размера загрузки: распаковка голосов и журнал. */
  public volatile long spareBytes = 150L << 20;
  final State st = new State();
  final Map<String, JSONObject> verified = new HashMap<>();
  volatile boolean cancelled; volatile Thread runner; volatile HttpURLConnection cur; long lastWatch;

  public ModelStore(File dir, String manifestJson, Net net, Watch watch, Log log) {
    this.dir = dir; this.net = net; this.watch = watch; this.log = log;
    // На Android JSONException проверяемое, в org.json с Maven — нет: ловим, чтобы код был один.
    try {
      JSONObject m = new JSONObject(manifestJson);
      app = m.optString("app", "");
      JSONArray fs = m.optJSONArray("files");
      for (int i = 0; fs != null && i < fs.length(); i++) {
        JSONObject f = fs.getJSONObject(i);
        List<String[]> rep = new ArrayList<>();
        JSONArray rs = f.optJSONArray("replaces");
        for (int j = 0; rs != null && j < rs.length(); j++) { JSONObject r = rs.getJSONObject(j); rep.add(new String[]{r.getString("path"), "" + r.getLong("size"), r.getString("sha256")}); }
        items.add(new Item(f.getString("path"), f.getLong("size"), f.getString("sha256"), f.optString("tier", "core"),
                           srcUrl(f.getJSONObject("source")), false, null, null, rep));
        items.get(items.size() - 1).module = module(f);
        items.get(items.size() - 1).chip = f.optString("chip", "");
        items.get(items.size() - 1).soc = f.optString("soc", "");
        items.get(items.size() - 1).htp = f.optString("htp", "");
      }
      JSONArray as = m.optJSONArray("archives");
      for (int i = 0; as != null && i < as.length(); i++) {
        JSONObject a = as.getJSONObject(i);
        List<String[]> check = new ArrayList<>();
        JSONArray cs = a.optJSONArray("check");
        for (int j = 0; cs != null && j < cs.length(); j++) check.add(new String[]{cs.getJSONObject(j).getString("path"), cs.getJSONObject(j).getString("sha256")});
        items.add(new Item(a.getString("path"), a.getLong("size"), a.getString("sha256"), a.optString("tier", "core"),
                           srcUrl(a.getJSONObject("source")), true, a.optString("unpack_to", "."), check, Collections.emptyList()));
        items.get(items.size() - 1).module = module(a);
      }
    } catch (JSONException e) { throw new IllegalArgumentException("манифест моделей: " + e.getMessage()); }
    loadVerified();
  }
  /** Модели NPU (модуль npu, Npu): этот телефон знает только свои — общие (без поля chip) и своего чипа; chip = null —
   *  NPU здесь не будет (сборка без его библиотек или чип не Snapdragon и не MediaTek), и модуля нет вовсе: не качается, не
   *  сверяется, не числится недостающим. Зовётся сразу после конструктора, до первой сверки. */
  /** Общая модель Snapdragon (Npu.MODEL; здесь — строкой: ModelStore проверяется на столе без Android и без Npu). */
  static final String NPU_QNN_MODEL = "npu/encoder-npu.onnx";
  public void npuFor(String chip) { npuFor(chip, "", ""); }
  public void npuFor(String chip, String soc) { npuFor(chip, soc, ""); }
  /** То же и по чипу: готовый граф NPU своего чипа (поле soc), а нет его — запасной граф своего поколения (поле htp,
   *  собран под самый слабый чип поколения в AI Hub; владелец 10.11: «делай запасные графы»). Есть готовый — общая модель
   *  Snapdragon (Npu.MODEL, 0,6 ГБ — из неё граф собирается на телефоне) не нужна и не качается. */
  public void npuFor(String chip, String soc, String arch) {
    final String s = soc == null ? "" : soc, h = arch == null ? "" : arch;
    items.removeIf(it -> Modules.NPU.equals(it.module) && (chip == null || !it.chip.isEmpty() && !it.chip.equals(chip)
        || !it.soc.isEmpty() && !it.soc.equalsIgnoreCase(s) || !it.htp.isEmpty() && !it.htp.equals(h)));
    boolean own = false, pre = false;
    for (Item it : items) if (Modules.NPU.equals(it.module)) { own |= !it.soc.isEmpty(); pre |= !it.soc.isEmpty() || !it.htp.isEmpty(); }
    if (own) items.removeIf(it -> Modules.NPU.equals(it.module) && !it.htp.isEmpty());
    if (pre) items.removeIf(it -> Modules.NPU.equals(it.module) && it.path.equals(NPU_QNN_MODEL));
  }
  /** Модуль записи манифеста: поле module; без него обязательное — base (манифесты до 0.24). */
  static String module(JSONObject f) { return f.optString("module", "core".equals(f.optString("tier", "core")) ? "base" : ""); }

  /** {адрес, имя на стенде}. Имя для стенда — путь файла в репозитории HF (у OPUS-MT одинаковые
   *  имена в mt/pt2ru/ и mt/ru2pt/, одно имя файла их не различает), у прямых адресов — имя файла. */
  static String[] srcUrl(JSONObject s) throws JSONException {
    if ("hf".equals(s.optString("type")))
      return new String[]{"https://huggingface.co/" + s.getString("repo") + "/resolve/" + s.optString("revision", "main") + "/" + s.getString("file"), s.getString("file")};
    String u = s.getString("url");
    return new String[]{u, u.substring(u.lastIndexOf('/') + 1)};
  }
  String url(Item it) {
    String b = baseOverride; if (b == null || b.isEmpty()) return it.url;
    return b + (b.endsWith("/") ? "" : "/") + it.name;
  }
  public List<Item> tier(String tier) {
    List<Item> r = new ArrayList<>();
    for (Item it : items) if ("all".equals(tier) || it.tier.equals(tier)) r.add(it);
    return r;
  }
  public Item byPath(String path) { for (Item it : items) if (it.path.equals(path)) return it; return null; }

  // ---- проверка ----------------------------------------------------------------------------

  /** Только наличие и размер, без хэшей: экрану при запуске решить, показывать ли первый экран. */
  public Plan quick(String tier) { return plan(tier(tier), 0); }
  /** Наличие, размер и sha256; хэшируются только файлы, которых нет в .verified.json. */
  public Plan check(String tier) { return plan(tier(tier), 1); }
  /** Всё заново, кэш проверок не в счёт. */
  public Plan verify(String tier) { return plan(tier(tier), 2); }
  /** То же, но с сообщением на экране до и после: чтение трёх гигабайт длится секунды, и без
   *  этого кнопка «проверить файлы моделей» выглядит мёртвой — нажал, а в ответ тишина. */
  public Plan verifyNow(String tier) {
    synchronized (st) { st.phase = CHECK; st.message = L.t("Проверяю файлы моделей, это чтение всего с диска…"); }
    push(true);
    long t = System.nanoTime(), b = hashedBytes;
    Plan p = verify(tier);
    long ms = (System.nanoTime() - t) / 1000000;
    synchronized (st) {
      st.phase = IDLE;
      st.message = p.need.isEmpty()
          ? L.f("Проверено: все файлы на месте, %s МБ за %.1f с", mb(hashedBytes - b), ms / 1000.0)
          : L.f("Проверено: не сошлось или нет %d — %s", p.need.size(), p.need.get(0)) + (p.need.size() > 1 ? L.t(" и другие") : "");
    }
    push(true);
    return p;
  }

  Plan plan(List<Item> list, int depth) {
    Plan p = new Plan();
    for (Item it : list) {
      if (present(it, depth) || replacedOk(it, depth)) p.have++; else { p.need.add(it); p.bytes += it.size; }
    }
    if (depth > 0) summarize();
    return p;
  }
  /** Сам элемент на месте и верен. */
  boolean present(Item it, int depth) { return it.archive ? archiveOk(it, depth) : fileOk(new File(dir, it.path), it.size, it.sha256, depth); }
  /** Все заменяемые им файлы на месте и верны — прежний путь работает, новый пока не обязателен. */
  boolean replacedOk(Item it, int depth) {
    if (it.replaces.isEmpty()) return false;
    for (String[] r : it.replaces) if (!fileOk(new File(dir, r[0]), Long.parseLong(r[1]), r[2], depth)) return false;
    return true;
  }
  /** Замены, которые можно скачать: прежние на месте и верны, нового нет. */
  public List<Item> upgrades() {
    List<Item> r = new ArrayList<>();
    for (Item it : items) if (!it.replaces.isEmpty() && !present(it, 1) && replacedOk(it, 1)) r.add(it);
    return r;
  }
  /** Облегчать ли само, без кнопки: null — да, иначе почему нет. Качаем только по сети, по которой
   *  разрешено качать модели (по умолчанию Wi-Fi), и только если места хватает с запасом: пока
   *  замена идёт, на телефоне лежат и прежние файлы, и новые. Одна попытка на запуск приложения —
   *  не вышло, остаётся кнопка. */
  public static String autoUpgradeBlock(State s, boolean running, boolean tried, boolean net, long free, long spare) {
    if (s == null || !s.checked) return "файлы ещё не проверены";
    if (s.upgrade == 0) return "облегчать нечего";
    if (running) return "уже идёт загрузка";
    if (tried) return "в этот запуск уже пробовали";
    if (!net) return "нет подходящей сети";
    if (free >= 0 && free < s.upgradeBytes + spare) return "мало места: нужно ещё " + mb(s.upgradeBytes + spare - free) + " МБ";
    return null;
  }
  /** Удалить файлы, заменённые уже скачанными и сверенными. Прежние трогаются, только когда новый
   *  на месте и хэш сошёлся: иначе приложению не с чем было бы переводить. Возвращает освобождённые байты. */
  public long cleanObsolete() {
    long freed = 0; int n = 0;
    for (Item it : items) {
      if (it.replaces.isEmpty() || !present(it, 1)) continue;
      for (String[] r : it.replaces) {
        File f = new File(dir, r[0]);
        if (!f.isFile()) continue;
        long len = f.length();
        if (f.delete()) { freed += len; n++; forget(r[0]); }
      }
    }
    if (n > 0) { log.log("📦 удалены заменённые файлы: " + n + ", освобождено " + mb(freed) + " МБ"); summarize(); }
    return freed;
  }
  boolean archiveOk(Item it, int depth) {
    for (String[] c : it.check) if (!fileOk(new File(dir, c[0]), -1, c[1], depth)) return false;
    return !it.check.isEmpty();
  }
  boolean fileOk(File f, long size, String sha, int depth) {
    if (!f.isFile()) return false;
    long len = f.length(), mt = f.lastModified();
    if (size >= 0 && len != size) return false;
    if (depth == 0) return true;
    String key = rel(f);
    JSONObject v = depth < 2 ? verified.get(key) : null;
    if (v != null && v.optLong("size", -1) == len && v.optLong("mtime", -1) == mt) return sha.equalsIgnoreCase(v.optString("sha256"));
    String got;
    try { got = sha256(f); } catch (IOException e) { log.log("модели: не прочитался " + key + ": " + e); return false; }
    remember(key, len, mt, got);
    return sha.equalsIgnoreCase(got);
  }
  String rel(File f) {
    String a = f.getAbsolutePath(), d = dir.getAbsolutePath();
    return a.startsWith(d + File.separator) ? a.substring(d.length() + 1).replace(File.separatorChar, '/') : a;
  }
  String sha256(File f) throws IOException {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 20)) {
        byte[] b = new byte[1 << 20]; int n;
        while ((n = in.read(b)) > 0) { md.update(b, 0, n); hashedBytes += n; }
      }
      return hex(md.digest());
    } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
  }
  static String hex(byte[] d) { StringBuilder sb = new StringBuilder(); for (byte x : d) sb.append(String.format("%02x", x)); return sb.toString(); }

  void loadVerified() {
    File f = new File(dir, ".verified.json");
    if (!f.isFile()) return;
    try {
      JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
      for (Iterator<String> k = o.keys(); k.hasNext();) { String key = k.next(); verified.put(key, o.getJSONObject(key)); }
    } catch (Exception e) { log.log("модели: кэш проверок не прочитан, хэширую заново: " + e); }
  }
  synchronized void remember(String key, long size, long mtime, String sha) {
    try {
      JSONObject v = new JSONObject(); v.put("size", size); v.put("mtime", mtime); v.put("sha256", sha);
      verified.put(key, v);
      dir.mkdirs();
      File f = new File(dir, ".verified.json"), tmp = new File(dir, ".verified.json.tmp");
      Files.write(tmp.toPath(), new JSONObject(verified).toString(1).getBytes(StandardCharsets.UTF_8));
      Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (Exception e) { log.log("модели: кэш проверок не записан: " + e); }
  }
  synchronized void forget(String key) {
    if (verified.remove(key) == null) return;
    try {
      File f = new File(dir, ".verified.json"), tmp = new File(dir, ".verified.json.tmp");
      Files.write(tmp.toPath(), new JSONObject(verified).toString(1).getBytes(StandardCharsets.UTF_8));
      Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (Exception e) { log.log("модели: кэш проверок не записан: " + e); }
  }
  /** Сводка «чего не хватает» в состоянии — по кэшу, без хэширования. Заменённое новым файлом
   *  не считается нехваткой, пока прежние на месте; оно идёт отдельной строкой «можно облегчить». */
  void summarize() {
    int cm = 0, om = 0, up = 0, am = 0; long cb = 0, ob = 0, ub = 0, ab = 0;
    for (Item it : items) {
      if (present(it, 1)) continue;
      if (replacedOk(it, 1)) { up++; ub += it.size; continue; }
      if (it.core()) { cm++; cb += it.size; }
      else if (wanted(it)) { am++; ab += it.size; }
      else { om++; ob += it.size; }
    }
    synchronized (st) { st.checked = true; st.coreMissing = cm; st.coreBytes = cb; st.optMissing = om; st.optBytes = ob; st.upgrade = up; st.upgradeBytes = ub; st.autoMissing = am; st.autoBytes = ab; }
  }

  /** Включённые модули (Modules). Обязательное (core) держит запуск; файлы включённых модулей и
   *  base без core — нет: они докачиваются сами в фоне (autos), а до тех пор модуль просто не
   *  работает. Выключенный модуль не качается вовсе. */
  public volatile Set<String> modules = Collections.emptySet();
  public boolean wanted(Item it) { return "base".equals(it.module) || modules.contains(it.module); }

  /** Файлы, нужные включённым модулям, но не обязательные для запуска и ещё не скачанные. */
  public List<Item> autos() {
    List<Item> r = new ArrayList<>();
    for (Item it : items) if (!it.core() && wanted(it) && !present(it, 1) && !replacedOk(it, 1)) r.add(it);
    return r;
  }

  /** Обязательное и файлы модулей mods, которых нет: что качать на экране первого запуска. */
  public List<Item> need(Set<String> mods) {
    List<Item> r = new ArrayList<>();
    for (Item it : items)
      if ((it.core() || "base".equals(it.module) || mods.contains(it.module)) && !present(it, 1) && !replacedOk(it, 1)) r.add(it);
    return r;
  }

  /** Файлы модуля на телефоне — по размеру, без хэша: для экрана, который перерисовывается часто. */
  public boolean onPhone(String module) {
    boolean any = false;
    for (Item it : items) if (module.equals(it.module)) { any = true; if (!present(it, 0)) return false; }
    return any;
  }
  /** Сколько качать при выборе модулей mods — по размеру, без хэша (для кнопки «скачать N МБ»). */
  public long needBytes(Set<String> mods) {
    long b = 0;
    for (Item it : items)
      if ((it.core() || "base".equals(it.module) || mods.contains(it.module)) && !present(it, 0) && !replacedOk(it, 0)) b += it.size;
    return b;
  }

  /** Размер файлов модуля по манифесту, байт. */
  public long bytes(String module) { long b = 0; for (Item it : items) if (module.equals(it.module)) b += it.size; return b; }

  /** Сколько байт модуля уже на телефоне: целые файлы и недокачанные .part — для полосы загрузки
   *  у модуля в «Модулях» (владелец 30.09: «у каждого модуля прогресс бар загрузки»). По размерам на
   *  диске, без хэша: экран спрашивает часто. */
  public long doneBytes(String module) {
    long b = 0;
    for (Item it : items) if (module.equals(it.module)) {
      if (present(it, 0)) b += it.size;
      else { File pt = part(it.target(dir)); if (pt.exists()) b += Math.min(it.size, pt.length()); }
    }
    return b;
  }

  /** Все файлы модуля на месте (по кэшу сверки). У модуля без файлов (облако) — да. */
  public boolean installed(String module) {
    for (Item it : items) if (module.equals(it.module) && !present(it, 1)) return false;
    return true;
  }

  /** Удалить файлы модуля — при его выключении, если человек согласился. Архив удаляется
   *  распакованным: файлы из check, опустевший каталог и zip, если остался. Возвращает байты. */
  public long remove(String module) {
    if ("base".equals(module) || running()) return 0;
    long freed = 0; int n = 0;
    for (Item it : items) {
      if (!module.equals(it.module)) continue;
      List<String> paths = new ArrayList<>();
      if (it.archive) { for (String[] c : it.check) paths.add(c[0]); paths.add(it.path + ".zip"); }
      else { paths.add(it.path); paths.add(it.path + ".part"); }
      for (String p : paths) {
        File f = new File(dir, p);
        if (!f.isFile()) continue;
        long len = f.length();
        if (f.delete()) { freed += len; n++; forget(p); }
      }
      if (it.archive) { File d = new File(dir, it.path); String[] left = d.list(); if (d.isDirectory() && left != null && left.length == 0) d.delete(); }
    }
    if (n > 0) log.log("📦 модуль «" + module + "»: удалено файлов " + n + ", освобождено " + mb(freed) + " МБ");
    summarize();
    return freed;
  }

  /** Почему файлы включённых модулей сейчас не докачиваются сами (null — можно): как autoUpgradeBlock. */
  public static String autoFetchBlock(State s, boolean running, boolean tried, boolean net, long free, long spare) {
    if (s == null || !s.checked) return "файлы ещё не проверены";
    if (s.autoMissing == 0) return "докачивать нечего";
    if (running) return "уже идёт загрузка";
    if (tried) return "в этот запуск уже пробовали";
    if (!net) return "нет подходящей сети";
    if (free >= 0 && free < s.autoBytes + spare) return "мало места: нужно ещё " + mb(s.autoBytes + spare - free) + " МБ";
    return null;
  }

  // ---- загрузка ----------------------------------------------------------------------------

  public State state() { synchronized (st) { return st.copy(); } }
  public boolean running() { Thread t = runner; return t != null && t.isAlive(); }
  /** Скачать ярус («core», «optional», «all») — то из него, чего нет. */
  public boolean start(String tier) { return start(check(tier).need, tier); }
  public boolean start(List<Item> list, String tier) {
    synchronized (this) {
      if (running()) return false;
      cancelled = false;
      final List<Item> todo = new ArrayList<>(list);
      runner = new Thread(() -> run(todo, tier), "models");
      runner.start();
      return true;
    }
  }
  /** Остановить: .part остаётся, следующий запуск продолжит с того же места. */
  public void cancel() {
    cancelled = true; Thread t = runner; if (t != null) t.interrupt();
    HttpURLConnection c = cur; if (c != null) try { c.disconnect(); } catch (Throwable e) {}   // чтение сокета не прерывается interrupt'ом
  }
  public void join(long ms) throws InterruptedException { Thread t = runner; if (t != null) t.join(ms); }

  void run(List<Item> todo, String tier) {
    long total = 0; for (Item it : todo) total += it.size;
    synchronized (st) { st.phase = CHECK; st.tier = tier; st.done = 0; st.total = total; st.bps = 0; st.file = ""; st.errors.clear(); st.message = L.t("Проверяю место и файлы"); }
    push(true);
    long have = 0; for (Item it : todo) { File t = it.target(dir); File p = part(t); if (p.isFile()) have += Math.min(p.length(), it.size); }
    long needBytes = total - have; for (Item it : todo) if (it.archive) needBytes += it.size;   // распаковка ≈ ещё столько же
    long free = usable();
    if (free >= 0 && free < needBytes + spareBytes) {
      synchronized (st) { st.phase = ERROR; st.message = L.f("Мало места: нужно ещё %s МБ", mb(needBytes + spareBytes - free)); st.errors.add(L.f("место: %s", st.message)); }
      log.log("⬇ модели (" + tier + "): " + state().message + " (свободно " + mb(free) + " МБ)");   // на телефоне с 1,9 ГБ свободного это единственный след
      push(true); return;
    }
    int ok = 0;
    for (Item it : todo) {
      if (cancelled) break;
      if (fetch(it)) ok++;
    }
    cleanObsolete();
    summarize();
    synchronized (st) {
      if (cancelled) { st.phase = PAUSED; st.message = L.f("Остановлено: скачано %s из %s МБ, продолжится с этого места", mb(st.done), mb(st.total)); }
      else if (st.errors.isEmpty()) { st.phase = DONE; st.message = L.f("Готово: %d из %d", ok, todo.size()); }
      else { st.phase = ERROR; st.message = L.f("Не скачалось: %d из %d — %s", st.errors.size(), todo.size(), st.errors.get(0)); }
      st.file = ""; st.bps = 0;
    }
    log.log("⬇ модели (" + tier + "): " + state().message);
    push(true);
  }
  /** Свободное место в каталоге; -1 — неизвестно. Тесты подменяют. */
  protected long usable() { dir.mkdirs(); long u = dir.getUsableSpace(); return u > 0 ? u : -1; }
  static File part(File t) { return new File(t.getPath() + ".part"); }

  /** Один элемент до конца: докачка с повторами, хэш, для архива — распаковка и проверка.
   *  false — отменено или ошибка (уже в errors). */
  boolean fetch(Item it) {
    File dst = it.target(dir); File pt = part(dst);
    dst.getParentFile().mkdirs();
    long base; synchronized (st) { base = st.done; st.file = it.path; }
    // Полный и верный файл уже есть (архив не распакован после падения) — сразу к распаковке.
    boolean got = dst.isFile() && dst.length() == it.size && fileOk(dst, it.size, it.sha256, 1);
    if (!got && dst.isFile()) dst.delete();
    int backoff = backoffMs;
    while (!got) {
      if (cancelled) return false;
      if (!net.allowed()) { synchronized (st) { st.phase = WAIT; st.message = L.t("Нет подходящей сети"); st.bps = 0; } push(false); if (!nap(waitMs)) return false; continue; }
      String why;
      try {
        int r = once(it, dst, pt, base);
        if (r == R_OK) { got = true; break; }
        if (r == R_FATAL || r == R_CANCEL) return false;
        why = lastWhy;
      } catch (IOException e) { why = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()); }
      synchronized (st) { st.phase = RETRY; st.retryIn = backoff / 1000; st.message = L.f("Связь прервалась (%s) · повтор через %d с", why, Math.max(1, backoff / 1000)); st.bps = 0; }
      push(true);
      if (!nap(backoff)) return false;
      backoff = Math.min(maxBackoffMs, backoff * 2);
    }
    synchronized (st) { st.done = base + it.size; }
    if (!it.archive) { push(true); return true; }
    synchronized (st) { st.phase = UNPACK; st.message = L.f("Распаковка %s", it.path); }
    push(true);
    try { unpack(it, dst); }
    catch (IOException e) { fail(it, L.f("распаковка: %s", e.getMessage())); dst.delete(); return false; }
    for (String[] c : it.check)
      if (!fileOk(new File(dir, c[0]), -1, c[1], 2)) { fail(it, L.f("после распаковки не сошёлся %s", c[0])); return false; }
    dst.delete();
    push(true);
    return true;
  }
  static final int R_OK = 0, R_RETRY = 1, R_FATAL = 2, R_CANCEL = 3; volatile String lastWhy = "";

  /** Одна попытка: с Range, если .part уже есть. */
  int once(Item it, File dst, File pt, long base) throws IOException {
    long have = pt.isFile() ? pt.length() : 0;
    if (have > it.size) { pt.delete(); have = 0; }
    MessageDigest md;
    try { md = MessageDigest.getInstance("SHA-256"); } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    if (have > 0) {                       // хэш уже скачанного куска — продолжаем поток, а не читаем файл дважды
      try (InputStream in = new BufferedInputStream(new FileInputStream(pt), 1 << 20)) { byte[] b = new byte[1 << 20]; int n; while ((n = in.read(b)) > 0) md.update(b, 0, n); }
    }
    synchronized (st) { st.phase = DOWN; st.done = base + have; st.message = ""; }
    push(true);
    if (have < it.size) {
      HttpURLConnection c = (HttpURLConnection) new URL(url(it)).openConnection();
      cur = c;
      c.setConnectTimeout(connectMs); c.setReadTimeout(readMs); c.setInstanceFollowRedirects(true);
      c.setRequestProperty("User-Agent", "Falar/" + app);
      c.setRequestProperty("Accept-Encoding", "identity");
      if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
      int code;
      try { code = c.getResponseCode(); } catch (IOException e) { if (cancelled) return R_CANCEL; throw e; }
      boolean append = have > 0;
      if (code == 200 && have > 0) { append = false; have = 0; md.reset(); synchronized (st) { st.done = base; } }   // Range не понят — с нуля
      else if (code == 416) { c.disconnect(); pt.delete(); lastWhy = "HTTP 416"; return R_RETRY; }
      else if (code != 200 && code != 206) { c.disconnect(); lastWhy = "HTTP " + code; if (code == 408 || code == 429 || code >= 500) return R_RETRY; fail(it, "HTTP " + code); return R_FATAL; }
      long t0 = System.nanoTime(), b0 = have, since = 0;
      try (InputStream in = c.getInputStream(); OutputStream out = new BufferedOutputStream(new FileOutputStream(pt, append), 1 << 18)) {
        byte[] b = new byte[1 << 16]; int n;
        while ((n = in.read(b)) > 0) {
          out.write(b, 0, n); md.update(b, 0, n); have += n; since += n;
          if (have > it.size) { lastWhy = L.t("сервер прислал больше, чем в манифесте"); pt.delete(); return R_RETRY; }
          if (since >= (1 << 20)) {
            since = 0;
            long now = System.nanoTime();
            synchronized (st) { st.done = base + have; if (now - t0 >= 2_000_000_000L) { st.bps = (have - b0) * 1_000_000_000L / (now - t0); t0 = now; b0 = have; } }
            push(false);
            if (cancelled) return R_CANCEL;
            if (!net.allowed()) { lastWhy = L.t("сеть пропала"); return R_RETRY; }
          }
        }
      } catch (IOException e) { if (cancelled) return R_CANCEL; throw e; }
      finally { c.disconnect(); cur = null; }
      if (have < it.size) { lastWhy = L.f("обрыв на %s МБ", mb(have)); return R_RETRY; }
    }
    String got = hex(md.digest());
    if (!got.equalsIgnoreCase(it.sha256)) { pt.delete(); fail(it, L.t("хэш не сошёлся")); return R_FATAL; }
    Files.move(pt.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    remember(rel(dst), dst.length(), dst.lastModified(), got);
    return R_OK;
  }
  void fail(Item it, String why) {
    synchronized (st) { st.errors.add(it.path + ": " + why); }
    log.log("⬇ " + it.path + ": " + why);
  }
  /** Распаковка по одной записи через временный файл; путь наружу каталога — ошибка всего архива. */
  void unpack(Item it, File zip) throws IOException {
    File root = new File(dir, it.unpackTo == null ? "." : it.unpackTo).getCanonicalFile();
    try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 1 << 20))) {
      ZipEntry e;
      byte[] b = new byte[1 << 16];
      while ((e = z.getNextEntry()) != null) {
        File out = new File(root, e.getName()).getCanonicalFile();
        if (!out.getPath().startsWith(root.getPath() + File.separator)) throw new IOException("небезопасный путь в архиве: " + e.getName());
        if (e.isDirectory()) { out.mkdirs(); continue; }
        out.getParentFile().mkdirs();
        File tmp = new File(out.getPath() + ".tmp");
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 18)) { int n; while ((n = z.read(b)) > 0) o.write(b, 0, n); }
        Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        if (cancelled) throw new IOException("остановлено");
      }
    }
  }
  boolean nap(int ms) {
    long end = System.currentTimeMillis() + ms;
    while (System.currentTimeMillis() < end) {
      if (cancelled) return false;
      try { Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis()))); } catch (InterruptedException e) { return !cancelled; }
    }
    return !cancelled;
  }
  void push(boolean force) {
    long now = System.currentTimeMillis();
    if (!force && now - lastWatch < 250) return;
    lastWatch = now;
    if (watch != null) watch.onState(state());
  }
  public static String mb(long b) { return String.format(Locale.ROOT, "%.1f", b / 1e6); }
  /** Строка прогресса для экрана и уведомления. */
  public static String describe(State s) {
    switch (s.phase) {
      case DOWN: {
        int pct = s.total > 0 ? (int) (s.done * 100 / s.total) : 0;
        return L.f("Загрузка %d %% · %s из %s МБ", pct, mb(s.done), mb(s.total)) + (s.bps > 0 ? L.f(" · %s МБ/с", mb(s.bps)) : "") + (s.file.isEmpty() ? "" : " · " + s.file);
      }
      case WAIT: return L.f("Ждём сеть · скачано %s из %s МБ", mb(s.done), mb(s.total));
      default: return s.message;
    }
  }
}
