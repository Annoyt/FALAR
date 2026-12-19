#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 16: дообученный parakeet (Colab, tools/colab/parakeet_ft.ipynb) против нынешнего — те же 21 запись комнаты
(*.chunks.npz шага 15), путь приложения: файлы int8, признаки sherpa (kaldi-native-fbank: окно Пови, мел до 7600 Гц),
жадный TDT как в sherpa-onnx (tools/parakeet_ort.py). В шаге 16б этот заместитель совпал с текстами приложения в 1344
кусках из 1493. На видеокарте (владелец 01.11: «запускай только на гпу»):
    V=~/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
    LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib PYTHONPATH=~/tools/ort-gpu-pkg \\
      ~/tools/venv-comet-gpu/bin/python tools/asr_ft_eval.py run base models/asr_multi near-pt …
    … tools/asr_ft_eval.py run ft .stand/parakeet-ft/export near-pt …
    taskset -c 0 .venv/bin/python tools/asr_ft_eval.py score ft near-pt …
Шаг 16г — та же модель, сжатая иначе (tools/asr_w8_quant.py): метки w8 (решающее плечо) и fp32 (потолок, без решения).
Критерии (results/2026-10-27-asr-confidence.md, записаны до замера), против base, интервалы 95 %:
  ft (шаг 16):  1. pt-записи вместе: WER ниже хотя бы на 1 п.п., и интервал ниже нуля;
                2. ru-записи вместе: не хуже на 1 п.п. и больше с интервалом выше нуля;
                3. ни на одной записи не хуже на 2 п.п. и больше с интервалом выше нуля.
  w8 (шаг 16г): 1. все записи вместе: WER ниже хотя бы на 0,5 п.п., и интервал ниже нуля;
                2. ни на одной записи не хуже на 1 п.п. и больше с интервалом выше нуля.
Без решения: доля ответов со знаком в конце (точка, вопрос, восклицание) — сохранились ли знаки.
"""
import re
import argparse
import json
import os
import sys
import time

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(R, 'results', 'asr_conf')
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
RULES = {'ft': 'шаг 16', 'w8': 'шаг 16г', 'fp32': None}   # None — без решения


def run(tag, model_dir, recs):
    sys.path.insert(0, os.path.join(R, 'tools'))
    import onnxruntime as ort
    import parakeet_ort as po
    if 'CUDAExecutionProvider' not in ort.get_available_providers():
        sys.exit('нет CUDAExecutionProvider — см. начало файла')
    model_dir = model_dir if os.path.isabs(model_dir) else os.path.join(MAIN, model_dir)
    pk = po.Parakeet(model_dir, providers=['CUDAExecutionProvider', 'CPUExecutionProvider'], feats='sherpa')
    for name in recs:
        path = os.path.join(OUT, f'{name}.ft16-{tag}.json')
        done = json.load(open(path, encoding='utf-8')) if os.path.exists(path) else {'model': model_dir, 'texts': [], 'sec': 0.0}
        assert done['model'] == model_dir, f'{path}: посчитан другой моделью ({done["model"]})'
        d = np.load(os.path.join(OUT, f'{name}.chunks.npz'))
        edges = np.concatenate([[0], np.cumsum(d['lens'])])
        for k in range(len(d['lens'])):
            if k < len(done['texts']):
                continue
            a = d['audio'][edges[k]:edges[k + 1]].astype(np.float32) / 32768
            t0 = time.time()
            done['texts'].append(pk.text([y for _, y, *_ in pk.greedy(pk.encode(a))]))
            done['sec'] += time.time() - t0
            if k % 20 == 19:   # можно прервать и продолжить
                json.dump(done, open(path + '.tmp', 'w', encoding='utf-8'), ensure_ascii=False); os.replace(path + '.tmp', path)
        json.dump(done, open(path + '.tmp', 'w', encoding='utf-8'), ensure_ascii=False); os.replace(path + '.tmp', path)
        print(f'{tag} {name}: кусков {len(done["texts"])}, {done["sec"]:.0f} с', flush=True)


def punct(texts):
    xs = [t.strip() for t in texts if t.strip()]
    return sum(t[-1] in '.?!…' for t in xs) / max(1, len(xs))


def score(arm, recs):
    sys.path.insert(0, os.path.join(R, 'tools'))
    import asr_confidence as ac
    import dualmic_eval as de
    rule = RULES[arm]
    tags = ('base', arm)
    worse = 2 if arm == 'ft' else 1                     # порог по отдельной записи, п.п.
    tot, harm, same16b, nall, allt = {}, [], 0, 0, {t: [] for t in tags}
    for name in recs:
        cache = json.load(open(os.path.join(OUT, name + '.json'), encoding='utf-8'))
        x, piece, plays, gap, lang = ac.load(name)
        segs = [tuple(s) for s in cache['segs']]
        texts = {t: json.load(open(os.path.join(OUT, f'{name}.ft16-{t}.json'), encoding='utf-8'))['texts'] for t in tags}
        for t in tags:
            assert len(texts[t]) == len(segs), f'{name}: {t} досчитан не до конца'
            allt[t] += texts[t]
        b16 = os.path.join(OUT, f'{name}.feat-sherpa.json')   # тот же путь в шаге 16б — сверка заместителя
        if os.path.exists(b16):
            same16b += sum(a == b for a, b in zip(json.load(open(b16, encoding='utf-8'))['texts'], texts['base']))
        nall += len(segs)
        rows = {t: de.per_phrase(segs, v, plays, gap, lang) for t, v in texts.items()}
        for t, v in rows.items():
            tot.setdefault(t, []).extend(v); tot.setdefault((lang, t), []).extend(v)
        n = sum(r[2] for r in rows['base'])
        d, lo, hi = de.boot(rows['base'], rows[arm])
        if d >= worse and lo > 0:
            harm.append(name)
        print(f'{name:20s} нынешняя {100 * sum(r[1] for r in rows["base"]) / n:5.1f} % · {arm} '
              f'{100 * sum(r[1] for r in rows[arm]) / n:5.1f} % ({d:+.1f} [{lo:+.1f}; {hi:+.1f}])', flush=True)
    print(f'нынешняя здесь и «sherpa» шага 16б: одинаковых текстов {same16b} из {nall} кусков', flush=True)
    res = {}
    for key, title in ((None, 'все записи'), ('pt', 'pt-записи'), ('ru', 'ru-записи')):
        g = lambda t: tot[t] if key is None else tot[(key, t)]   # noqa: E731
        n = sum(r[2] for r in g('base'))
        res[key] = de.boot(g('base'), g(arm))
        d, lo, hi = res[key]
        print(f'{title}: нынешняя {100 * sum(r[1] for r in g("base")) / n:.2f} % · {arm} '
              f'{100 * sum(r[1] for r in g(arm)) / n:.2f} % ({d:+.2f} [{lo:+.2f}; {hi:+.2f}])', flush=True)
    if rule == 'шаг 16':
        cs = [('pt ниже на 1 п.п., интервал ниже нуля', res['pt'][0] <= -1 and res['pt'][2] < 0),
              ('ru не хуже на 1 п.п. с интервалом выше нуля', not (res['ru'][0] >= 1 and res['ru'][1] > 0))]
    elif rule == 'шаг 16г':
        cs = [('все записи ниже на 0,5 п.п., интервал ниже нуля', res[None][0] <= -0.5 and res[None][2] < 0)]
    else:
        cs = []
    if rule:
        cs.append((f'ни одна запись не хуже на {worse} п.п. с интервалом выше нуля', not harm))
        for k, (what, ok) in enumerate(cs, 1):
            print(f'критерий {k} ({what}): {"да" if ok else "НЕТ"}' + ('' if ok or 'запись' not in what else ' — ' + ', '.join(harm)),
                  flush=True)
        print(f'итог ({rule}): {"ПРОШЁЛ" if all(ok for _, ok in cs) else "не прошёл"}', flush=True)
    print(f'знак в конце ответа: нынешняя {100 * punct(allt["base"]):.1f} % · {arm} {100 * punct(allt[arm]):.1f} %',
          flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['run', 'score'])
    ap.add_argument('args', nargs='+')
    a = ap.parse_args()
    if a.cmd == 'run':
        assert re.fullmatch(r'[a-z0-9]+', a.args[0]), 'метка — латиница и цифры'
        run(a.args[0], a.args[1], a.args[2:])
    else:
        assert a.args[0] in RULES, f'сравнение — с одной из меток {", ".join(RULES)}'
        score(a.args[0], a.args[1:])


if __name__ == '__main__':
    main()
