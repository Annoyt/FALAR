#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Правило «музыка» на живых записях (results/2026-11-07-cafe-gate.md, «Живые записи»). Наружу — только числа.

Данные — копии с телефонов владельца в private/ (не в git, только на этом ПК): реплики собеседника (chats/*.json), их
звук (audio/*.ogg — кусок, который нарезка отдала распознавателю, Opus 24 кбит/с) и журнал событий приложения (at.tsv).
Тексты реплик не читаются. Сплошной записи разговора нет, только куски, поэтому нарезку не повторить. Меряется фон вокруг
реплик: кадры куска, где silero речи не слышит (подпор до речи, паузы, хвост).

    .venv/bin/python -I tools/cafe_gate_live.py clips <копия телефона> [--log <at.tsv>] [--out <папка в private>]
        По куску: кадров без речи, средняя логарифма их плоскостности, постоянство тонов (пары соседних кадров без
        речи), уровень фона. Средние — скользящие через куски по порядку времени, как у DenoiseGate (первые сто — простая
        средняя, дальше шаг 0,01; перерыв больше 15 минут — заново). «Музыка» по нынешнему правилу — средняя плоскостности
        ниже 0,08; по stab0.25 — ещё и постоянство тонов не ниже 0,25. С журналом — что было у приложения на самом деле
        в момент куска: шумодав включён, выключен или держится «музыкой» (последнее событие vaddn_gate в том же сеансе:
        on; off; music или off_music).
    .venv/bin/python -I tools/cafe_gate_live.py opus <запись> …
        Поправка на сжатие: те же меры по кадрам вне окон фраз записи до и после Opus 24 кбит/с (ffmpeg libopus,
        сложность 10, как Clips.ZIP_BITRATE / ZIP_COMPLEXITY).
"""
import argparse
import bisect
import collections
import datetime
import json
import math
import os
import subprocess
import sys

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(R, 'tools'))
import vad_denoise_eval as vde  # noqa: E402

SR, FRAME = 16000, 512
LOG_MUSIC, STAB, MIN_OBS, ALPHA = math.log(0.08), 0.25, 8, 0.01
GAP_MS = 15 * 60 * 1000          # перерыв между кусками, после которого средние копятся заново (другое место и время)
SESSION_MS = 5 * 60 * 1000       # журнал: тишина в журнале дольше — новый сеанс слушания, шумодав сброшен
LOUD = -48.0


def decode(path):
    r = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-f', 's16le', '-ac', '1', '-ar', str(SR), 'pipe:1'],
                       capture_output=True)
    if r.returncode != 0:
        return None
    return np.frombuffer(r.stdout, '<i2').astype(np.float32) / 32768


def frames_stats(x):
    """Кадры без речи: (логарифм плоскостности, тоны, уровень dBFS) по порядку; None на месте кадров речи."""
    vad = vde.Vads(0.064)
    out = []
    for i in range(len(x) // FRAME):
        win = x[i * FRAME:(i + 1) * FRAME]
        vad.accept_waveform(np.ascontiguousarray(win))
        sp = vad.is_speech_detected()
        while not vad.empty(): vad.pop()
        e = float(np.mean(win.astype(np.float64) ** 2))
        if sp or e < 1e-10:
            out.append(None)
        else:
            out.append((vde.log_flatness(win), vde.tone_peaks(win), 10 * math.log10(e)))
    return out


def clip_row(fr):
    lf = [f[0] for f in fr if f is not None]
    pairs = [len(a[1] & b[1]) / len(a[1] | b[1]) for a, b in zip(fr, fr[1:])
             if a is not None and b is not None and (a[1] or b[1])]
    lv = [f[2] for f in fr if f is not None]
    return dict(frames=len(fr), bg=len(lf), lf=float(np.mean(lf)) if lf else None,
                stab=float(np.mean(pairs)) if pairs else None, pairs=len(pairs),
                level=float(np.median(lv)) if lv else None)


class Ema:
    """Средняя как у DenoiseGate: первые сто — простая, дальше скользящая с шагом ALPHA."""
    def __init__(self):
        self.v, self.n = 0.0, 0

    def add(self, x):
        self.v += max(ALPHA, 1.0 / (self.n + 1)) * (x - self.v)
        self.n += 1


def turns(copy):
    out = []
    for f in sorted(os.listdir(os.path.join(copy, 'chats'))):
        j = json.load(open(os.path.join(copy, 'chats', f), encoding='utf-8'))
        for t in j.get('turns', []):
            a = t.get('audio')
            if not a or 'at' not in t or t.get('stand') or not str(t.get('dir', '')).startswith('pt'):
                continue
            base = os.path.splitext(a)[0]
            for ext in ('ogg', 'wav', 'm4a'):
                p = os.path.join(copy, 'audio', base + '.' + ext)
                if os.path.isfile(p):
                    out.append((int(t['at']), p)); break
    return sorted(out)


def gate_log(path):
    """Журнал: время событий vaddn_gate и строк кусков нарезки → функция «состояние шумодава в момент t»."""
    ev, seg = [], []
    kinds = ('asr', 'silence', 'skip_lang', 'skip_short', 'skip_voice', 'skip_novoice', 'skip_read')
    for line in open(path, encoding='utf-8', errors='replace'):
        p = line.rstrip('\n').split('\t')
        if len(p) < 2 or not p[0].isdigit():
            continue
        t = int(p[0])
        if p[1] == 'vaddn_gate' and len(p) >= 3:
            ev.append((t, p[2]))
        elif p[1] in kinds:
            seg.append(t)
    ev.sort(); seg.sort()
    ts = [e[0] for e in ev]
    allt = sorted(ts + seg)
    starts, cur = [], None                 # начало сеанса для каждой строки: после разрыва журнала дольше SESSION_MS
    for i, v in enumerate(allt):
        if i == 0 or v - allt[i - 1] > SESSION_MS: cur = v
        starts.append(cur)

    def state(t):
        k = bisect.bisect_right(allt, t) - 1
        if k < 0 or t - allt[k] > SESSION_MS:
            return 'нет журнала'
        start = starts[k]
        j = bisect.bisect_right(ts, t) - 1
        if j < 0 or ts[j] < start:
            return 'выключен'
        s = ev[j][1]
        return {'on': 'включён', 'off': 'выключен', 'music': 'музыка', 'off_music': 'музыка'}.get(s, s)
    return state, (min(allt) if allt else None, max(allt) if allt else None)


def clips_cmd(a):
    rows = []
    out = a.out
    cache = os.path.join(out, 'clips.jsonl') if out else None
    done = {}
    if cache and os.path.exists(cache):
        for line in open(cache, encoding='utf-8'):
            r = json.loads(line); done[r['file']] = r
    if out:
        os.makedirs(out, mode=0o700, exist_ok=True)
    tl = turns(a.copy)
    print(f'реплик собеседника со звуком (без стенда): {len(tl)}', file=sys.stderr, flush=True)
    fh = open(cache, 'a', encoding='utf-8') if cache else None
    for k, (t, p) in enumerate(tl):
        name = os.path.basename(p)
        r = done.get(name)
        if r is None:
            x = decode(p)
            fr = frames_stats(x) if x is not None and len(x) >= FRAME else []
            r = dict(file=name, at=t, **clip_row(fr))
            # кадры без речи по порядку — для скользящих средних через куски (только числа)
            r['seq'] = [None if f is None else [round(f[0], 5), sorted(f[1])] for f in fr]
            if fh: fh.write(json.dumps(r) + '\n'); fh.flush()
        rows.append(r)
        if (k + 1) % 200 == 0:
            print(f'  {k + 1}/{len(tl)}', file=sys.stderr, flush=True)
    if fh: fh.close()
    state = None
    if a.log:
        state, span = gate_log(a.log)
        print('журнал: с %s по %s' % tuple(datetime.datetime.fromtimestamp(v / 1000).strftime('%m-%d %H:%M') for v in span),
              file=sys.stderr)
    # скользящие средние через куски по порядку времени
    flat, stab, last = Ema(), Ema(), None
    for r in rows:
        if last is not None and r['at'] - last > GAP_MS:
            flat, stab = Ema(), Ema()
        last = r['at']
        prev = None
        for f in r['seq']:
            if f is None:
                prev = None; continue
            flat.add(f[0])
            pk = frozenset(f[1])
            if prev is not None and (pk or prev):
                stab.add(len(pk & prev) / len(pk | prev))
            prev = pk
        r['now'] = flat.n >= MIN_OBS and flat.v < LOG_MUSIC
        r['stab25'] = r['now'] and stab.n >= MIN_OBS and stab.v >= STAB
        r['ema_flat'], r['ema_stab'] = math.exp(flat.v) if flat.n else None, stab.v if stab.n else None
        r['loud'] = r['level'] is not None and r['level'] >= LOUD
        r['live'] = state(r['at']) if state else None
    # итог по дням
    by = collections.OrderedDict()
    for r in rows:
        d = datetime.datetime.fromtimestamp(r['at'] / 1000).strftime('%m-%d')
        by.setdefault(d, []).append(r)
    print('день   кусков  с фоном≥8 кадров  громче −48  «музыка» now  stab0.25  плоскостность куска: медиана  '
          'постоянство тонов: медиана [90 %]')
    for d, rs in by.items():
        ok = [r for r in rs if r['bg'] >= MIN_OBS]
        loud = [r for r in ok if r['loud']]
        lf = [math.exp(r['lf']) for r in ok if r['lf'] is not None]
        st = [r['stab'] for r in ok if r['stab'] is not None]
        print(f'{d}  {len(rs):5d}  {len(ok):5d}  {len(loud):5d}  {sum(r["now"] for r in loud):5d}  '
              f'{sum(r["stab25"] for r in loud):5d}  {np.median(lf) if lf else float("nan"):.3f}  '
              f'{np.median(st) if st else float("nan"):.3f} [{np.percentile(st, 90) if st else float("nan"):.3f}]')
    allok = [r for r in rows if r['bg'] >= MIN_OBS]
    loud = [r for r in allok if r['loud']]
    print(f'всего: кусков {len(rows)}, с фоном {len(allok)}, громче −48 {len(loud)}: «музыка» now {sum(r["now"] for r in loud)}, '
          f'stab0.25 {sum(r["stab25"] for r in loud)}')
    st = [r['stab'] for r in loud if r['now'] and r['stab'] is not None]
    if st:
        print('постоянство тонов в кусках, где now — «музыка»: медиана %.3f, 90 %% %.3f, наибольшее %.3f; из них ≥0,25 — %d из %d'
              % (np.median(st), np.percentile(st, 90), max(st), sum(v >= STAB for v in st), len(st)))
    if state:
        print('\nсверка с журналом (куски, что попали в журнал): что было у приложения × что говорит разбор куска')
        tab = collections.Counter((r['live'], 'музыка' if r['now'] else 'не музыка') for r in allok if r['live'])
        for live in ('включён', 'выключен', 'музыка', 'нет журнала'):
            m, n = tab[(live, 'музыка')], tab[(live, 'не музыка')]
            if m + n:
                print(f'  приложение: {live:12s} кусков {m + n:5d}: разбор now «музыка» {m:5d}, нет {n:5d}')
        print('  по дням (после сверки, на решение не влияет): включён — разбор «музыка»/всего · выключен · музыка')
        for d, rs in by.items():
            cells = []
            for live in ('включён', 'выключен', 'музыка'):
                g = [r for r in rs if r['bg'] >= MIN_OBS and r['live'] == live]
                cells.append(f'{sum(r["now"] for r in g)}/{len(g)}')
            if any(not c.endswith('/0') for c in cells):
                print(f'    {d}: ' + ' · '.join(cells))
        blocked = [r for r in allok if r['live'] == 'музыка']
        if blocked:
            print(f'  куски, где приложение держало шумодав «музыкой»: {len(blocked)}; stab0.25 тоже «музыка» — '
                  f'{sum(r["stab25"] for r in blocked)}, отпустила бы — {sum(not r["stab25"] for r in blocked)}')
            st = [r['stab'] for r in blocked if r['stab'] is not None]
            if st:
                print('  их постоянство тонов: медиана %.3f, 90 %% %.3f, наибольшее %.3f' % (np.median(st), np.percentile(st, 90), max(st)))


def opus_cmd(a):
    import tempfile
    import cafe_gate_eval as cge
    print(f'{"запись":16s} плоскостность кадров фона: до → после   постоянство тонов: до → после')
    for name in a.recs:
        x, plays, gap, lang = cge.load(name)
        bg = cge.background_mask(len(x) // FRAME, plays)
        with tempfile.TemporaryDirectory() as td:
            w = os.path.join(td, 'x.wav'); o = os.path.join(td, 'x.ogg')
            import wave
            with wave.open(w, 'wb') as f:
                f.setnchannels(1); f.setsampwidth(2); f.setframerate(SR)
                f.writeframes(np.round(np.clip(x, -1, 32767 / 32768) * 32768).astype('<i2').tobytes())
            subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', w, '-c:a', 'libopus', '-b:a', '24k',
                            '-compression_level', '10', o], check=True)
            y = decode(o)
        n = min(len(x), len(y)) // FRAME
        res = []
        for z in (x, y):
            lf, pr, prev = [], [], None
            for i in range(n):
                if not bg[i]:
                    prev = None; continue
                win = z[i * FRAME:(i + 1) * FRAME]
                lf.append(vde.log_flatness(win))
                pk = vde.tone_peaks(win)
                if prev is not None and (pk or prev): pr.append(len(pk & prev) / len(pk | prev))
                prev = pk
            res.append((math.exp(np.mean(lf)), np.mean(pr)))
        print(f'{name:16s} {res[0][0]:.3f} → {res[1][0]:.3f}   {res[0][1]:.3f} → {res[1][1]:.3f}', flush=True)


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest='cmd', required=True)
    c = sub.add_parser('clips'); c.add_argument('copy'); c.add_argument('--log'); c.add_argument('--out')
    o = sub.add_parser('opus'); o.add_argument('recs', nargs='+')
    a = ap.parse_args()
    {'clips': clips_cmd, 'opus': opus_cmd}[a.cmd](a)


if __name__ == '__main__':
    main()
