#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Живые проверки синтетических выводов по распознаванию (results/2026-11-04-real-tests.md): два варианта распознают
сохранённые реплики собеседников, пары с разными текстами уходят разметчице в бот @falar_tbot (bot/handlers/label.js:
голосовое, тексты A и B, «A лучше» / «B лучше» / «одинаково» / «оба плохо» или свой текст), счёт — знаковый тест.

Реплики личные (владелец 27.10: «данные записи ТОЛЬКО для локальной обработки»): звук, тексты, ответы и ключи пар —
только в private/ (вне git). Наружу — одни пары боту разметки (решение владельца 03.11). Сюда и в чат — только числа.

    prep                         звук реплик → WAV 16 кГц моно, список в случайном порядке (зерно 11)
    run ВАРИАНТ [--max N]        распознать первые N реплик этого порядка (возобновляется): base · beam · gtcrn · fp32
    pairs СРАВНЕНИЕ A B [--n N]  пары, где тексты A и B различаются без учёта регистра и знаков: первые N (150)
    push СРАВНЕНИЕ …             отдать пары боту вперемешку по 5 (уже отданные — не второй раз)
    pull СРАВНЕНИЕ …             забрать ответы разметчицы (бот их потом удаляет)
    score СРАВНЕНИЕ              знаковый тест по ответам «A/B лучше»; WER по исправленным текстам — справочно
    status                       сколько пар отдано и сколько ответов по каждому сравнению

Варианты (одна и та же модель parakeet-tdt-0.6b-v3):
    base   — как приложение: sherpa-onnx, файлы models/asr_multi (int8), жадный TDT, один поток
    beam   — то же, modified_beam_search, 4 пути
    gtcrn  — шумодав приложения (models/denoiser/gtcrn_simple.onnx) на всём звуке реплики, потом base
    fp32   — полная точность: onnx-asr, models/onnxasr-base-v3; видеокарта (владелец 01.11: «запускай только на гпу»):
             V=~/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
             LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib PYTHONPATH=~/tools/ort-gpu-pkg:~/tools/onnx-asr-pkg \\
               ~/tools/venv-comet-gpu/bin/python tools/real_ab.py run fp32 …
Долгие прогоны — под общим замком и сторожем температуры (ПК с андервольтом):
    flock .stand/heavy.lock .stand/thermal_guard.sh .venv/bin/python tools/real_ab.py run base --max 1567
"""
import argparse
import base64
import json
import math
import os
import random
import subprocess
import sys
import time
import unicodedata
import urllib.request
from pathlib import Path

R = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(R / 'tools'))
import stand_paths  # noqa: E402

MAIN = Path(stand_paths.root())
SRC = Path(stand_paths.private('redmi-20261027'))   # копия 27.10: rerec.jsonl + audio/*.ogg
WORK = Path(stand_paths.private('work', 'real'))
SEED = 11
ENV = Path.home() / '.config' / 'falar' / 'bot.env'
UA = 'falar-real-ab/1'                              # Cloudflare не пускает Python-urllib (ошибка 1010)


def jl(path):
    return [json.loads(x) for x in open(path, encoding='utf-8') if x.strip()] if os.path.exists(path) else []


def norm(s):
    """Для сравнения текстов: без регистра, знаков и лишних пробелов (как в шаге 16д)."""
    s = unicodedata.normalize('NFC', s or '').lower()
    s = ''.join(ch if not unicodedata.category(ch).startswith(('P', 'S')) else ' ' for ch in s)
    return ' '.join(s.split())


def ogg(name):
    """В разговоре у реплики записано имя WAV, а на телефоне звук хранится в Opus (ClipCodec): тот же номер, .ogg."""
    return SRC / 'audio' / (name.rsplit('.', 1)[0] + '.ogg')


def secure(p):
    p.mkdir(parents=True, exist_ok=True)
    os.chmod(p, 0o700)
    return p


# ---------------------------------------------------------------------------------------------------- звук

def prep():
    rows = jl(SRC / 'rerec.jsonl')
    if not rows:
        sys.exit(f'нет {SRC}/rerec.jsonl')
    wav = secure(WORK / 'wav')
    order = list(range(len(rows)))
    random.Random(SEED).shuffle(order)
    out = []
    for k, i in enumerate(order):
        r = rows[i]
        dst = wav / (r['audio'].rsplit('.', 1)[0] + '.wav')
        if not dst.exists():
            subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(ogg(r['audio'])), '-ac', '1', '-ar', '16000',
                            '-sample_fmt', 's16', str(dst)], check=True)
        out.append({'audio': r['audio'], 'sec': r['sec'], 'order': k})
    with open(WORK / 'clips.jsonl', 'w', encoding='utf-8') as f:
        for x in out:
            f.write(json.dumps(x) + '\n')
    print(f'реплик: {len(out)} · звук: {wav} · порядок: зерно {SEED}')


def samples(audio):
    import wave
    import numpy as np
    w = wave.open(str(WORK / 'wav' / (audio.rsplit('.', 1)[0] + '.wav')))
    x = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float32) / 32768
    w.close()
    return x


# ---------------------------------------------------------------------------------------------------- варианты

class Sherpa:
    """Как Engine.asr / bench/quality/asr_pc.py, но в один поток."""

    def __init__(self, method='greedy_search', denoise=False):
        import sherpa_onnx as so
        m = lambda f: str(MAIN / 'models' / 'asr_multi' / f)  # noqa: E731
        kw = dict(encoder=m('encoder.int8.onnx'), decoder=m('decoder.int8.onnx'), joiner=m('joiner.int8.onnx'),
                  tokens=m('tokens.txt'), num_threads=1, sample_rate=16000, feature_dim=80,
                  decoding_method=method, model_type='nemo_transducer')
        if method == 'modified_beam_search':
            kw['max_active_paths'] = 4
        self.rec = so.OfflineRecognizer.from_transducer(**kw)
        self.dn = None
        if denoise:
            cfg = so.OfflineSpeechDenoiserConfig(model=so.OfflineSpeechDenoiserModelConfig(
                gtcrn=so.OfflineSpeechDenoiserGtcrnModelConfig(model=str(MAIN / 'models' / 'denoiser' / 'gtcrn_simple.onnx')),
                num_threads=1))
            self.dn = so.OfflineSpeechDenoiser(cfg)

    def __call__(self, x):
        import numpy as np
        sr = 16000
        if self.dn is not None:
            d = self.dn.run(x, sr)
            x, sr = np.asarray(d.samples, np.float32), d.sample_rate
        s = self.rec.create_stream()
        s.accept_waveform(sr, x)
        self.rec.decode_stream(s)
        return s.result.text.strip()


class Fp32:
    """onnx-asr, полная точность (шаг 16б: приложение против fp32), видеокарта, если она есть."""

    def __init__(self):
        import onnx_asr
        import onnxruntime as rt
        so = rt.SessionOptions()
        so.intra_op_num_threads = so.inter_op_num_threads = 1
        prov = ['CUDAExecutionProvider', 'CPUExecutionProvider'] if 'CUDAExecutionProvider' in rt.get_available_providers() \
            else ['CPUExecutionProvider']
        self.model = onnx_asr.load_model('nemo-parakeet-tdt-0.6b-v3', str(MAIN / 'models' / 'onnxasr-base-v3'),
                                         providers=prov, sess_options=so)
        print('fp32: ' + prov[0], file=sys.stderr)

    def __call__(self, x):
        return (self.model.recognize(x, sample_rate=16000) or '').strip()


VARIANTS = {'base': lambda: Sherpa(), 'beam': lambda: Sherpa('modified_beam_search'),
            'gtcrn': lambda: Sherpa(denoise=True), 'fp32': lambda: Fp32()}


def run(variant, n):
    clips = jl(WORK / 'clips.jsonl')
    if not clips:
        sys.exit('сначала prep')
    path = WORK / f'{variant}.jsonl'
    done = {r['audio'] for r in jl(path)}
    todo = [c for c in sorted(clips, key=lambda c: c['order'])[:n] if c['audio'] not in done]
    if not todo:
        print(f'{variant}: все {min(n, len(clips))} уже распознаны')
        return
    asr = VARIANTS[variant]()
    t0, sec = time.time(), 0.0
    with open(path, 'a', encoding='utf-8') as f:
        for k, c in enumerate(todo):
            x = samples(c['audio'])
            t = time.time()
            f.write(json.dumps({'audio': c['audio'], 'text': asr(x), 'ms': round(1000 * (time.time() - t))}, ensure_ascii=False) + '\n')
            f.flush()
            sec += len(x) / 16000
            if (k + 1) % 100 == 0:
                print(f'  {variant}: {k + 1}/{len(todo)} · {time.time() - t0:.0f} с · RTF {(time.time() - t0) / sec:.3f}', file=sys.stderr)
    print(f'{variant}: {len(todo)} реплик за {time.time() - t0:.0f} с (звука {sec / 60:.0f} мин, RTF {(time.time() - t0) / max(sec, 1):.3f})')


# ---------------------------------------------------------------------------------------------------- пары

def cmpdir(name):
    return WORK.parent / f'real-{name}'


def pairs(name, a, b, n):
    A = {r['audio']: r['text'] for r in jl(WORK / f'{a}.jsonl')}
    B = {r['audio']: r['text'] for r in jl(WORK / f'{b}.jsonl')}
    clips = [c for c in sorted(jl(WORK / 'clips.jsonl'), key=lambda c: c['order']) if c['audio'] in A and c['audio'] in B]
    diff = [c for c in clips if norm(A[c['audio']]) != norm(B[c['audio']])]
    rnd, out, key = random.Random(SEED + 1), [], {}
    for i, c in enumerate(diff[:n], 1):
        flip = rnd.random() < 0.5
        ta, tb = (B, A) if flip else (A, B)
        out.append({'id': i, 'file': c['audio'], 'A': ta[c['audio']], 'B': tb[c['audio']]})
        key[str(i)] = {'A': b if flip else a, 'B': a if flip else b}
    d = secure(cmpdir(name))
    json.dump(out, open(d / 'pairs.json', 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    json.dump(key, open(d / 'key.json', 'w', encoding='utf-8'), indent=1)
    st = {'a': a, 'b': b, 'compared': len(clips), 'differ': len(diff), 'pairs': len(out)}
    json.dump(st, open(d / 'stats.json', 'w'), indent=1)
    print(f'{name}: {a} против {b} · реплик с обоими текстами {len(clips)} · тексты различаются в {len(diff)} '
          f'({100 * len(diff) / max(1, len(clips)):.1f} %) · пар {len(out)}')


# ---------------------------------------------------------------------------------------------------- бот

def conf():
    env = {}
    for line in ENV.read_text(encoding='utf-8').splitlines() if ENV.exists() else []:
        if '=' in line and not line.lstrip().startswith('#'):
            k, v = line.split('=', 1)
            env[k.strip()] = v.strip()
    if not env.get('BOT_URL') or not env.get('LABEL_TOKEN'):
        sys.exit(f'нет BOT_URL или LABEL_TOKEN в {ENV}')
    return env['BOT_URL'].rstrip('/'), env['LABEL_TOKEN']


def call(method, path, body=None):
    url, tok = conf()
    req = urllib.request.Request(url + path, method=method, data=json.dumps(body).encode() if body is not None else None,
                                 headers={'Authorization': 'Bearer ' + tok, 'Content-Type': 'application/json', 'User-Agent': UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode())


def push(names):
    """Как tools/label_bot.py (ветка bot-labeling): ext = <набор>-<номер>, отданные — в bot-pushed.json набора. Но
    вперемешку: по 5 пар каждого набора по очереди — бот показывает пары в порядке поступления."""
    sets = []
    for name in names:
        d = cmpdir(name)
        log = d / 'bot-pushed.json'
        done = set(json.load(open(log))) if log.exists() else set()
        todo = [p for p in json.load(open(d / 'pairs.json', encoding='utf-8')) if f'{d.name}-{p["id"]}' not in done]
        sets.append((d, log, done, todo))
    sent = 0
    while any(s[3] for s in sets):
        for d, log, done, todo in sets:
            batch, todo[:] = todo[:5], todo[5:]
            if not batch:
                continue
            items = [dict(ext=f'{d.name}-{p["id"]}', a=p['A'], b=p['B'],
                          audio=base64.b64encode(open(ogg(p['file']), 'rb').read()).decode()) for p in batch]
            r = call('POST', '/label', {'items': items})
            if not r.get('ok'):
                sys.exit(f'бот не принял пачку {d.name}: {r.get("error")}')
            done.update(x['ext'] for x in items)
            json.dump(sorted(done), open(log, 'w'))
            sent += len(items)
    c = call('GET', '/label/results')
    print(f'отдано пар: {sent} · у бота ответов, ждущих ПК: {len(c.get("results", []))}')


def owner_chat():
    for line in ENV.read_text(encoding='utf-8').splitlines() if ENV.exists() else []:
        if line.startswith('FALAR_BOT_OWNER='):
            return int(line.split('=', 1)[1].strip() or 0)
    return 0


def pull(names):
    """Ответы — в judgments-bot.jsonl набора; ответы владельца (/labeler me) — отдельно и не в счёт, как в label_bot.py."""
    res = call('GET', '/label/results').get('results', [])
    me = owner_chat()
    acked = []
    for name in names:
        d = cmpdir(name)
        pre = d.name + '-'
        mine = [x for x in res if x['ext'].startswith(pre)]
        for fname, part in (('judgments-bot.jsonl', [x for x in mine if x.get('chat') != me]),
                            ('judgments-bot-owner.jsonl', [x for x in mine if me and x.get('chat') == me])):
            with open(d / fname, 'a', encoding='utf-8') as f:
                for x in part:
                    f.write(json.dumps(dict(id=int(x['ext'][len(pre):]), choice=x['choice'], fix=x.get('fix'), t=x.get('done')),
                                       ensure_ascii=False) + '\n')
        acked += [x['ext'] for x in mine]
        own = {x['ext'] for x in mine if me and x.get('chat') == me}
        if own:                                         # ответы владельца не в счёт — пары уйдут разметчице снова
            log = d / 'bot-pushed.json'
            json.dump(sorted(set(json.load(open(log))) - own), open(log, 'w'))
        print(f'{name}: новых ответов {len(mine) - len(own)}' + (f' (и владельца {len(own)} — не в счёт, отдадутся снова)' if own else ''))
    if acked:
        call('POST', '/label/ack', {'exts': acked})


# ---------------------------------------------------------------------------------------------------- счёт

def sign_p(k, n):
    """Двусторонний точный знаковый тест: P(X ≤ min(k, n−k)) · 2 при p = ½."""
    if n == 0:
        return 1.0
    m = min(k, n - k)
    return min(1.0, 2 * sum(math.comb(n, i) for i in range(m + 1)) / 2 ** n)


def words_err(ref, hyp):
    r, h = norm(ref).split(), norm(hyp).split()
    d = list(range(len(h) + 1))
    for i in range(1, len(r) + 1):
        prev, d[0] = d[0], i
        for j in range(1, len(h) + 1):
            cur = min(d[j] + 1, d[j - 1] + 1, prev + (r[i - 1] != h[j - 1]))
            prev, d[j] = d[j], cur
    return d[len(h)], len(r)


def score(name):
    d = cmpdir(name)
    key = json.load(open(d / 'key.json'))
    st = json.load(open(d / 'stats.json'))
    texts = {str(p['id']): p for p in json.load(open(d / 'pairs.json', encoding='utf-8'))}
    ans = {}
    for fname in ('judgments.jsonl', 'judgments-bot.jsonl'):
        for x in jl(d / fname):
            ans[str(x['id'])] = x                           # последний ответ на пару — в счёт
    win = {st['a']: 0, st['b']: 0}
    same = bad = fixes = 0
    err = {st['a']: [0, 0], st['b']: [0, 0]}
    for i, x in ans.items():
        c = x['choice']
        if c in ('A', 'B'):
            win[key[i][c]] += 1
        elif c == 'same':
            same += 1
        elif c == 'bad':
            bad += 1
        if x.get('fix'):
            fixes += 1
            for side in ('A', 'B'):
                e, n = words_err(x['fix'], texts[i][side])
                err[key[i][side]][0] += e
                err[key[i][side]][1] += n
    k, n = win[st['b']], win[st['a']] + win[st['b']]
    print(f'{name}: ответов {len(ans)} из {st["pairs"]} · {st["a"]} лучше {win[st["a"]]} · {st["b"]} лучше {win[st["b"]]} · '
          f'одинаково {same} · оба плохо {bad} · знаковый тест p = {sign_p(k, n):.3f}')
    if fixes:
        print('  WER по исправленным текстам (' + str(fixes) + ' реплик, справочно): ' +
              ' · '.join(f'{v} {100 * e / max(1, w):.1f} %' for v, (e, w) in err.items()))


def status():
    res = call('GET', '/label/results').get('results', [])
    for d in sorted(WORK.parent.glob('real-*')):
        pushed = len(json.load(open(d / 'bot-pushed.json'))) if (d / 'bot-pushed.json').exists() else 0
        got = len(jl(d / 'judgments-bot.jsonl'))
        wait = sum(1 for x in res if x['ext'].startswith(d.name + '-'))
        print(f'{d.name}: отдано {pushed} · ответов забрано {got} · ждёт у бота {wait}')


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('cmd', choices=['prep', 'run', 'pairs', 'push', 'pull', 'score', 'status'])
    ap.add_argument('args', nargs='*')
    ap.add_argument('--max', type=int, default=10 ** 9)
    ap.add_argument('--n', type=int, default=150)
    a = ap.parse_args()
    secure(WORK)
    if a.cmd == 'prep':
        prep()
    elif a.cmd == 'run':
        run(a.args[0], a.max)
    elif a.cmd == 'pairs':
        pairs(a.args[0], a.args[1], a.args[2], a.n)
    elif a.cmd == 'push':
        push(a.args)
    elif a.cmd == 'pull':
        pull(a.args)
    elif a.cmd == 'score':
        for name in a.args:
            score(name)
    else:
        status()


if __name__ == '__main__':
    main()
