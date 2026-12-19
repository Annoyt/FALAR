#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 20, поправка 3 (после замера, не критерий): насколько путь ZipEnhancer меняет число. Вариант zipenhancer-w3 —
очищенный звук ZipEnhancer (окна 2 с), но реплики 2–3 с — проходом целиком, как у пайплайна modelscope (до 3 с
целиком помещается в 4 ГБ, если onnxruntime выделяет память по запросу и отдаёт её после прогона).

Окружение — как у se_run.sh gpu, под общим замком и сторожем температуры:
    flock -o .stand/heavy.lock env HOT=85 COOL=70 .stand/thermal_guard.sh taskset -c 2 env LD_LIBRARY_PATH=… \
        PYTHONPATH=~/tools/ort-gpu-pkg ~/tools/venv-comet-gpu/bin/python tools/se_zip_whole.py
затем: bash tools/se_run.sh gpu asr zipenhancer-w3; tools/se_eval.py score zipenhancer-w3 zipenhancer
"""
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import onnxruntime as ort  # noqa: E402
import se_eval  # noqa: E402
import se_zoo  # noqa: E402

LO, HI = 2.0, 3.0

_orig = ort.InferenceSession
ort.InferenceSession = lambda path, so=None, providers=None, **kw: _orig(
    path, so, providers=[(p[0], dict(p[1], arena_extend_strategy='kSameAsRequested')) if isinstance(p, tuple) else p
                         for p in providers], **kw)


def main():
    z = se_zoo.ZipEnhancer()
    ro = ort.RunOptions()
    ro.add_run_config_entry('memory.enable_memory_arena_shrinkage', 'gpu:0')
    run0 = z.s.run
    z.s.run = lambda out, feed: run0(out, feed, ro)

    def whole(x):                                   # как ZipEnhancer.__call__, но одним проходом
        n, xd = len(x), x.astype(np.float64)
        if (xd ** 2).mean() ** 0.5 < 1e-9:
            return x.copy()
        s1 = 10 ** (-25 / 20) / (xd ** 2).mean() ** 0.5
        p = (xd * s1) ** 2
        s2 = 10 ** (-25 / 20) / (p[p > p.mean()].mean() ** 0.5)
        return se_zoo._fit(z._one((xd * s1 * s2).astype(np.float32))[:n] / (s1 * s2), n)

    xs = se_eval.chunks('live')
    zz = np.load(se_eval.den_path('zipenhancer', 'live'))
    a, e = zz['audio'], np.concatenate([[0], np.cumsum(zz['lens'])])
    out = [a[e[i]:e[i + 1]] for i in range(len(e) - 1)]          # остальные реплики — те же байты
    assert len(xs) == len(out)
    done, fail = 0, 0
    for i, x in enumerate(xs):
        if LO * se_eval.SR < len(x) <= HI * se_eval.SR:
            try:
                y = np.nan_to_num(np.asarray(whole(x), np.float32))
            except Exception:                                        # не поместилось — остаются окна
                fail += 1
                continue
            m = float(np.abs(y).max())
            if m > 1.0:
                y = y * (0.99 / m)                                  # как se_eval.save_den
            out[i] = np.clip(np.round(y * 32767), -32768, 32767).astype(np.int16)
            done += 1
    path = se_eval.den_path('zipenhancer-w3', 'live')
    np.savez(path + '.tmp.npz', audio=np.concatenate(out), lens=np.array([len(z) for z in out]))
    os.replace(path + '.tmp.npz', path)
    print(f'zipenhancer-w3: целиком {done} реплик {LO:.0f}–{HI:.0f} с (не поместилось {fail}), остальные — окна 2 с',
          flush=True)


if __name__ == '__main__':
    main()
