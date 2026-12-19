#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Живые реплики, где шумодав нарезки держала «музыка»: нарезать заново как было и с шумодавом, распознать и сравнить с
эталоном Gemini (results/2026-11-07-cafe-gate.md, «Живые записи: нарезка заново»). Данные — копии с телефона в private/
(не в git, только на этом ПК); тексты пишутся только в папку --out внутри private/, наружу — только числа.

    .venv/bin/python -I tools/cafe_gate_reslice.py select <части long25> <копия телефона> <at.tsv> --out <папка>
        Реплики из частей шага 18 (results/2026-10-27-asr-confidence.md): блок эталона из одной реплики, в счёте шага 18
        (вид пустой), есть звук; что было у шумодава в момент реплики — по журналу (tools/cafe_gate_live.gate_log).
        Пишет <папка>/turns.json; печатает, сколько реплик при каждом состоянии шумодава.
    tools/cafe_gate.sh <метка> tools/cafe_gate_reslice.py run <папка> [--arms raw,on]
        Нарезка куска реплики — близнец приложения (tools/vad_denoise_eval.segment):
          raw — как вживую при «музыке»: детектор слышит исходный звук, минимумы речи — как в тишине (0,064 с и 150 мс);
          on  — шумодав нарезки включён с первого кадра (GTCRN перед детектором, минимумы — как при шуме: 0,25 с и 250 мс).
        Распознавание — parakeet int8, жадный, по исходному куску (tools/cafe_gate_eval.Asr). Кэш — <папка>/asr.json.
    .venv/bin/python -I tools/cafe_gate_reslice.py score <папка> [--arms raw,on] [--base raw]
        WER против переднего плана эталона (единицы, не помеченные «фон» и «наложение») и против всего эталона, парный
        бутстрэп по репликам; потерянные реплики; «каша» и «чисто» по живому тексту приложения (расхождение с эталоном
        ≥50 % и <30 %, как в шаге 18); сверка нарезки raw с живым текстом.
    .venv/bin/python -I tools/cafe_gate_reslice.py diag <папка> [--arms raw,on,whole]
        После замера: расхождение вариантов с живым текстом по видам реплик и по числу кусков. Вариант whole (run --arms
        whole) — клип целиком одним куском: так видно, сколько расхождения даёт распознавание на ПК после Opus без нарезки.
"""
import argparse
import glob
import json
import os
import re
import sys
import unicodedata

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(R, 'tools'))
sys.path.insert(0, os.path.join(R, 'bench', 'asr2'))
import vad_denoise_eval as vde  # noqa: E402
import cafe_gate_eval as cge  # noqa: E402
import cafe_gate_live as live  # noqa: E402

SR = 16000
SIDE = ('фон', 'наложение')


def norm(s):
    """Как tools/live_ref_compare.norm (шаг 18): строчные, ё → е, знаки — пробел."""
    s = unicodedata.normalize('NFC', (s or '').lower()).replace('ё', 'е')
    return re.sub(r'[^\w\s]', ' ', s).split()


def edits(r, h):
    n, m = len(r), len(h)
    d = list(range(m + 1))
    for i in range(1, n + 1):
        prev, d[0] = d[0], i
        for j in range(1, m + 1):
            cur = min(d[j] + 1, d[j - 1] + 1, prev + (r[i - 1] != h[j - 1]))
            prev, d[j] = d[j], cur
    return d[m]


def save(path, obj):
    json.dump(obj, open(path + '.tmp', 'w', encoding='utf-8'), ensure_ascii=False)
    os.replace(path + '.tmp', path)


def select_cmd(a):
    clips = {at: p for at, p in live.turns(a.copy)}
    state, _ = live.gate_log(a.log)
    out, count = [], {}
    for f in sorted(glob.glob(os.path.join(a.parts, 'redmi-*-часть*.tsv'))):
        if f.endswith('.compare.tsv') or f.endswith('.whisper.tsv'):
            continue
        k = int(re.search(r'часть(\d+)\.tsv$', f).group(1))
        rows = {}
        with open(f, encoding='utf-8') as fh:
            hdr = fh.readline().rstrip('\n').split('\t')
            for line in fh:
                p = dict(zip(hdr, line.rstrip('\n').split('\t')))
                rows[int(p['n'])] = p
        bj = f[:-4] + '.blocks.json'
        if not os.path.exists(bj):
            continue
        for b in json.load(open(bj, encoding='utf-8')):
            if b['kind'] or len(b['turns']) != 1:
                continue
            row = rows.get(int(b['turns'][0]))
            if row is None:
                continue
            at = int(row['at'])
            st = state(at)
            clip = clips.get(at)
            count.setdefault(st, [0, 0])
            count[st][0] += 1
            if clip is None:
                continue
            count[st][1] += 1
            if st != 'музыка':
                continue
            out.append(dict(part=k, n=int(b['turns'][0]), at=at, clip=clip, app=row.get('распознало_приложение', ''),
                            ref=' '.join(u[0] for u in b['units']),
                            ref_fg=' '.join(u[0] for u in b['units'] if u[1] not in SIDE)))
    os.makedirs(a.out, mode=0o700, exist_ok=True)
    save(os.path.join(a.out, 'turns.json'), out)
    for st, (n, c) in sorted(count.items(), key=lambda kv: -kv[1][0]):
        print(f'шумодав по журналу: {st:12s} реплик в счёте шага 18: {n:5d}, со звуком: {c:5d}')
    print(f'взято (шумодав держала «музыка», со звуком): {len(out)}; слов эталона: всего '
          f'{sum(len(norm(t["ref"])) for t in out)}, передний план {sum(len(norm(t["ref_fg"])) for t in out)}; '
          f'реплик без переднего плана: {sum(not norm(t["ref_fg"]) for t in out)}')


PAD = int(1.5 * SR)   # цифровая тишина после куска: хвост куска ~0,3 с, а кусок закрывается после 0,6 с тишины


def slice_arm(x, arm):
    xp = np.concatenate([x, np.zeros(PAD, np.float32)])
    if arm == 'raw':
        segs, _ = vde.segment(xp, 'raw', 'gtcrn', 0.0, None, False, None, minsp=cge.APP['minsp'],
                              vad_min=cge.APP['vad_min'], carry=cge.APP['carry'])
    elif arm == 'on':
        segs, _, _ = cge.run_segment(xp, 'on')
    elif arm == 'whole':   # после замера (diag): клип целиком одним куском, как его распознало приложение
        return [(0, len(x))]
    else:
        raise SystemExit('нет такого варианта: ' + arm)
    return [(int(s[0]), min(int(s[1]), len(x))) for s in segs if int(s[0]) < len(x)]


def run_cmd(a):
    turns = json.load(open(os.path.join(a.dir, 'turns.json'), encoding='utf-8'))
    arms = a.arms.split(',')
    cpath = os.path.join(a.dir, 'asr.json')
    cache = json.load(open(cpath, encoding='utf-8')) if os.path.exists(cpath) else {}
    segs = {arm: (json.load(open(os.path.join(a.dir, f'segs-{arm}.json'), encoding='utf-8'))
                  if os.path.exists(os.path.join(a.dir, f'segs-{arm}.json')) else {}) for arm in arms}
    asr = None
    for k, t in enumerate(turns):
        key = str(t['at'])
        x = None
        for arm in arms:
            if key not in segs[arm]:
                if x is None:
                    x = live.decode(t['clip'])
                segs[arm][key] = slice_arm(x, arm) if x is not None and len(x) >= 512 else []
            for s, e in segs[arm][key]:
                ck = f'{key}:{s}:{e}'
                if ck in cache:
                    continue
                if x is None:
                    x = live.decode(t['clip'])
                if asr is None:
                    asr = cge.Asr()
                cache[ck] = asr(x[s:e])
        if (k + 1) % 25 == 0 or k + 1 == len(turns):
            save(cpath, cache)
            for arm in arms:
                save(os.path.join(a.dir, f'segs-{arm}.json'), segs[arm])
            print(f'{k + 1}/{len(turns)}', flush=True)


def load(d, arms):
    """Реплики, куски каждого варианта и текст варианта на реплику (распознанные куски подряд)."""
    turns = json.load(open(os.path.join(d, 'turns.json'), encoding='utf-8'))
    cache = json.load(open(os.path.join(d, 'asr.json'), encoding='utf-8'))
    segs = {arm: json.load(open(os.path.join(d, f'segs-{arm}.json'), encoding='utf-8')) for arm in arms}
    hyp = {arm: {} for arm in arms}
    for arm in arms:
        for t in turns:
            key = str(t['at'])
            hyp[arm][key] = ' '.join(x for x in (cache.get(f'{key}:{s}:{e}', '') for s, e in segs[arm].get(key, [])) if x)
    # живой текст приложения против всего эталона — «каша» (≥50 %) и «чисто» (<30 %), как в шаге 18
    kind = {}
    for t in turns:
        r, h = norm(t['ref']), norm(t['app'])
        w = edits(r, h) / len(r) if r else (1.0 if h else 0.0)
        kind[str(t['at'])] = 'каша' if w >= 0.5 else 'чисто' if w < 0.3 else 'между'
    return turns, segs, hyp, kind


def diag_cmd(a):
    """После замера: откуда расхождение нарезки с живым текстом приложения. По видам реплик, по числу кусков; вариант
    whole (клип целиком одним куском) отделяет распознавание на ПК после Opus от нарезки."""
    arms = a.arms.split(',')
    turns, segs, hyp, kind = load(a.dir, arms)

    def div(sel, arm):
        e = sum(edits(norm(t['app']), norm(hyp[arm][str(t['at'])])) for t in sel)
        n = sum(len(norm(t['app'])) for t in sel)
        same = sum(norm(t['app']) == norm(hyp[arm][str(t['at'])]) for t in sel)
        return f'{100 * e / max(1, n):5.1f} % ({e}/{n}), дословно {same} из {len(sel)}'

    for arm in arms:
        print(f'== {arm} против живого текста приложения')
        print('  все реплики:', div(turns, arm))
        for k in ('чисто', 'между', 'каша'):
            print(f'  «{k}»:', div([t for t in turns if kind[str(t["at"])] == k], arm))
        for lab, f in (('0 кусков', lambda c: c == 0), ('1 кусок', lambda c: c == 1), ('2 и больше', lambda c: c >= 2)):
            sel = [t for t in turns if f(len(segs[arm].get(str(t['at']), [])))]
            if sel:
                print(f'  {lab}:', div(sel, arm))
    for field, fname in (('ref_fg', 'передний план'), ('ref', 'весь эталон')):
        e = sum(edits(norm(t[field]), norm(t['app'])) for t in turns)
        n = sum(len(norm(t[field])) for t in turns)
        print(f'живой текст приложения против эталона, {fname}: WER {100 * e / max(1, n):.2f} % ({e}/{n})')


def score_cmd(a):
    arms = a.arms.split(',')
    turns, segs, hyp, kind = load(a.dir, arms)
    n_turns = len(turns)
    print(f'реплик {n_turns}: «каша» {sum(v == "каша" for v in kind.values())}, «чисто» '
          f'{sum(v == "чисто" for v in kind.values())}, между {sum(v == "между" for v in kind.values())}')

    def rows(arm, field, only=None):
        out = []
        for t in turns:
            key = str(t['at'])
            if only and kind[key] != only:
                continue
            r, h = norm(t[field]), norm(hyp[arm][key])
            out.append((key, edits(r, h), len(r), bool(r) and not h, len(h)))
        return out

    for label, only in (('все', None), ('«каша»', 'каша'), ('«чисто»', 'чисто')):
        print(f'\n== {label}')
        for field, fname in (('ref_fg', 'передний план'), ('ref', 'весь эталон')):
            base = rows(a.base, field, only)
            for arm in arms:
                rs = rows(arm, field, only)
                e, n = sum(r[1] for r in rs), sum(r[2] for r in rs)
                lost = sum(r[3] for r in rs)
                empty = sum(1 for r in rs if r[4] == 0)
                line = (f'  {fname:13s} {arm:4s}: WER {100 * e / max(1, n):6.2f} % ({e}/{n}) · потеряно {lost} · '
                        f'пусто {empty} · слов распознано {sum(r[4] for r in rs)}')
                if arm != a.base and rs:
                    d, lo, hi = cge.boot(base, rs)
                    line += f' · {arm} − {a.base}: {d:+.2f} [{lo:+.2f}; {hi:+.2f}]'
                print(line)
    # реплики без переднего плана в эталоне — лучше, если не распознано ничего
    bgonly = [t for t in turns if not norm(t['ref_fg'])]
    if bgonly:
        print('\nреплики без переднего плана в эталоне: %d; ничего не распознано — %s' % (len(bgonly), ', '.join(
            f'{arm} {sum(not norm(hyp[arm][str(t["at"])]) for t in bgonly)}' for arm in arms)))
    # сверка: нарезка raw повторяет живую?
    if 'raw' in arms:
        e = sum(edits(norm(t['app']), norm(hyp['raw'][str(t['at'])])) for t in turns)
        n = sum(len(norm(t['app'])) for t in turns)
        same = sum(norm(t['app']) == norm(hyp['raw'][str(t['at'])]) for t in turns)
        print(f'\nсверка: raw против живого текста приложения — расхождение {100 * e / max(1, n):.1f} % ({e}/{n}), '
              f'совпали дословно {same} из {n_turns}')
    for arm in arms:
        ch = [len(segs[arm].get(str(t['at']), [])) for t in turns]
        print(f'кусков на реплику, {arm}: 0 — {ch.count(0)}, 1 — {ch.count(1)}, 2 и больше — {sum(c >= 2 for c in ch)}')


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest='cmd', required=True)
    s = sub.add_parser('select'); s.add_argument('parts'); s.add_argument('copy'); s.add_argument('log'); s.add_argument('--out', required=True)
    r = sub.add_parser('run'); r.add_argument('dir'); r.add_argument('--arms', default='raw,on')
    c = sub.add_parser('score'); c.add_argument('dir'); c.add_argument('--arms', default='raw,on'); c.add_argument('--base', default='raw')
    g = sub.add_parser('diag'); g.add_argument('dir'); g.add_argument('--arms', default='raw,on')
    a = ap.parse_args()
    {'select': select_cmd, 'run': run_cmd, 'score': score_cmd, 'diag': diag_cmd}[a.cmd](a)


if __name__ == '__main__':
    main()
