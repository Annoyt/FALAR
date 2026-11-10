#!/usr/bin/env python3
"""Готовые графы QNN под каждое поколение NPU Snapdragon (владелец 10.11: «собирай под все snapdragon», «на HF делай все»).

Зачем: первая сборка графа на телефоне берёт на пике 2,65–3,13 ГБ (AI Hub 09.11), и на телефонах с 6–8 ГБ она не
помещается (A73: 3,7 ГБ свободно, на пике оставалось 0,77). Готовый граф грузится за 0,4–1,3 с и 0,5–0,9 ГБ. Поэтому
граф собирает AI Hub — из той же модели приложения (npu/encoder-npu.onnx, sha256 7f1d140e…, в AI Hub mn411ryg0) — а
телефон скачивает граф своего поколения (htp_arch).

Что делает:
  submit  — сборка precompiled_qnn_onnx (QAIRT --qairt-version, по умолчанию 2.50 — её библиотеки положим в APK) на
            одном телефоне каждого поколения; профиль и вывод на 162 фразах корпуса — на нём же и на другом телефоне того
            же поколения (подходит ли один граф разным чипам);
  collect — скорость, память, WER по выходам (asr_wer.py, как aihub_asr.py collect).
Только публичное: модель (CC-BY-4.0) и признаки корпуса Tatoeba (bench/air/corpus), уже загруженные (d7doo0dp9).

  .stand/venv-aihub/bin/python bench/npu/aihub_ctx.py submit [--qairt-version 2.50] [--gens v68,v69,…]
  .stand/venv-aihub/bin/python bench/npu/aihub_ctx.py collect .stand/npu/aihub/runs/<…>-ctx.json
"""
import argparse
import json
import sys
import time
from pathlib import Path

import qai_hub as hub

sys.path.insert(0, str(Path(__file__).parent))
import aihub_asr as A  # noqa: E402  (OUT, SPECS, ms_of, collect)

MODEL = "mn411ryg0"          # parakeet-encoder-npu.onnx приложения (09.11)
DATASET = "d7doo0dp9"        # falar-corpus-162: признаки 128×832, длина int32
# поколение → (телефон, под который собирается граф; телефоны, на которых граф проверяется)
GENS = {
    "v68": ("Samsung Galaxy A73 5G", ["Samsung Galaxy A73 5G", "Samsung Galaxy S21 (Family)"]),
    "v69": ("Samsung Galaxy S22 (Family)", ["Samsung Galaxy S22 (Family)", "Xiaomi 12 (Family)"]),
    "v73": ("Samsung Galaxy S23 (Family)", ["Samsung Galaxy S23 (Family)", "Snapdragon 7 Gen 4 QRD"]),
    "v75": ("Samsung Galaxy S24 (Family)", ["Samsung Galaxy S24 (Family)"]),
    "v79": ("Samsung Galaxy S25 (Family)", ["Samsung Galaxy S25 (Family)"]),
    "v81": ("Samsung Galaxy S26 (Family)", ["Samsung Galaxy S26 (Family)"]),
    "v85": ("Snapdragon 8 Elite Gen 6 QRD", ["Snapdragon 8 Elite Gen 6 QRD", "Snapdragon 8 Elite Extreme Gen 6 QRD"]),
    # 10.11: граф v73 под S23 (SM8550) на 7 Gen 4 (SM7750) не грузится (QNN_CONTEXT_ERROR_CREATE_FROM_BINARY) — граф
    # привязан к чипу. Проверка: собранный под слабый чип поколения — грузится ли на сильном?
    "v73-7g4": ("Snapdragon 7 Gen 4 QRD", ["Snapdragon 7 Gen 4 QRD", "Samsung Galaxy S23 (Family)"]),
    # Запасной граф поколения (владелец 10.11: «делай запасные графы») — под самый слабый чип поколения в AI Hub:
    # граф 778G на 888 (S21) дал верный вывод, граф 8 Gen 2 на 7 Gen 4 — нет (вероятно, мало VTCM у слабого).
    "v73-q6690": ("Dragonwing Q-6690 MTP", ["Dragonwing Q-6690 MTP", "Snapdragon 7 Gen 4 QRD", "Samsung Galaxy S23 (Family)"]),
    "v75-sa7255": ("SA7255P ADP", ["SA7255P ADP", "Samsung Galaxy S24 (Family)"]),
}


def submit(a):
    gens = [g.strip() for g in a.gens.split(",") if g.strip()] if a.gens else list(GENS)
    q = f"--qairt_version {a.qairt_version}"
    m = hub.get_model(MODEL)
    ds = hub.get_dataset(DATASET)
    (A.OUT / "runs").mkdir(parents=True, exist_ok=True)
    path = A.OUT / "runs" / f"{time.strftime('%Y%m%d-%H%M%S')}-ctx-{a.qairt_version}.json"
    run = {"started": time.strftime("%Y-%m-%d %H:%M:%S"), "label": f"ctx{a.qairt_version}", "qairt": a.qairt_version,
           "npu_model": MODEL, "dataset": DATASET, "names": A.dataset(length_dtype=A.np.float32)[0], "jobs": [], "compiles": {}}
    for g in gens:
        dev, _ = GENS[g]
        cj = hub.submit_compile_job(model=m, device=hub.Device(dev), name=f"falar parakeet ctx {g} qairt {a.qairt_version}",
                                    input_specs=dict(A.SPECS, length=((1,), "float32")),   # длина — float (qdq_fix.py --float-length)
                                    options=f"--target_runtime precompiled_qnn_onnx {q}")
        run["compiles"][g] = {"device": dev, "job": cj.job_id}
        print(f"{g}: сборка под {dev} — {cj.job_id}", flush=True)
        path.write_text(json.dumps(run, ensure_ascii=False, indent=1))
    for g in gens:
        c = run["compiles"][g]
        cj = hub.get_job(c["job"])
        st = cj.wait()
        if not st.success:
            c["error"] = st.message
            print(f"{g}: сборка не прошла — {st.message}", flush=True)
            path.write_text(json.dumps(run, ensure_ascii=False, indent=1))
            continue
        tm = cj.get_target_model()
        c["target_model"] = tm.model_id
        for dev in GENS[g][1]:
            d = hub.Device(dev)
            j = {"device": dev, "gen": g, "compiled_for": c["device"], "npu_compile": c["job"]}
            try:
                j["npu_profile"] = hub.submit_inference_job(model=tm, device=d, name=f"falar ctx {g} profile",
                                                            profile=True, options=q).job_id
                j["npu_infer"] = hub.submit_inference_job(model=tm, device=d, inputs=ds, name=f"falar ctx {g} wer",
                                                          profile=False, options=q).job_id
            except Exception as e:                       # телефон не берёт задание — записать и дальше
                j["npu_error"] = f"{type(e).__name__}: {e}"
            run["jobs"].append(j)
            print(f"{g} на {dev}: " + ", ".join(f"{k} {v}" for k, v in j.items() if k.startswith("npu_")), flush=True)
            path.write_text(json.dumps(run, ensure_ascii=False, indent=1))
    print(f"задания — {path}")


def collect(a):
    run = json.loads(Path(a.run).read_text())
    for g, c in run["compiles"].items():
        line = f"{g} (собран под {c['device']}): "
        if "error" in c:
            print(line + "сборка не прошла — " + c["error"][:300])
            continue
        cj = hub.get_job(c["job"])
        tm = cj.get_target_model()
        print(line + f"граф {tm.model_id}")
    # скорость, память и WER — по каждому телефону (имя каталога выходов: label-gen-телефон)
    for j in run["jobs"]:
        if "npu_error" in j:
            print(f"  {j['gen']} на {j['device']}: задание не принято — {j['npu_error'][:200]}")
            continue
        pj = hub.get_job(j["npu_profile"])
        st = pj.wait()
        if not st.success:
            print(f"  {j['gen']} на {j['device']}: профиль не прошёл — {st.message[:300]}")
            continue
        s = pj.download_profile().get("execution_summary", {})
        mb = lambda r: "–".join(str(int(x) >> 20) for x in r) if isinstance(r, (list, tuple)) else str(r)
        print(f"  {j['gen']} на {j['device']}: фраза {s.get('estimated_inference_time', 0) / 1000:.1f} мс · загрузка "
              f"{s.get('first_load_time', 0) / 1e6:.2f} с (пик {mb(s.get('first_load_memory_peak_range'))} МБ), снова "
              f"{s.get('warm_load_time', 0) / 1e6:.2f} с (пик {mb(s.get('warm_load_memory_peak_range'))} МБ)")
    sub = dict(run, jobs=[dict(j, device=f"{j['gen']}-{j['device']}") for j in run["jobs"] if "npu_error" not in j])
    tmp = Path(a.run).with_suffix(".collect.json")
    tmp.write_text(json.dumps(sub, ensure_ascii=False, indent=1))
    A.collect(argparse.Namespace(run=str(tmp)))


# Готовый граф AI Hub — с квантованными входом и выходом (uint16), как QDQ-модель приложения без своих Q/DQ по краям:
# признаки — шаг 1,6751394e-4, ноль 26060; длина — шаг 0,5, ноль 2 (2·L+2); выход — шаг 7,237623e-6, ноль 29936
# (прочитано из npu/encoder-npu.onnx, совпадает с qio-прогонами 09.11). Набор d78zzpyw7 — 162 фразы в этой сетке.
QIO = {"in": [0.00016751393559388816, 26060], "out": [7.237622867251048e-06, 29936], "dataset": "d78zzpyw7"}


def infer_qio(a):
    run = json.loads(Path(a.run).read_text())
    ds = hub.get_dataset(QIO["dataset"])
    q = f"--qairt_version {run['qairt']}"
    run["qio"] = QIO
    for j in run["jobs"]:
        if "npu_error" in j:
            continue
        c = run["compiles"][j["gen"]]
        tm = hub.get_job(c["job"]).get_target_model()
        j["npu_infer_float"] = j.get("npu_infer")
        j["npu_infer"] = hub.submit_inference_job(model=tm, device=hub.Device(j["device"]), inputs=ds,
                                                  name=f"falar ctx {j['gen']} wer u16", options=q).job_id
        print(f"{j['gen']} на {j['device']}: вывод u16 {j['npu_infer']}", flush=True)
    Path(a.run).write_text(json.dumps(run, ensure_ascii=False, indent=1))


def main():
    ap = argparse.ArgumentParser()
    sp = ap.add_subparsers(dest="cmd", required=True)
    s = sp.add_parser("submit")
    s.add_argument("--qairt-version", default="2.50")
    s.add_argument("--gens", default="", help="через запятую, напр. v68,v73; по умолчанию все")
    c = sp.add_parser("collect")
    c.add_argument("run")
    iq = sp.add_parser("infer-qio")
    iq.add_argument("run")
    a = ap.parse_args()
    return {"submit": submit, "collect": collect, "infer-qio": infer_qio}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main() or 0)
