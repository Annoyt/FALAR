#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шумодав нарезки в шуме кафе (results/2026-11-07-cafe-gate.md): почему DenoiseGate там не включается и помог бы ли он.

Нарезка — близнец приложения (tools/vad_denoise_eval.segment, ступень 3, как по умолчанию с 0.32.0: порог −48 dBFS,
проверка на музыку, быстрое включение, фильтр Винера для детектора в тишине; минимумы речи — как
TranslatorService). Распознавание — parakeet int8, жадный, один поток, по исходному куску, как в приложении.

Варианты правила (--arms):
  now      — как в приложении;
  on       — шумодав нарезки включён с первого кадра и не выключается (верхняя оценка «включить в кафе»);
  noguard  — «музыка» не запрещает шумодав (порог, быстрое включение и выбор «исходный звук / фильтр Винера» для
             детектора при музыке — как сейчас);
  fix<x>   — порог музыки x вместо 0,08 (плоскостность, например fix0.03);
  stab<x>  — музыка, только если фон и тональный (плоскостность, как сейчас), и его тоны держатся: средняя доля общих
             пиков спектра двух соседних кадров без речи не ниже x (stab0.25).
  …q       — то же правило, но минимумы речи и при включённом шумодаве — как в тишине (nowq, onq, stab0.25q): разбор,
             откуда потери на улице — от минимума речи при шуме или от самого шумодава перед детектором.

    taskset -c 0 .venv/bin/python tools/cafe_gate_eval.py trace pc-cafe-pt … [--arms now,noguard]
    taskset -c 0 .venv/bin/python tools/cafe_gate_eval.py eval pc-cafe-pt … [--arms now,on,noguard] [--base now]

trace — без распознавания: по кадрам фон, средняя логарифма плоскостности (то, по чему правило решает «музыка»),
доли кадров «музыка» и «шумодав включён», сколько кусков закрыто при включённом шумодаве.
eval — WER, потерянные фразы (ни одного куска в окне), куски вне окон фраз; разница с --base — парный бутстрэп по
фразам. Кэш кусков и текстов — results/cafe_gate/ (не в git): прерванный прогон продолжается с места.
"""
import argparse
import json
import math
import os
import sys
import time

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(R, 'tools'))
sys.path.insert(0, os.path.join(R, 'bench', 'asr2'))
import vad_denoise_eval as vde  # noqa: E402
from wer2 import wer  # noqa: E402

SR, FRAME = 16000, 512
# Минимумы речи приложения (TranslatorService.MIN_SPEECH_QUIET/NOISE, Engine.VAD_MIN_SPEECH_QUIET/NOISE) и подпор
# из тишины конца куска (Slicer) — как tools/asr_confidence.APP на ветке asr-confidence.
APP = dict(vad_min=0.064, vad_min_noise=0.25, minsp=150, minsp_noise=250, carry=True)
OUT = os.path.join(R, 'results', 'cafe_gate')


def arm_opts(arm):
    if arm.endswith('q'): arm = arm[:-1]
    if arm == 'now': return {}
    if arm == 'on': return dict(force=True)
    if arm == 'noguard': return dict(veto=False)
    if arm.startswith('fix'): return dict(log_music=math.log(float(arm[3:])))
    if arm.startswith('stab'): return dict(stab=float(arm[4:]))
    raise SystemExit('нет такого варианта: ' + arm)


SHIFT = 0              # --shift: начало записи сдвинуто на столько отсчётов (проверка устойчивости, после замера)


def load(name):
    lang = name.split('-')[-1]
    x, plays, gap = vde.load_rec(name)
    plays = [p for p in plays if os.path.exists(vde.ref_file(lang, p[0]))]
    if SHIFT:
        x = x[SHIFT:]; plays = [(pn, at - SHIFT / SR, dur) for pn, at, dur in plays]
    return x, plays, gap, lang


def run_segment(x, arm, trace=None):
    flags = []
    seg_opts = dict(APP, vad_min_noise=APP['vad_min'], minsp_noise=APP['minsp']) if arm.endswith('q') else APP
    segs, stat = vde.segment(x, 'dn_sil', 'gtcrn', 0.0, -48.0, True, vde.Wiener(), on_out=flags, trace=trace,
                             gopt=arm_opts(arm), **seg_opts)
    return [tuple(int(v) for v in s) for s in segs], flags, stat


def trace_summary(tr):
    """Доли кадров: фон не ниже порога, «музыка», шумодав включён, «не ниже порога, но музыка — выключен»; средняя
    логарифма плоскостности (как плоскостность) — медиана и 10-й процентиль, когда правило уже судит."""
    room = np.array([t[0] for t in tr]); flat = np.array([t[1] for t in tr]); obs = np.array([t[2] for t in tr])
    mus = np.array([t[3] for t in tr]); on = np.array([t[4] for t in tr])
    loud = (room > -900) & (room >= -48)
    judged = obs >= vde.Gate.MIN_OBS
    return dict(share_loud=round(float(loud.mean()), 3), share_music=round(float(mus.mean()), 3),
                share_on=round(float(on.mean()), 3), share_blocked=round(float((loud & mus & ~on).mean()), 3),
                flat_med=round(float(np.exp(np.median(flat[judged]))), 4) if judged.any() else None,
                flat_p10=round(float(np.exp(np.percentile(flat[judged], 10))), 4) if judged.any() else None)


def windows(plays, gap):
    wins = []
    for k, (pn, at, dur) in enumerate(plays):
        end = at + dur + gap / 1000.0
        if k + 1 < len(plays): end = min(end, plays[k + 1][1])
        wins.append((pn, at, end))
    return wins


def per_phrase(segs, texts, plays, gap, lang):
    """Как vad_denoise_eval.score, по каждой фразе: (имя, ошибок, слов эталона, потеряна, кусков в окне)."""
    wins = windows(plays, gap)
    heard = [[] for _ in wins]
    outside = 0
    for s, t in zip(segs, texts):
        k = next((i for i, w in enumerate(wins) if w[1] <= s[2] / SR <= w[2]), None)
        if k is None: outside += 1
        else: heard[k].append(t)
    rows = []
    for (pn, _, _), hl in zip(wins, heard):
        ref = open(vde.ref_file(lang, pn), encoding='utf-8').read().strip()
        h = ' '.join(t for t in hl if t)
        e, n = wer(ref, h)
        rows.append((pn, e, n, not h, len(hl)))
    return rows, outside


def boot(base, var, n=10000, seed=1):
    """Парный бутстрэп разницы WER (вариант − база), п.п.: оценка и 95 % интервал."""
    rng = np.random.default_rng(seed)
    eb = np.array([r[1] for r in base], float); ev = np.array([r[1] for r in var], float); nw = np.array([r[2] for r in base], float)
    d = 100 * (ev.sum() - eb.sum()) / nw.sum()
    idx = rng.integers(0, len(nw), (n, len(nw)))
    ds = 100 * (ev[idx].sum(1) - eb[idx].sum(1)) / nw[idx].sum(1)
    return d, float(np.percentile(ds, 2.5)), float(np.percentile(ds, 97.5))


def background_mask(n_frames, plays, margin=0.5):
    """Кадры вне окон проигрывания (с запасом margin с) — чистый фон записи."""
    keep = np.ones(n_frames, bool)
    for _, at, dur in plays:
        a = max(0, int((at - margin) * SR) // FRAME); b = min(n_frames, int((at + dur + margin) * SR) // FRAME + 1)
        keep[a:b] = False
    return keep


def trace_cmd(a):
    os.makedirs(OUT, exist_ok=True)
    for name in a.recs:
        x, plays, gap, lang = load(name)
        bg = background_mask(len(x) // FRAME, plays)
        for arm in a.arms.split(','):
            tr = []
            segs, flags, stat = run_segment(x, arm, tr)
            room = np.array([t[0] for t in tr]); flat = np.array([t[1] for t in tr]); obs = np.array([t[2] for t in tr])
            mus = np.array([t[3] for t in tr]); on = np.array([t[4] for t in tr]); sp = np.array([t[5] for t in tr])
            have = room > -900
            judged = obs >= vde.Gate.MIN_OBS
            loud = have & (room >= -48)
            blocked = loud & mus & ~on
            # плоскостность отдельных кадров без речи — то, что копит средняя
            lf = np.array([vde.log_flatness(x[i * FRAME:(i + 1) * FRAME]) for i in np.nonzero(~sp)[0]])
            lf_bg = np.array([vde.log_flatness(x[i * FRAME:(i + 1) * FRAME]) for i in np.nonzero(bg & ~sp)[0]])
            r = dict(rec=name, arm=arm, frames=len(tr), chunks=len(segs), chunks_on=int(sum(flags)),
                     room_med=float(np.median(room[have])), room_p10=float(np.percentile(room[have], 10)),
                     room_p90=float(np.percentile(room[have], 90)),
                     share_loud=float(loud.mean()), share_music=float(mus.mean()), share_on=float(on.mean()),
                     share_blocked=float(blocked.mean()),
                     ema_flat_p10=float(np.exp(np.percentile(flat[judged], 10))),
                     ema_flat_med=float(np.exp(np.median(flat[judged]))),
                     ema_flat_p90=float(np.exp(np.percentile(flat[judged], 90))),
                     ema_flat_min=float(np.exp(flat[judged].min())),
                     frame_flat_med=float(np.exp(np.median(lf))), frame_flat_p10=float(np.exp(np.percentile(lf, 10))),
                     bg_frame_flat_med=float(np.exp(np.median(lf_bg))) if len(lf_bg) else None,
                     nonspeech_share=float((~sp).mean()))
            st_ = np.array([t[7] for t in tr if t[7] is not None], float)
            if len(st_): r.update(stab_med=float(np.median(st_[len(st_) // 10:])), stab_p10=float(np.percentile(st_[len(st_) // 10:], 10)),
                                  stab_p90=float(np.percentile(st_[len(st_) // 10:], 90)))
            # ход во времени: по секунде (31 кадр) — фон, средняя плоскостности, музыка, включён
            step = SR // FRAME
            r['per_sec'] = [[round(float(room[i]), 1), round(float(np.exp(flat[i])), 4), int(mus[i:i + step].mean() > 0.5),
                             int(on[i:i + step].mean() > 0.5), None if tr[i][7] is None else round(float(tr[i][7]), 3)]
                            for i in range(0, len(tr), step)]
            json.dump(r, open(os.path.join(OUT, f'{name}.trace-{arm}.json'), 'w', encoding='utf-8'))
            print(f'{name:16s} {arm:8s} кусков {len(segs):3d}, при шумодаве {sum(flags):3d} · фон {r["room_med"]:6.1f} '
                  f'[{r["room_p10"]:.1f}; {r["room_p90"]:.1f}] · ≥−48: {100 * r["share_loud"]:4.0f} % · музыка '
                  f'{100 * r["share_music"]:4.0f} % · включён {100 * r["share_on"]:4.0f} % · заблокирован музыкой '
                  f'{100 * r["share_blocked"]:4.0f} % · средняя плоскостности {r["ema_flat_med"]:.3f} '
                  f'[{r["ema_flat_p10"]:.3f}; {r["ema_flat_p90"]:.3f}], мин {r["ema_flat_min"]:.3f} · кадров без речи '
                  f'{100 * r["nonspeech_share"]:.0f} %, их плоскостность {r["frame_flat_med"]:.3f} (фон вне фраз '
                  f'{r["bg_frame_flat_med"] if r["bg_frame_flat_med"] is None else round(r["bg_frame_flat_med"], 3)})'
                  + (f' · постоянство тонов {r["stab_med"]:.3f} [{r["stab_p10"]:.3f}; {r["stab_p90"]:.3f}]' if 'stab_med' in r else ''),
                  flush=True)


class Asr:
    """parakeet int8, жадный, один поток (как tools/asr_confidence.recognizer); кэш по (начало, конец) куска."""
    def __init__(self):
        m = os.path.join(R, 'models', 'asr_multi')
        self.rec = vde.so.OfflineRecognizer.from_transducer(
            encoder=f'{m}/encoder.int8.onnx', decoder=f'{m}/decoder.int8.onnx', joiner=f'{m}/joiner.int8.onnx',
            tokens=f'{m}/tokens.txt', num_threads=1, model_type='nemo_transducer', decoding_method='greedy_search')

    def __call__(self, x):
        s = self.rec.create_stream()
        s.accept_waveform(SR, np.ascontiguousarray(x, np.float32))
        self.rec.decode_stream(s)
        return s.result.text.strip()


def save(path, obj):
    json.dump(obj, open(path + '.tmp', 'w', encoding='utf-8'), ensure_ascii=False)
    os.replace(path + '.tmp', path)


def reused_texts(name):
    """Тексты кусков из кэша tools/asr_confidence.py (ветка asr-confidence, results/asr_conf/<имя>.json): тот же
    parakeet int8, жадный, один поток, по тому же куску моно — {«начало:конец»: текст}. Двухканальные (st-*) — нет."""
    if not REUSE or name.startswith('st-'): return {}
    p = os.path.join(REUSE, name + '.json')
    if not os.path.exists(p): return {}
    c = json.load(open(p, encoding='utf-8'))
    return {f'{s[0]}:{s[1]}': r[0] for s, r in zip(c['segs'], c['asr'])}


REUSE = None
CHECKED = []          # сверка взятых текстов с распознаванием заново: (запись, кусок, совпал)


def eval_cmd(a):
    global REUSE, SHIFT
    REUSE, SHIFT = (None if a.shift else a.reuse), a.shift
    os.makedirs(OUT, exist_ok=True)
    asr = None
    arms = a.arms.split(',')
    rows = {arm: [] for arm in arms}
    rng = np.random.default_rng(7)
    for name in a.recs:
        x, plays, gap, lang = load(name)
        cpath = os.path.join(OUT, f'{name}@{SHIFT}.json' if SHIFT else f'{name}.json')
        cache = json.load(open(cpath, encoding='utf-8')) if os.path.exists(cpath) else dict(asr={}, arms={}, reused=[])
        ext = reused_texts(name)
        line = [f'{name + (f"@{SHIFT}" if SHIFT else ""):16s}']
        for arm in arms:
            if arm not in cache['arms']:
                t0 = time.time(); tr = []
                segs, flags, stat = run_segment(x, arm, tr)
                stat.update(trace_summary(tr))
                cache['arms'][arm] = dict(segs=segs, flags=flags, stat=stat, seg_sec=round(time.time() - t0, 1))
                save(cpath, cache)
            c = cache['arms'][arm]
            segs = [tuple(s) for s in c['segs']]
            texts = []
            for s in segs:
                k = f'{s[0]}:{s[1]}'
                if k not in cache['asr']:
                    if k in ext:
                        cache['asr'][k] = ext[k]; cache['reused'].append(k)
                    else:
                        asr = asr or Asr()
                        cache['asr'][k] = asr(x[s[0]:s[1]])
                        if len(cache['asr']) % 10 == 0: save(cpath, cache)
                texts.append(cache['asr'][k])
            save(cpath, cache)
            # сверка: три случайных взятых куска этой записи распознать заново — тексты должны совпасть
            if cache['reused'] and not cache.get('checked'):
                asr = asr or Asr()
                ks = list(rng.choice(cache['reused'], min(3, len(cache['reused'])), replace=False))
                cache['checked'] = [[k, asr(x[int(k.split(':')[0]):int(k.split(':')[1])]) == cache['asr'][k]] for k in ks]
                save(cpath, cache)
            pr, outside = per_phrase(segs, texts, plays, gap, lang)
            rows[arm].append(dict(rec=name + (f'@{SHIFT}' if SHIFT else ''), rows=pr, outside=outside, chunks=len(segs), on=sum(c['flags'])))
            e = sum(r[1] for r in pr); n = sum(r[2] for r in pr); lost = sum(r[3] for r in pr)
            hit = sum(f'{s_[0]}:{s_[1]}' in ext for s_ in segs)
            line.append(f'{arm} {100 * e / n:5.1f} % пот {lost:2d} вне {outside:2d} кус {len(segs):3d} (шд {sum(c["flags"]):3d}'
                        + (f', как в кэше {hit}' if ext else '') + ')')
        CHECKED.extend((name, k, ok) for k, ok in cache.get('checked', []))
        print(' · '.join(line), flush=True)
    if CHECKED:
        bad = [c for c in CHECKED if not c[2]]
        print(f'\nвзятые из кэша asr-confidence тексты, сверка заново: совпало {len(CHECKED) - len(bad)} из {len(CHECKED)}'
              + (f' — НЕ совпали: {bad}' if bad else ''))
    if a.base not in arms: return
    print()
    for arm in arms:
        if arm == a.base: continue
        allb, allv = [], []
        for rb, rv in zip(rows[a.base], rows[arm]):
            d, lo, hi = boot(rb['rows'], rv['rows'])
            nb = sum(r[2] for r in rb['rows'])
            lb, lv = sum(r[3] for r in rb['rows']), sum(r[3] for r in rv['rows'])
            print(f'{rb["rec"]:16s} {arm} − {a.base}: WER {d:+5.1f} п.п. [{lo:+.1f}; {hi:+.1f}] · потеряно {lv - lb:+d} · '
                  f'вне окон {rv["outside"] - rb["outside"]:+d} · слов {nb}')
            allb += rb['rows']; allv += rv['rows']
        d, lo, hi = boot(allb, allv)
        nb = sum(r[2] for r in allb)
        print(f'{"все вместе":16s} {arm} − {a.base}: WER {100 * sum(r[1] for r in allb) / nb:.2f} → '
              f'{100 * sum(r[1] for r in allv) / nb:.2f} % = {d:+.2f} п.п. [{lo:+.2f}; {hi:+.2f}] · потеряно '
              f'{sum(r[3] for r in allb)} → {sum(r[3] for r in allv)}\n')


def spec_cmd(a):
    """Спектрограмма отрезка записи (0–4 кГц) с окнами фраз — увидеть, есть ли в фоне ноты (ровные линии)."""
    import matplotlib
    matplotlib.use('Agg')
    import matplotlib.pyplot as plt
    os.makedirs(OUT, exist_ok=True)
    t0, t1 = (float(v) for v in a.span.split(':'))
    for name in a.recs:
        x, plays, gap, lang = load(name)
        seg = x[int(t0 * SR):int(t1 * SR)].astype(np.float64)
        n, hop = a.nfft, a.nfft // 4
        w = np.hanning(n)
        frames = np.array([seg[i:i + n] * w for i in range(0, len(seg) - n, hop)])
        S = 10 * np.log10(np.abs(np.fft.rfft(frames, axis=1)) ** 2 + 1e-12)
        f = np.fft.rfftfreq(n, 1 / SR); keep = f <= a.fmax
        fig, ax = plt.subplots(figsize=(14, 4.5))
        ax.imshow(S[:, keep].T, origin='lower', aspect='auto', cmap='magma',
                  extent=[t0, t0 + len(frames) * hop / SR, 0, f[keep][-1]],
                  vmin=np.percentile(S[:, keep], 20), vmax=np.percentile(S[:, keep], 99.5))
        for pn, at, dur in plays:
            if at + dur >= t0 and at <= t1:
                ax.axvspan(max(at, t0), min(at + dur, t1), ymin=0.97, ymax=1.0, color='cyan')
        ax.set_title(f'{name}: {t0:g}–{t1:g} с (голубым сверху — фразы)'); ax.set_xlabel('с'); ax.set_ylabel('Гц')
        p = os.path.join(OUT, f'{name}.spec-{t0:g}-{t1:g}-{n}-{a.fmax:g}.png')
        fig.savefig(p, dpi=80, bbox_inches='tight'); plt.close(fig)
        print(p, flush=True)


def shape_cmd(a):
    """Отчего фон «тональный» (после замера 14.11, на решение не влияет). Кадры вне окон фраз, полоса правила
    300–4000 Гц: «кадр» — плоскостность отдельных кадров (то, что копит средняя правила); «окраска» — плоскостность
    среднего спектра (наклон, резонансы динамика и комнаты, постоянные тоны); «без окраски» — плоскостность кадров,
    делённых на средний спектр (остаются гармоники голосов и ноты); «наклон» — уровень 300–600 Гц минус 2–4 кГц, дБ."""
    band = slice(10, 129)
    f = np.fft.rfftfreq(FRAME, 1 / SR)[band]
    lo, hi = (f >= 300) & (f < 600), (f >= 2000) & (f <= 4000)
    print(f'{"запись":16s} кадров  кадр  окраска  без окраски  наклон, дБ')
    for name in a.recs:
        x, plays, gap, lang = load(name)
        idx = np.nonzero(background_mask(len(x) // FRAME, plays))[0]
        fr = np.stack([x[i * FRAME:(i + 1) * FRAME] for i in idx]).astype(np.float64)
        P = (np.abs(np.fft.rfft(fr * vde.HANN, axis=1)) ** 2 + 1e-12)[:, band]
        L = P.mean(0)
        W = P / L

        def lflat(m):
            return np.mean(np.log(m), -1) - np.log(np.mean(m, -1))
        print(f'{name:16s} {len(idx):6d}  {np.exp(lflat(P).mean()):.3f}  {np.exp(lflat(L)):.3f}    '
              f'{np.exp(lflat(W).mean()):.3f}      {10 * np.log10(L[lo].mean() / L[hi].mean()):+5.1f}', flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['trace', 'eval', 'spec', 'shape'])
    ap.add_argument('recs', nargs='+')
    ap.add_argument('--arms', default='now,on,noguard')
    ap.add_argument('--base', default='now')
    ap.add_argument('--shift', type=int, default=0, help='eval: сдвинуть начало записи на столько отсчётов — проверка, '
                    'держится ли разница, когда границы кадров другие (кэш — <имя>@<сдвиг>.json)')
    ap.add_argument('--reuse', help='eval: каталог кэша tools/asr_confidence.py (results/asr_conf ветки asr-confidence) — '
                    'тексты тех же кусков не распознавать заново')
    ap.add_argument('--span', default='0:30', help='spec: отрезок записи, с (начало:конец)')
    ap.add_argument('--nfft', type=int, default=1024, help='spec: окно БПФ (шаг — четверть)')
    ap.add_argument('--fmax', type=float, default=4000, help='spec: верх по частоте, Гц')
    a = ap.parse_args()
    {'trace': trace_cmd, 'eval': eval_cmd, 'spec': spec_cmd, 'shape': shape_cmd}[a.cmd](a)


if __name__ == '__main__':
    main()
