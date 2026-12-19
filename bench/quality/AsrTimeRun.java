package dev.agenttranslator;

import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.json.JSONArray;
import org.json.JSONObject;

/** Время распознавания parakeet на телефоне (шаг 16г): одна модель на процесс — пик памяти считается у самого процесса,
 *  те же куски записей комнаты по порядку, тем же путём, что в приложении (Engine.offline, createStream → acceptWaveform
 *  → decode → getResult). Первые WARM кусков — разогрев, не в счёт. Тексты пишутся — для сверки с ПК.
 *
 *    taskset f0 app_process -Djava.class.path=asr.jar -Djava.library.path=DT /system/bin dev.agenttranslator.AsrTimeRun
 *         <каталог модели> <потоков> <куски.bin: int16 подряд> <куски.json: {"lens": […]}> <выход.json> */
public class AsrTimeRun {
  static final int WARM = 5, SR = 16000;

  public static void main(String[] a) throws Exception {
    System.loadLibrary("onnxruntime_sherpa"); System.loadLibrary("sherpa-onnx-jni");   // как Engine
    File dir = new File(a[0]); int threads = Integer.parseInt(a[1]);
    JSONArray lens = new JSONObject(new String(Files.readAllBytes(Paths.get(a[3])), StandardCharsets.UTF_8)).getJSONArray("lens");
    ByteBuffer pcm = ByteBuffer.wrap(Files.readAllBytes(Paths.get(a[2]))).order(ByteOrder.LITTLE_ENDIAN);
    float[][] chunks = new float[lens.length()][];
    double sec = 0;
    for (int k = 0; k < chunks.length; k++) {
      float[] x = new float[lens.getInt(k)];
      for (int i = 0; i < x.length; i++) x[i] = pcm.getShort() / 32768f;
      chunks[k] = x; sec += x.length / (double) SR;
    }
    long t0 = System.nanoTime();
    OfflineRecognizer r = Engine.offline(dir, threads);
    double loadMs = (System.nanoTime() - t0) / 1e6;
    for (int k = 0; k < Math.min(WARM, chunks.length); k++) text(r, chunks[k]);
    JSONArray ms = new JSONArray(), texts = new JSONArray();
    double total = 0;
    for (float[] x : chunks) {
      long s = System.nanoTime();
      String t = text(r, x);
      double d = (System.nanoTime() - s) / 1e6;
      total += d; ms.put(Math.round(d * 10) / 10.0); texts.put(t);
    }
    JSONObject out = new JSONObject().put("model", dir.getPath()).put("threads", threads).put("load_ms", Math.round(loadMs))
        .put("chunks", chunks.length).put("audio_sec", Math.round(sec * 10) / 10.0).put("total_ms", Math.round(total))
        .put("rtf", Math.round(total / 1000 / sec * 10000) / 10000.0).put("ms", ms).put("texts", texts);
    for (String line : new String(Files.readAllBytes(Paths.get("/proc/self/status")), StandardCharsets.UTF_8).split("\n"))
      if (line.startsWith("VmHWM") || line.startsWith("VmRSS")) out.put(line.split(":")[0], line.split(":")[1].trim());
    Files.write(Paths.get(a[4]), out.toString(1).getBytes(StandardCharsets.UTF_8));
    System.out.println(dir.getName() + ": " + chunks.length + " кусков, " + Math.round(sec) + " с звука, распознавание "
        + Math.round(total) + " мс (RTF " + out.getDouble("rtf") + "), загрузка " + Math.round(loadMs) + " мс, пик памяти "
        + out.optString("VmHWM"));
    r.release();
  }

  static String text(OfflineRecognizer r, float[] x) {
    OfflineStream st = r.createStream();
    try { st.acceptWaveform(x, SR); r.decode(st); return r.getResult(st).getText().trim(); } finally { st.release(); }
  }
}
