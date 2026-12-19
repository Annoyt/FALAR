package dev.agenttranslator;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/** Распознавание на NPU — где оно возможно и с какими параметрами (NpuAsr — само распознавание): Snapdragon — QNN,
 *  MediaTek — дополнение ONNX Runtime для NeuroPilot (своя сборка с int16, bench/npu/neuropilot-ep; ветка mtk-npu).
 *
 *  Владелец 09.11: переключатель в «Экспериментальном», по умолчанию включён там, где NPU есть. Нужны три вещи:
 *  чип Qualcomm, библиотеки QNN в APK (сборка NPU=1 bench/apk/build.sh — лицензия Qualcomm AI Stack, Licenses) и
 *  модель модуля npu (nemo128.onnx и готовый граф своего чипа qnn-<soc>.onnx/.bin или общая encoder-npu.onnx). Чего-то
 *  нет — причина словами для «Экспериментального», и распознаёт процессор, как раньше. Готовый граф (prebuilt, с 0.38.0)
 *  на телефоне не собирается; без него граф собирается при первом запуске и сохраняется (NpuAsr, ctx). */
final class Npu {
  static final String PREF = "npu";
  static final String MODEL = ModelStore.NPU_QNN_MODEL, PRE = "npu/nemo128.onnx";
  /** MediaTek: своя модель (A16W8 — веса int8, активации int16 симметрично, bench/npu/mtk_quant.py) и дополнение ORT. */
  static final String MODEL_MTK = "npu/encoder-mtk.onnx", MTK_EP = "libonnxruntime_providers_neuropilot.so",
      MTK_CAP = "libneuron_op_capability.so";
  enum Chip { SNAPDRAGON, MEDIATEK }
  /** Проверенные чипы MediaTek (Build.SOC_MODEL): на них NPU прошёл стенд (POCO X7 Pro, MT6899: 162 фразы, WER = fp32,
   *  4,5 раза меньше энергии на фразу). Остальные пробуются тоже — NPU в своём процессе (NpuService): его падение
   *  приложению не страшно (Redmi Note 10 Pro, MT6891, Neuron 5, 10.11: дополнение падает при создании сессии — раньше
   *  ронял весь Falar), причина уходит в журнал и статистику, до новой версии или прошивки — процессор. */
  static final java.util.Set<String> MTK_OK = new java.util.HashSet<>(java.util.Arrays.asList("MT6899"));

  /** Чип проверен на стенде: MediaTek — MTK_OK, Snapdragon — поколение HTP известно (htpArch). Только для журнала:
   *  пробуется NPU на любом. */
  static boolean verified(Chip c, String soc) {
    if (c == Chip.MEDIATEK) return soc != null && MTK_OK.contains(soc.toUpperCase(java.util.Locale.ROOT));
    return c == Chip.SNAPDRAGON && !htpArch(soc).isEmpty();
  }

  /** Чип MediaTek: с Android 12 — Build.SOC_MANUFACTURER («Mediatek»), раньше — Build.HARDWARE / BOARD («mt6893»…). */
  static boolean mediatek(int sdk, String socManufacturer, String hardware, String board) {
    if (sdk >= 31 && socManufacturer != null && !socManufacturer.isEmpty()) return socManufacturer.equalsIgnoreCase("Mediatek");
    String h = (hardware == null ? "" : hardware) + " " + (board == null ? "" : board);
    return h.toLowerCase(java.util.Locale.ROOT).matches(".*\\bmt\\d{4}\\b.*");
  }

  static boolean mediatek() {
    String soc = android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MANUFACTURER : "";
    return mediatek(android.os.Build.VERSION.SDK_INT, soc, android.os.Build.HARDWARE, android.os.Build.BOARD);
  }

  /** Чей NPU в телефоне, или null — ни тот, ни другой. */
  static Chip chip() { return snapdragon() ? Chip.SNAPDRAGON : mediatek() ? Chip.MEDIATEK : null; }

  /** Готовый граф QNN под чип (bench/npu/aihub_ctx.py → qnn_ctx_float.py; владелец 10.11: «собирай под все
   *  snapdragon», «на HF делай все»): npu/qnn-<версия>/qnn-<soc>.onnx и рядом контекст qnn-<soc>.bin. Граф привязан к чипу, а
   *  не к поколению NPU (AI Hub 10.11: граф SM8550 на SM7750, оба v73, — QNN_CONTEXT_ERROR_CREATE_FROM_BINARY), поэтому
   *  имя — по Build.SOC_MODEL. Первая сборка на телефоне берёт на пике до 3,1 ГБ, готовый граф грузится за 1,4–2,1 с и
   *  ~0,6 ГБ. Нет графа своего чипа — общая модель, граф собирается на телефоне (если хватит памяти). */
  /** Версия QNN в APK (build.sh сверяет её с VERSION каталога библиотек): готовые графы собраны AI Hub этой же
   *  версией QAIRT и лежат в своём каталоге — граф новее библиотеки она не грузит, а с новой версией графы
   *  пересобираются в новый каталог, и прежние выпуски продолжают качать свои. С 17.12 — 2.53: ядро v85. */
  static final String QNN_VERSION = "2.53", QNN_CTX = "npu/qnn-" + QNN_VERSION + "/";
  /** Модель чипа без приписки варианта («SM8750-AC» — у AI Hub чип Galaxy S25; «sm8550» → «SM8550»). */
  static String socBase(String soc) {
    if (soc == null) return "";
    String s = soc.trim().toUpperCase(java.util.Locale.ROOT);
    int i = s.indexOf('-'); if (i > 0) s = s.substring(0, i);
    i = s.indexOf(' '); if (i > 0) s = s.substring(0, i);
    return s;
  }
  static String prebuilt(String soc) {
    String s = socBase(soc);
    return s.isEmpty() ? "" : QNN_CTX + "qnn-" + s.toLowerCase(java.util.Locale.ROOT) + ".onnx";
  }
  static String prebuiltBin(String onnx) { return onnx.replaceFirst("\\.onnx$", ".bin"); }
  /** Запасной готовый граф поколения NPU (npu/qnn-v73.onnx …): собран под самый слабый чип поколения в AI Hub — для
   *  чипов этого поколения без своего графа (граф 778G на 888 дал верный вывод; граф 8 Gen 2 на 7 Gen 4 — нет). */
  static String prebuiltArch(String arch) { return arch == null || arch.isEmpty() ? "" : QNN_CTX + "qnn-v" + arch + ".onnx"; }
  /** Скачанный готовый граф (оба файла): свой чипа, иначе запасной поколения; "" — нет никакого. */
  static String prebuiltPath(File models) {
    for (String p : new String[]{prebuilt(socModel()), prebuiltArch(htpArch(socModel()))})
      if (!p.isEmpty() && new File(models, p).exists() && new File(models, prebuiltBin(p)).exists()) return p;
    return "";
  }
  /** Готовый граф этого телефона уже скачан: граф на телефоне не собирается. */
  static boolean prebuiltReady(Chip c, File models) { return c == Chip.SNAPDRAGON && !prebuiltPath(models).isEmpty(); }
  /** Модель кодировщика под чип (путь в каталоге моделей): Snapdragon — готовый граф (свой или запасной), если он есть,
   *  иначе общая модель (граф собирается на телефоне); MediaTek — своя модель (граф собирает NeuroPilot телефона). */
  static String model(Chip c, File models) {
    if (c == Chip.MEDIATEK) return MODEL_MTK;
    String p = c == Chip.SNAPDRAGON ? prebuiltPath(models) : "";
    return p.isEmpty() ? MODEL : p;
  }

  /** Чип Qualcomm: с Android 12 — Build.SOC_MANUFACTURER, раньше — по Build.HARDWARE / BOARD («qcom», «sm8350»…). */
  static boolean snapdragon(int sdk, String socManufacturer, String hardware, String board) {
    if (sdk >= 31 && socManufacturer != null && !socManufacturer.isEmpty()) return socManufacturer.equalsIgnoreCase("QTI");
    String h = (hardware == null ? "" : hardware) + " " + (board == null ? "" : board);
    return h.toLowerCase(java.util.Locale.ROOT).matches(".*\\b(qcom|sm\\d{4}|sdm\\d{3,4}|lahaina|taro|kalama|pineapple|sun|canoe)\\b.*");
  }

  static boolean snapdragon() {
    String soc = android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MANUFACTURER : "";
    return snapdragon(android.os.Build.VERSION.SDK_INT, soc, android.os.Build.HARDWARE, android.os.Build.BOARD);
  }

  /** Модель чипа (Build.SOC_MODEL: «SM7325», «MT6899»); до Android 12 её нет — пусто. */
  static String socModel() { return android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MODEL : ""; }

  /** Чип, чью модель NPU этому телефону качать (поле chip у файлов модуля npu в models/manifest.json), или null —
   *  NPU здесь не будет вовсе (unsupported), и модель на 0,6 ГБ не нужна. */
  static String manifestChip(Chip c, String soc, File libDir) {
    if (unsupported(c, soc, libDir) != null) return null;
    return c == Chip.MEDIATEK ? "mediatek" : "qualcomm";
  }

  /** Почему на этом телефоне в этой сборке NPU не будет при любой модели (надпись L.k), или null. Непроверенный чип —
   *  не причина (владелец 10.11: «если не работает — чтобы шёл процессор»): NPU пробуется в своём процессе, отказ
   *  запоминается до новой версии Falar или прошивки (TranslatorService.startNpu). */
  static String unsupported(Chip c, String soc, File libDir) {
    if (c == null) return L.k("не Snapdragon и не MediaTek");
    boolean libs = c == Chip.MEDIATEK ? new File(libDir, MTK_EP).exists() && new File(libDir, MTK_CAP).exists()
        : new File(libDir, "libQnnHtp.so").exists();
    if (!libs) return L.k("в этой сборке нет библиотек NPU");
    return null;
  }

  /** Почему NPU сейчас нельзя (надпись L.k), или null. */
  static String unavailable(Chip c, File libDir, File models) {
    String why = unsupported(c, socModel(), libDir);
    if (why != null) return why;
    if (!new File(models, model(c, models)).exists() || !new File(models, PRE).exists()) return L.k("нет модели NPU");
    return null;
  }

  /** Параметры дополнения NeuroPilot (POCO X7 Pro 10.11): расчёт fp32-частей в fp16; без пробной компиляции и частями
   *  графа по 160 МБ — иначе сборка одной частью 0,6 ГБ съедала память до 0,8 ГБ свободных; граф DLA — отдельными
   *  файлами рядом с ctx (ep.context_embed_mode=0: без лишней копии при загрузке). */
  static Map<String, String> neuronOptions(File libDir) {
    Map<String, String> o = new HashMap<>();
    o.put(NpuAsr.EP_LIBRARY, new File(libDir, MTK_EP).getPath());
    o.put("NEURON_FLAG_USE_FP16", "1");
    o.put("NEURON_FLAG_SKIP_CAPABILITY_PROBE", "1");
    o.put("NEURON_FLAG_MAX_PARTITION_BYTES", String.valueOf(160L << 20));
    o.put("ep.context_embed_mode", "0");
    return o;
  }

  /** Поколение HTP по модели чипа (Build.SOC_MODEL). На Galaxy A52s (778G, v68) без него QNN 2.42 не создаёт
   *  устройство (QNN_DEVICE_ERROR_INVALID_CONFIG, RTL 09.11), и ONNX Runtime молча считает граф процессором. "" —
   *  не знаем: тогда поколение определяет сам QNN (на S26 v81 так работало). */
  static String htpArch(String soc) {
    if (soc == null) return "";
    switch (socBase(soc)) {
      case "SM8350": case "SM7325": case "SM7350": return "68";
      case "SM8450": case "SM8475": case "SM7450": case "SM7475": return "69";
      case "SM8550": case "SM8635": case "SM7675": case "SM7550": case "SM7435": case "SM6450": case "SM7750": return "73";
      case "SM8650": return "75";
      case "SM8750": return "79";
      case "SM8850": case "SM8845": return "81";
      case "SM8950": case "SM8975": return "85";              // 8 Elite Gen 6 и Extreme Gen 6 (AI Hub 17.12)
      default: return "";
    }
  }

  /** Параметры QNN для ONNX Runtime: HTP из каталога библиотек приложения, «рывок» скорости на время распознавания
   *  фразы (как в замерах AI Hub), сборка графа с полной оптимизацией; поколение HTP — htpArch. */
  static Map<String, String> qnnOptions(File libDir) {
    Map<String, String> o = new HashMap<>();
    o.put("backend_path", new File(libDir, "libQnnHtp.so").getPath());
    String arch = htpArch(socModel());
    if (!arch.isEmpty()) o.put("htp_arch", arch);
    o.put("htp_performance_mode", "burst");
    o.put("htp_graph_finalization_optimization_mode", "3");
    return o;
  }

  /** Части HTP (skel) грузит DSP по ADSP_LIBRARY_PATH — каталог библиотек приложения (extractNativeLibs=true). */
  static void adspPath(File libDir) {
    try { android.system.Os.setenv("ADSP_LIBRARY_PATH", libDir.getPath(), true); } catch (Exception ignored) {}
  }
}
