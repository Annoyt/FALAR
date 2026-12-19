#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 16е: бесплатные облачные модели со звуком (OpenRouter) как эталон распознавания — на открытых записях комнаты
(фразы Tatoeba), против parakeet приложения (тексты шага 16). Только открытые данные; личные реплики сюда не идут.

    cut                      окна фраз (первые 8 каждой записи без кафе и улицы) → .stand/cloud-asr/<запись>/<k>.wav
    run МОДЕЛЬ               распознать окна моделью OpenRouter (ключ — ~/.config/falar/openrouter.env, не печатается);
                             возобновляемо, не чаще запроса в 3,5 с; на дневном пределе — остановка с пояснением
    score                    итог по критериям шага 16е (results/2026-10-27-asr-confidence.md)

    taskset -c 0 .venv/bin/python tools/cloud_asr_eval.py cut
"""
import base64
import io
import json
import os
import sys
import time
import urllib.error
import urllib.request
import wave
from pathlib import Path

import numpy as np

R = Path(__file__).resolve().parents[1]
MAIN = R.parents[1] if R.parent.name == '.worktrees' else R
sys.path.insert(0, str(R / 'tools'))
sys.path.insert(0, str(R / 'bench' / 'asr2'))
OUT = R / 'results' / 'asr_conf'
DIR = MAIN / '.stand' / 'cloud-asr'
SR = 16000
PER_REC = 8
RECS = ('far-pt far-ru nearbg40-pt nearbg40-ru nearbg45-pt near-pt near-ru noisy-pt s10-quiet-pt st-laptop-bottom-pt '
        'st-laptop-bottom-ru st-laptop-end-pt st-laptop-end-ru st-laptop-near-pt st-laptop-near-ru').split()   # без кафе и улицы
MODELS = ('thinkingmachines/inkling:free', 'thinkingmachines/inkling-small:free',
          'nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free')
ASK = {'pt': 'Transcreva exatamente o que é dito neste áudio, em português do Brasil, palavra por palavra. Não traduza, '
             'não resuma, não comente. Se não houver fala, responda com uma linha vazia. Responda apenas com a transcrição.',
       'ru': 'Запиши дословно, что сказано в этой записи, по-русски. Не переводи, не пересказывай, не комментируй. Если '
             'речи нет — пустой ответ. Ответь только текстом записи.'}


def windows(plays, gap):
    out = []
    for k, (name, at, dur) in enumerate(plays):
        end = at + dur + gap / 1000.0
        if k + 1 < len(plays):
            end = min(end, plays[k + 1][1])
        out.append((name, at, end))
    return out


def cut():
    import asr_confidence as ac
    import dualmic_eval as de
    import vad_denoise_eval as vde
    index = []
    for name in RECS:
        cache = json.load(open(OUT / f'{name}.json', encoding='utf-8'))
        x, piece, plays, gap, lang = ac.load(name)
        segs = [tuple(s) for s in cache['segs']]
        base = de.per_phrase(segs, json.load(open(OUT / f'{name}.ft16-base.json', encoding='utf-8'))['texts'], plays, gap, lang)
        d = DIR / name
        d.mkdir(parents=True, exist_ok=True)
        for k, (pn, at, end) in enumerate(windows(plays, gap)[:PER_REC]):
            a = np.asarray(piece(int(at * SR), int(end * SR)), np.float64)
            if np.abs(a).max() > 2:                    # звук в масштабе int16
                a = a / 32768
            pcm = (np.clip(a, -1, 1) * 32767).astype('<i2')
            with wave.open(str(d / f'{k}.wav'), 'wb') as w:
                w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR); w.writeframes(pcm.tobytes())
            assert base[k][0] == pn
            index.append(dict(rec=name, k=k, lang=lang, phrase=pn, ref=open(vde.ref_file(lang, pn), encoding='utf-8').read().strip(),
                              base_err=base[k][1], words=base[k][2], sec=round(len(pcm) / SR, 2)))
    json.dump(index, open(DIR / 'index.json', 'w', encoding='utf-8'), ensure_ascii=False, indent=0)
    print(f'окон {len(index)}: pt {sum(r["lang"] == "pt" for r in index)}, ru {sum(r["lang"] == "ru" for r in index)}; '
          f'звука {sum(r["sec"] for r in index) / 60:.1f} мин → {DIR}', flush=True)


def key():
    f = Path.home() / '.config' / 'falar' / 'openrouter.env'
    if not f.exists():
        sys.exit(f'нет {f}: положите туда строку OPENROUTER_API_KEY=…')
    for line in f.read_text(encoding='utf-8').splitlines():
        if line.strip().startswith('OPENROUTER_API_KEY='):
            return line.split('=', 1)[1].strip().strip('"\'')
    sys.exit(f'в {f} нет строки OPENROUTER_API_KEY=…')


def ask(k, model, wav, lang):
    body = dict(model=model, temperature=0, messages=[dict(role='user', content=[
        dict(type='text', text=ASK[lang]),
        dict(type='input_audio', input_audio=dict(data=base64.b64encode(wav).decode(), format='wav'))])])
    req = urllib.request.Request('https://openrouter.ai/api/v1/chat/completions', data=json.dumps(body).encode(),
                                 headers={'Authorization': f'Bearer {k}', 'Content-Type': 'application/json',
                                          'X-Title': 'Falar ASR check'})
    with urllib.request.urlopen(req, timeout=180) as r:
        d = json.loads(r.read())
    msg = d['choices'][0]['message']
    return (msg.get('content') or '').strip()


def run(model):
    k = key()
    index = json.load(open(DIR / 'index.json', encoding='utf-8'))
    path = DIR / (model.replace('/', '__').replace(':', '_') + '.jsonl')
    done = {(r['rec'], r['k']) for r in map(json.loads, open(path, encoding='utf-8'))} if path.exists() else set()
    with open(path, 'a', encoding='utf-8') as f:
        for n, r in enumerate(index):
            if (r['rec'], r['k']) in done:
                continue
            wav = (DIR / r['rec'] / f'{r["k"]}.wav').read_bytes()
            for attempt in range(5):
                try:
                    text = ask(k, model, wav, r['lang'])
                    break
                except urllib.error.HTTPError as e:
                    msg = e.read().decode('utf-8', 'replace')[:300]
                    if e.code == 429 and ('per-day' in msg or 'daily' in msg.lower() or 'free-models-per-day' in msg):
                        sys.exit(f'{model}: дневной предел бесплатных запросов исчерпан — продолжить завтра ({len(done)} готово)')
                    if e.code in (429, 500, 502, 503, 504) and attempt < 4:
                        time.sleep(15 * (attempt + 1))
                        continue
                    sys.exit(f'{model}: HTTP {e.code}: {msg}')
                except (urllib.error.URLError, TimeoutError) as e:
                    if attempt < 4:
                        time.sleep(15 * (attempt + 1))
                        continue
                    sys.exit(f'{model}: сеть: {e}')
            f.write(json.dumps(dict(rec=r['rec'], k=r['k'], text=text), ensure_ascii=False) + '\n')
            f.flush()
            done.add((r['rec'], r['k']))
            if len(done) % 20 == 0:
                print(f'{model}: {len(done)} из {len(index)}', flush=True)
            time.sleep(3.5)                            # бесплатные модели: до 20 запросов в минуту
    print(f'{model}: готово, {len(done)} окон', flush=True)


def score():
    import dualmic_eval as de
    from wer2 import norm, wer
    index = json.load(open(DIR / 'index.json', encoding='utf-8'))
    level = 1 - 0.05 / len(MODELS)                       # три модели — интервал 98,3 %
    for model in MODELS:
        path = DIR / (model.replace('/', '__').replace(':', '_') + '.jsonl')
        if not path.exists():
            print(f'{model}: не считалась'); continue
        got = {(r['rec'], r['k']): r['text'] for r in map(json.loads, open(path, encoding='utf-8'))}
        for lang in ('pt', 'ru'):
            rows = [r for r in index if r['lang'] == lang and (r['rec'], r['k']) in got]
            if not rows:
                continue
            base = [(r['phrase'], r['base_err'], r['words'], False) for r in rows]
            cloud = [(r['phrase'], *wer(r['ref'], got[(r['rec'], r['k'])]), False) for r in rows]
            n = sum(x[2] for x in base)
            wb, wc = 100 * sum(x[1] for x in base) / n, 100 * sum(x[1] for x in cloud) / n
            d, lo, hi = de.boot(base, cloud, level=level)
            fab = sum(len(norm(got[(r['rec'], r['k'])])) >= 2 * max(1, len(norm(r['ref']))) for r in rows) / len(rows)
            ok = wc <= 0.6 * wb and hi < 0 and fab <= 0.05
            print(f'{model} · {lang}: фраз {len(rows)} из {sum(r["lang"] == lang for r in index)}; parakeet {wb:.1f} % · облако '
                  f'{wc:.1f} % ({d:+.1f} [{lo:+.1f}; {hi:+.1f}]); выдуманного {100 * fab:.0f} % → '
                  f'{"годится во временный эталон" if ok else "не годится"}', flush=True)


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'cut':
        cut()
    elif cmd == 'run':
        run(sys.argv[2])
    elif cmd == 'score':
        score()
    else:
        sys.exit(__doc__)
