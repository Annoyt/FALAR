#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 20, попутно (results/2026-10-27-asr-confidence.md): можно ли отделить фон от участников разговора по уровню,
без отпечатка голоса. Вопрос владельца 14.11: дальний говорящий вряд ли громче ближнего — «+15 дБ — один, +7 — другой».

Данные — живые разговоры шага 20 (private/work/se: live.npz, live.json, тексты raw.live.fp32), в вывод — только числа.

    ceiling   потолок: WER без фона, если идеально убрать фон по эталону — блоки только с фоном и слова фона внутри
    turns     уровень реплик фона против переднего плана (AUC) и правило «выбросить тихие реплики»
"""
import collections
import json
import os
import sys

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
PRIV = os.path.join(MAIN, 'private', 'work', 'se')
sys.path.insert(0, os.path.join(R, 'tools'))
import live_ref_compare as lrc  # noqa: E402


def load():
    meta = json.load(open(os.path.join(PRIV, 'live.json'), encoding='utf-8'))
    T = json.load(open(os.path.join(PRIV, 'asr', 'raw.live.fp32.json'), encoding='utf-8'))['texts']
    return meta, T, {t['n']: i for i, t in enumerate(meta['turns'])}


def ceiling():
    meta, T, pos = load()
    E, N, bg_blocks, bg_words, mixed, inner = collections.Counter(), 0, 0, 0, 0, 0
    for b in meta['blocks']:
        h = lrc.norm(' '.join(T[pos[n]] for n in b['turns']))
        ref, tag = [], []
        for t, lg in b['units']:
            w = lrc.norm(t)
            ref += w; tag += [lg] * len(w)
        nobg = [w for w, g in zip(ref, tag) if g != 'фон']
        N += len(nobg)
        e0 = lrc.edits(nobg, h)[0] if nobg else len(h)
        if not nobg:
            bg_blocks += 1; bg_words += len(h)
        eB = e0
        if nobg:
            drop = {j for i, j in lrc.align(ref, h)[1] if i is not None and j is not None and tag[i] == 'фон'}
            mixed += bool(drop); inner += len(drop)
            eB = lrc.edits(nobg, [w for j, w in enumerate(h) if j not in drop])[0]
        E['сырой'] += e0
        E['убраны блоки только с фоном'] += e0 if nobg else 0
        E['убраны слова фона внутри блоков'] += eB
        E['то и другое'] += eB if nobg else 0
    print(f'блоков {len(meta["blocks"])}, слов эталона без фона {N}; блоков только с фоном {bg_blocks} ({bg_words} слов '
          f'приложения); блоков с фоном внутри {mixed} ({inner} слов приложения на фоне)')
    for k, v in E.items():
        print(f'  {k}: WER без фона {100 * v / N:.2f} % ({100 * (v - E["сырой"]) / N:+.2f} п.п.)')


def turns():
    meta, T, pos = load()
    z = np.load(os.path.join(PRIV, 'live.npz'))
    a, e = z['audio'], np.concatenate([[0], np.cumsum(z['lens'])])
    p90, p10 = [], []
    for i in range(len(e) - 1):
        x = a[e[i]:e[i + 1]].astype(np.float64) / 32768
        fr = x[:len(x) // 320 * 320].reshape(-1, 320)                        # окна 20 мс, как «чёткость» шага 18
        db = 20 * np.log10(np.sqrt((fr ** 2).mean(1)) + 1e-9) if len(fr) else np.array([-120.0])
        p90.append(np.percentile(db, 90)); p10.append(np.percentile(db, 10))
    p90, p10 = np.array(p90), np.array(p10)
    chat = [(t['set'], t['k'], t['chat']) for t in meta['turns']]
    by = collections.defaultdict(list)
    for i, c in enumerate(chat):
        by[c].append(p90[i])
    rel = np.array([p90[i] - np.median(by[c]) for i, c in enumerate(chat)])
    bg, fg = [], []
    for b in meta['blocks']:
        ii = [pos[n] for n in b['turns']]
        (fg if any(lg != 'фон' and lrc.norm(t) for t, lg in b['units']) else bg).append(ii)
    print('блоки только с фоном против остальных (по реплике блока с наибольшим значением); AUC — доля пар, где у фона '
          'значение ниже:')
    for name, f in (('чёткость p90 − p10', p90 - p10), ('уровень речи p90, дБFS', p90),
                    ('уровень относительно медианы разговора', rel)):
        fb = np.array([max(f[i] for i in ii) for ii in bg]); ff = np.array([max(f[i] for i in ii) for ii in fg])
        auc = (fb[:, None] < ff[None, :]).mean() + 0.5 * (fb[:, None] == ff[None, :]).mean()
        print(f'  {name}: AUC {auc:.3f}; медиана: фон {np.median(fb):+.1f}, передний план {np.median(ff):+.1f}')

    def score(keep):
        E = N = leak = 0
        for b in meta['blocks']:
            h = lrc.norm(' '.join(T[pos[n]] for n in b['turns'] if keep[pos[n]]))
            nobg = lrc.norm(' '.join(t for t, lg in b['units'] if lg != 'фон'))
            E += lrc.edits(nobg, h)[0] if nobg else len(h); N += len(nobg)
            leak += 0 if nobg else len(h)
        return 100 * E / N, leak
    w0, l0 = score(np.ones(len(p90), bool))
    print(f'правило «выбросить тихие реплики»: сырой — WER без фона {w0:.2f} %, лишних слов на чистом фоне {l0}')
    for name, f, ths in (('чёткость', p90 - p10, (8, 10, 12, 15)), ('относительно разговора', rel, (-6, -9, -12))):
        for th in ths:
            keep = f >= th
            w, lk = score(keep)
            print(f'  {name} < {th} дБ: выброшено {100 * (1 - keep.mean()):.1f} % реплик · WER без фона {w:.2f} % '
                  f'({w - w0:+.2f}) · лишних слов на фоне {lk}')


if __name__ == '__main__':
    {'ceiling': ceiling, 'turns': turns}[sys.argv[1]]()
