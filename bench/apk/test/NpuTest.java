package dev.agenttranslator;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONObject;

/** Готовые графы QNN (Npu.prebuilt, prebuiltArch): путь, который ищет приложение, — ровно путь файла в манифесте
 *  моделей. Разойдись они — телефон скачал бы граф (ModelStore.npuFor), не нашёл бы его и остался без NPU: общая модель
 *  при готовом графе не качается. Запуск: bash bench/apk/test.sh. */
public class NpuTest {
  int fails = 0, checks = 0;
  void ok(boolean c, String what) { checks++; if (!c) { fails++; System.out.println("  ПРОВАЛ: " + what); } }
  void eq(Object a, Object b, String what) { ok(Objects.equals(a, b), what + ": " + a + " ≠ " + b); }

  public int run(String manifest) throws Exception {
    eq(Npu.socBase("SM8750-AC"), "SM8750", "S1 приписка варианта чипа (Galaxy S25 у AI Hub)");
    eq(Npu.socBase(" sm8550 "), "SM8550", "S1 строчные и пробелы");
    eq(Npu.socBase(null), "", "S1 нет модели чипа (до Android 12)");
    eq(Npu.htpArch("SM8950"), "85", "S2 8 Elite Gen 6 — v85");
    eq(Npu.htpArch("SM8975"), "85", "S2 8 Elite Extreme Gen 6 — v85");
    eq(Npu.htpArch("SM8750-AC"), "79", "S2 поколение — и с припиской варианта");
    eq(Npu.htpArch("MT6899"), "", "S2 MediaTek — не HTP");
    eq(Npu.prebuilt("SM8550"), Npu.QNN_CTX + "qnn-sm8550.onnx", "P1 свой граф — в каталоге версии QNN");
    eq(Npu.prebuiltBin(Npu.prebuilt("SM8550")), Npu.QNN_CTX + "qnn-sm8550.bin", "P1 контекст рядом");
    eq(Npu.prebuilt(""), "", "P1 нет чипа — нет графа");
    eq(Npu.prebuiltArch("73"), Npu.QNN_CTX + "qnn-v73.onnx", "P2 запасной граф поколения");

    // каждый готовый граф манифеста находится приложением по своему полю soc / htp, и у каждого .onnx есть .bin
    JSONArray fs = new JSONObject(new String(Files.readAllBytes(new File(manifest).toPath()), StandardCharsets.UTF_8)).getJSONArray("files");
    java.util.Set<String> paths = new java.util.HashSet<>();
    for (int i = 0; i < fs.length(); i++) paths.add(fs.getJSONObject(i).getString("path"));
    int own = 0, arch = 0;
    for (int i = 0; i < fs.length(); i++) {
      JSONObject f = fs.getJSONObject(i);
      String p = f.getString("path");
      if (!p.startsWith("npu/qnn-") || !p.endsWith(".onnx")) continue;
      ok(p.startsWith(Npu.QNN_CTX), "M1 " + p + ": граф не в каталоге " + Npu.QNN_CTX + " — собран не той версией QNN, что в APK");
      ok(paths.contains(Npu.prebuiltBin(p)), "M2 у " + p + " нет контекста .bin в манифесте");
      if (!f.optString("soc").isEmpty()) { own++; eq(Npu.prebuilt(f.getString("soc")), p, "M3 свой граф чипа " + f.getString("soc")); }
      else if (!f.optString("htp").isEmpty()) { arch++; eq(Npu.prebuiltArch(f.getString("htp")), p, "M4 запасной граф v" + f.getString("htp")); }
      else ok(false, "M5 у графа " + p + " нет ни soc, ни htp — телефон его не выберет");
      ok("qualcomm".equals(f.optString("chip")), "M6 граф " + p + " — только для Snapdragon (chip = qualcomm)");
    }
    ok(own > 0 && arch > 0, "M7 в манифесте есть и свои графы чипов, и запасные поколений: " + own + " и " + arch);

    System.out.println("Npu: " + checks + " проверок, " + (fails == 0 ? "все прошли" : fails + " не прошли"));
    return fails;
  }

  public static void main(String[] a) throws Exception { System.exit(new NpuTest().run(a[0]) == 0 ? 0 : 1); }
}
