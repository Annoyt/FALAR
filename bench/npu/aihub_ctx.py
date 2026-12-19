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
# Граф → (телефон, под который он собирается; телефоны, на которых он проверяется). Имя — модель чипа (Build.SOC_MODEL
# строчными, как в файле npu/qnn-<версия>/qnn-<soc>.onnx). Граф привязан к чипу: граф SM8550 на SM7750 (оба v73) —
# QNN_CONTEXT_ERROR_CREATE_FROM_BINARY (10.11), а собранный под самый слабый чип поколения идёт и на сильных (граф 778G
# на 888, Q-6690 на 7 Gen 4 и 8 Gen 2, SA7255P на 8 Gen 3) — он и есть запасной граф поколения (FALLBACK).
GENS = {
    "sm7325": ("Samsung Galaxy A73 5G", ["Samsung Galaxy A73 5G", "Samsung Galaxy S21 (Family)"]),
    "sm8450": ("Samsung Galaxy S22 (Family)", ["Samsung Galaxy S22 (Family)", "Xiaomi 12 (Family)"]),
    "sm8550": ("Samsung Galaxy S23 (Family)", ["Samsung Galaxy S23 (Family)"]),
    "sm7750": ("Snapdragon 7 Gen 4 QRD", ["Snapdragon 7 Gen 4 QRD", "Samsung Galaxy S23 (Family)"]),
    "qcm6690": ("Dragonwing Q-6690 MTP", ["Dragonwing Q-6690 MTP", "Snapdragon 7 Gen 4 QRD", "Samsung Galaxy S23 (Family)"]),
    "sm8650": ("Samsung Galaxy S24 (Family)", ["Samsung Galaxy S24 (Family)"]),
    "sa7255p": ("SA7255P ADP", ["SA7255P ADP", "Samsung Galaxy S24 (Family)"]),
    "sm8750": ("Samsung Galaxy S25 (Family)", ["Samsung Galaxy S25 (Family)"]),
    "sm8850": ("Samsung Galaxy S26 (Family)", ["Samsung Galaxy S26 (Family)"]),
    "sm8950": ("Snapdragon 8 Elite Gen 6 QRD", ["Snapdragon 8 Elite Gen 6 QRD", "Snapdragon 8 Elite Extreme Gen 6 QRD"]),
    "sm8975": ("Snapdragon 8 Elite Extreme Gen 6 QRD", ["Snapdragon 8 Elite Extreme Gen 6 QRD"]),
}
# Свои графы чипов-телефонов (у Q-6690 и SA7255P — не телефоны — своего графа в приложении нет) и запасной граф
# каждого поколения — собранный под самый слабый его чип в AI Hub.
OWN = ["sm7325", "sm8450", "sm8550", "sm7750", "sm8650", "sm8750", "sm8850", "sm8950", "sm8975"]
FALLBACK = {"68": "sm7325", "69": "sm8450", "73": "qcm6690", "75": "sa7255p", "79": "sm8750", "81": "sm8850", "85": "sm8950"}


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


def app(a):
    """Графы сборки → файлы приложения: ctx-<версия>/app/qnn-<soc>.onnx/.bin (свои, OWN) и qnn-v<NN> (запасные, FALLBACK)
    — обёртка qnn_ctx_float.py (вход и выход float), контексты — жёсткими ссылками на распакованный model.bin."""
    import subprocess, zipfile
    run = json.loads(Path(a.run).read_text())
    base = A.OUT / f"ctx-{run['qairt']}"
    out = base / "app"; out.mkdir(parents=True, exist_ok=True)
    conv = [str(A.P / ".stand/venv-qnn/bin/python"), "-I", str(Path(__file__).with_name("qnn_ctx_float.py"))]
    src = {}
    for g, c in run["compiles"].items():
        if "error" in c:
            print(f"{g}: сборка не прошла — пропускаю", flush=True); continue
        d = base / g
        x = next(d.glob("x/*/model.onnx"), None)
        if x is None:
            d.mkdir(parents=True, exist_ok=True)
            hub.get_job(c["job"]).get_target_model().download(str(d / "model"))
            z = d / "model.onnx.zip"
            zipfile.ZipFile(z).extractall(d / "x"); z.unlink()
            x = next(d.glob("x/*/model.onnx"))
        src[g] = x.parent
    for g in OWN:
        if g in src: subprocess.run(conv + [str(src[g]), str(out), g], check=True)
    for arch, g in FALLBACK.items():
        if g in src: subprocess.run(conv + [str(src[g]), str(out), "v" + arch], check=True)


def manifest(a):
    """Записи готовых графов в models/manifest.json: прежние npu/qnn-* убираются, файлы ctx-<версия>/app — в
    npu/qnn-<версия>/ с размером и sha256; свои — с полем soc, запасные — с htp."""
    import hashlib
    ver = a.qairt_version
    app_dir = A.OUT / f"ctx-{ver}" / "app"
    mf = Path(a.manifest)
    m = json.loads(mf.read_text(encoding="utf-8"))
    files = [f for f in m["files"] if not f["path"].startswith("npu/qnn-")]
    names = {v: k for k, v in FALLBACK.items()}
    dev = {g: d for g, (d, _) in GENS.items()}
    for f in sorted(app_dir.glob("qnn-*.onnx")) + sorted(app_dir.glob("qnn-*.bin")):
        label = f.stem[len("qnn-"):]
        h = hashlib.sha256()
        with open(f, "rb") as fh:
            for c in iter(lambda: fh.read(1 << 20), b""): h.update(c)
        path = f"npu/qnn-{ver}/{f.name}"
        e = {"path": path, "size": f.stat().st_size, "sha256": h.hexdigest(), "tier": "optional", "module": "npu",
             "chip": "qualcomm"}
        what = "граф: узел EPContext со ссылкой на контекст, вход и выход float (bench/npu/qnn_ctx_float.py)" \
            if f.suffix == ".onnx" else "контекст QNN — граф кодировщика для NPU"
        if label.startswith("v"):
            g = FALLBACK[label[1:]]
            e["htp"] = label[1:]
            built = f"{g.upper()} ({dev[g]}) — самый слабый чип поколения v{label[1:]} в AI Hub"
            role = f"запасной граф поколения v{label[1:]} ({what}) — для чипов v{label[1:]} без своего графа"
        else:
            e["soc"] = label.upper()
            built = f"{label.upper()} ({dev[label]})"
            role = f"{what}; свой граф чипа {label.upper()}: на телефоне граф не собирается, загрузка ~0,6 ГБ"
        e.update({"license": "CC-BY-4.0", "source": {"type": "hf", "repo": m["own_repo"], "file": path, "revision": "main"},
                  "derived_from": f"npu/encoder-npu.onnx (sha256 7f1d140e…): готовый граф QNN, собранный Qualcomm AI Hub "
                                  f"(precompiled_qnn_onnx, QAIRT {ver}) под {built} — bench/npu/aihub_ctx.py",
                  "role": role})
        files.append(e)
    m["files"] = files
    mf.write_text(json.dumps(m, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"графов в манифесте: {sum(1 for f in files if f['path'].startswith('npu/qnn-'))} (npu/qnn-{ver}/)")


def wrapcheck(a):
    """Обёртка приложения (float на краях) вокруг контекста с uint16 на краях (чипы без fp16: 778G, 7 Gen 4, Q-6690) —
    на настоящих телефонах AI Hub: 162 фразы корпуса, WER. По родным именам входов стенд AI Hub квантует поданные данные
    сам, под контекст («Unexpected input data type», 10.11), поэтому входы здесь переименованы (audio_f, len_f), и
    набор — тот же, с такими ключами (falar-corpus-162-flen-renamed). Граф и арифметика — ровно как в приложении."""
    import subprocess, tempfile
    run = json.loads(Path(a.run).read_text())
    ver = run["qairt"]
    conv = [str(A.P / ".stand/venv-qnn/bin/python"), "-I", str(Path(__file__).with_name("qnn_ctx_float.py"))]
    ds = hub.get_dataset(a.dataset)
    jobs = []
    saved = Path(a.run).with_name(Path(a.run).stem + "-wrap.json")
    if a.jobs:                                      # уже отправленные (сеть оборвалась до итогов): «g:телефон:задание;…»
        jobs = [tuple(x.split(":", 2)) for x in a.jobs.split(";")]
    for spec in ([] if a.jobs else a.checks.split(";")):
        g, devs = spec.split(":", 1)
        src = next((A.OUT / f"ctx-{ver}" / g).glob("x/*/model.onnx")).parent
        d = Path(tempfile.mkdtemp(prefix=f"wrap-{g}-", dir=A.OUT))
        subprocess.run(conv + [str(src), str(d), g, "--inputs", "audio_f,len_f"], check=True)
        m = hub.upload_model(str(d))
        for dev in devs.split(","):
            j = hub.submit_inference_job(model=m, device=hub.Device(dev), inputs=ds, name=f"falar wrapper {g} wer",
                                         options=f"--qairt_version {ver}")
            jobs.append((g, dev, j.job_id)); print(f"{g} на {dev}: обёртка {m.model_id}, вывод {j.job_id}", flush=True)
            saved.write_text(json.dumps(jobs, ensure_ascii=False))   # номера — сразу на диск: итоги можно забрать и потом
    names = run["names"]
    for g, dev, jid in jobs:
        j = hub.get_job(jid); st = j.wait()
        if not st.success:
            print(f"{g} на {dev}: не прошло — {st.message[:300]}"); continue
        outs = j.download_output_data()
        key = next(k for k in outs if outs[k][0].ndim == 3); lkey = next(k for k in outs if k != key)
        d = A.OUT / (f"wrap{ver}-{g}-" + dev.replace(" ", "_").replace("(", "").replace(")", ""))
        d.mkdir(parents=True, exist_ok=True)
        for i, n in enumerate(names):
            A.np.asarray(outs[key][i], A.np.float32).reshape(1024, -1).tofile(d / f"{n}.f32")
            (d / f"{n}.len").write_text(str(int(A.np.rint(A.np.asarray(outs[lkey][i]).ravel()[0]))))
        r = subprocess.run([str(A.P / ".stand/venv-qnn/bin/python"), "-I", str(Path(__file__).with_name("asr_wer.py")), str(d)],
                           capture_output=True, text=True)
        print(f"{g} на {dev}: выход {outs[key][0].dtype} · {r.stdout.strip().split(' ', 1)[-1]}")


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
    wc = sp.add_parser("wrapcheck")
    wc.add_argument("run")
    wc.add_argument("--dataset", default="d7dpv8487", help="162 фразы, ключи audio_f и len_f")
    wc.add_argument("--checks", default="sm7325:Samsung Galaxy A73 5G;sm7750:Snapdragon 7 Gen 4 QRD;qcm6690:Snapdragon 7 Gen 4 QRD")
    wc.add_argument("--jobs", default="", help="только забрать итоги уже отправленных: «g:телефон:задание;…»")
    ap_ = sp.add_parser("app")
    ap_.add_argument("run")
    mf = sp.add_parser("manifest")
    mf.add_argument("--qairt-version", required=True)
    mf.add_argument("--manifest", default=str(Path(__file__).resolve().parents[2] / "models/manifest.json"))
    a = ap.parse_args()
    return {"submit": submit, "collect": collect, "infer-qio": infer_qio, "app": app, "manifest": manifest, "wrapcheck": wrapcheck}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main() or 0)
