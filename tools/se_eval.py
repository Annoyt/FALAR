#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 20 results/2026-10-27-asr-confidence.md: все нейрошумодавы перед распознавателем — на живых разговорах шага 18 и
на записях комнаты. Шумодавы — tools/se_zoo.py (и se_zoo_torch.py), критерии — в отчёте, записаны до замера.

Данные живых разговоров — разговоры владельца: звук, тексты и очищенный звук — только в private/work/se/, в вывод
идут только числа.

    turns                              реплики шага 20 → private/work/se/live.npz и live.json
    check МОДЕЛЬ                       проверки до замера: 5 кусков near-pt — нет NaN, та же длина, уровень ±10 дБ
    denoise МОДЕЛЬ [--set live|room]   очищенный звук → private/work/se/den/МОДЕЛЬ.набор.npz (можно прервать)
    asr ВАРИАНТ [--set …] [--prec fp32|int8]   тексты; ВАРИАНТ — raw, МОДЕЛЬ или mix6-МОДЕЛЬ (половина исходного)
    score [--set …] [--prec …] ВАРИАНТ …       сравнение с raw: правила «всё» и «при шуме», этап 1 или 2
    build-rnnoise                      собрать RNNoise 0.2 из исходников релиза

Окружения — в начале tools/se_zoo.py; распознавание (asr) — ~/tools/venv-comet-gpu с onnxruntime-gpu:
    V=~/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
    LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib PYTHONPATH=~/tools/ort-gpu-pkg ~/tools/venv-comet-gpu/bin/python tools/se_eval.py asr raw
"""
import argparse
import collections
import glob
import json
import os
import re
import subprocess
import sys
import time

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
PRIV = os.path.join(MAIN, 'private', 'work', 'se')
ROOM = os.path.join(R, 'results', 'asr_conf')
SR = 16000
LIVE = [(os.path.join(MAIN, 'private', 'work', 'long'), '1', 25.35), (os.path.join(MAIN, 'private', 'work', 'long25'), '1-10', None)]
ASR_DIR = {'fp32': os.path.join(MAIN, '.stand', 'parakeet-w8', 'arm-fp32'), 'int8': os.path.join(MAIN, 'models', 'asr_multi')}
ROOM_RAW = {'fp32': 'fp32', 'int8': 'base'}                    # готовые тексты сырого звука шагов 16–16г (asr_ft_eval.py)
GATE_DB = 20.0                                                  # правило «при шуме»: речь над фоном ниже 20 дБ
MIX_DB = 6.0
sys.path.insert(0, os.path.join(R, 'tools'))


def snr_db(x):
    """Речь над фоном: p90 − p10 уровня окон 20 мс (как «чёткость» шага 18, voices_policy_eval.snr_db)."""
    n = 320
    fr = x[:len(x) // n * n].reshape(-1, n)
    if len(fr) < 5:
        return 0.0
    db = 20 * np.log10(np.sqrt((fr.astype(np.float64) ** 2).mean(1)) + 1e-9)
    return float(np.percentile(db, 90) - np.percentile(db, 10))


def load_audio(path):
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-f', 'f32le', '-ac', '1', '-ar', str(SR), '-'],
                         check=True, capture_output=True).stdout
    return np.frombuffer(raw, np.float32)


def read_tsv(path):
    head, *rows = open(path, encoding='utf-8').read().rstrip('\n').split('\n')
    h = head.split('\t')
    return [dict(zip(h, r.split('\t'))) for r in rows]


def live_sets():
    out = []
    for d, parts, until in LIVE:
        lo, _, hi = parts.partition('-')
        for k in range(int(lo), int(hi or lo) + 1):
            idx = next((os.path.join(d, f) for f in sorted(os.listdir(d))
                        if re.search(rf'-часть{k}\.tsv$', f) and os.path.exists(os.path.join(d, f[:-4] + '.flac'))), None)
            if idx: out.append((idx, k, (until or 1e9) * 60))
    return out


# ---- данные ---------------------------------------------------------------------------------------------------------

def cmd_turns(a):
    turns, blocks, audio = [], [], []
    seen = set()
    for idx, k, until in live_sets():
        bl = [b for b in json.load(open(idx[:-4] + '.blocks.json', encoding='utf-8')) if b['kind'] == '' and b['start'] < until]
        need = {int(n) for b in bl for n in b['turns']}
        rows = {int(r['n']): r for r in read_tsv(idx)}
        x = load_audio(idx[:-4] + '.flac')
        tag = os.path.basename(os.path.dirname(idx))
        for n in sorted(need):
            assert n not in seen, f'реплика {n} — в двух наборах'
            seen.add(n)
            r = rows[n]
            seg = x[int(round(float(r['начало_с']) * SR)):int(round(float(r['конец_с']) * SR))]
            turns.append(dict(n=n, set=tag, k=k, chat=r['разговор'], sec=len(seg) / SR, snr=snr_db(seg)))
            audio.append(np.clip(seg * 32768, -32768, 32767).astype(np.int16))
        for b in bl:
            blocks.append(dict(set=tag, k=k, chat=b['chat'], turns=[int(n) for n in b['turns']], units=b['units']))
    os.makedirs(PRIV, exist_ok=True)
    np.savez(os.path.join(PRIV, 'live.npz'), audio=np.concatenate(audio), lens=np.array([len(z) for z in audio]),
             ns=np.array([t['n'] for t in turns]))
    json.dump(dict(turns=turns, blocks=blocks), open(os.path.join(PRIV, 'live.json'), 'w', encoding='utf-8'), ensure_ascii=False)
    sec = sum(t['sec'] for t in turns)
    print(f'реплик {len(turns)} ({sec / 60:.0f} мин), блоков {len(blocks)}, разговоров '
          f'{len({(t["set"], t["k"], t["chat"]) for t in turns})}; при шуме (< {GATE_DB:.0f} дБ) '
          f'{sum(t["snr"] < GATE_DB for t in turns)} реплик')


def room_names():
    return sorted(os.path.basename(f)[:-len('.ft16-base.json')] for f in glob.glob(os.path.join(ROOM, '*.ft16-base.json')))


def chunks(set_):
    """Список кусков набора (float32) — живые реплики по порядку live.json или куски 21 записи комнаты подряд."""
    if set_ == 'live':
        z = np.load(os.path.join(PRIV, 'live.npz'))
        a, e = z['audio'], np.concatenate([[0], np.cumsum(z['lens'])])        # z['audio'] читает файл заново — один раз
        return [a[e[i]:e[i + 1]].astype(np.float32) / 32768 for i in range(len(e) - 1)]
    out = []
    for name in room_names():
        z = np.load(os.path.join(ROOM, f'{name}.chunks.npz'))
        a, e = z['audio'], np.concatenate([[0], np.cumsum(z['lens'])])
        out += [a[e[i]:e[i + 1]].astype(np.float32) / 32768 for i in range(len(e) - 1)]
    return out


def den_path(model, set_):
    return os.path.join(PRIV, 'den', f'{model}.{set_}.npz')


def save_den(path, ys):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    out = []
    for y in ys:
        y = np.nan_to_num(np.asarray(y, np.float32))
        m = float(np.abs(y).max()) if len(y) else 0.0
        if m > 1.0:
            y = y * (0.99 / m)                                  # пик выше 1 → 0,99 (правило шага 20)
        out.append(np.clip(np.round(y * 32767), -32768, 32767).astype(np.int16))
    np.savez(path + '.tmp.npz', audio=np.concatenate(out) if out else np.zeros(0, np.int16), lens=np.array([len(z) for z in out]))
    os.replace(path + '.tmp.npz', path)


def load_den(path):
    z = np.load(path)
    a, e = z['audio'], np.concatenate([[0], np.cumsum(z['lens'])])
    return [a[e[i]:e[i + 1]].astype(np.float32) / 32768 for i in range(len(e) - 1)]


# ---- шумодав --------------------------------------------------------------------------------------------------------

def cmd_check(a):
    import se_zoo
    z = np.load(os.path.join(ROOM, 'near-pt.chunks.npz'))
    au, e = z['audio'], np.concatenate([[0], np.cumsum(z['lens'])])
    xs = [au[e[i]:e[i + 1]].astype(np.float32) / 32768 for i in range(5)]
    m = se_zoo.load(a.model)
    t0 = time.time()
    ys = m(xs) if getattr(m, 'batch', False) else [m(x) for x in xs]
    dt = time.time() - t0
    ok = True
    for x, y in zip(xs, ys):
        y = np.asarray(y, np.float32)
        lvl = 10 * np.log10((y.astype(np.float64) ** 2).mean() + 1e-12) - 10 * np.log10((x.astype(np.float64) ** 2).mean() + 1e-12)
        c = float(np.corrcoef(x, y)[0, 1]) if len(y) == len(x) and y.std() > 0 else float('nan')
        good = not np.isnan(y).any() and len(y) == len(x) and abs(lvl) <= 10
        ok &= good
        print(f'  {len(x) / SR:5.2f} с: длина {"та же" if len(y) == len(x) else len(y)}, NaN {"нет" if not np.isnan(y).any() else "ЕСТЬ"}, '
              f'уровень {lvl:+.1f} дБ, корреляция со входом {c:.3f}')
    print(f'{a.model}: проверки near-pt {"прошли" if ok else "НЕ прошли"} · {dt:.1f} с на {sum(len(x) for x in xs) / SR:.1f} с '
          f'звука · {getattr(m, "where", "")}')
    # Исправность обёртки (добавлено до замера, 13.11): чистая фраза корпуса проходит почти без изменений. Уровень на
    # near-pt этого не различает — так глушит речь и GTCRN самого sherpa-onnx.
    import wave
    f = sorted(glob.glob(os.path.join(MAIN, 'bench', 'air', 'corpus', 'pt', '*.wav')))[3]
    with wave.open(f) as w:
        x = np.frombuffer(w.readframes(w.getnframes()), '<i2').astype(np.float32) / 32768
    y = np.asarray(m([x])[0] if getattr(m, 'batch', False) else m(x), np.float32)
    c = float(np.corrcoef(x, y)[0, 1]) if len(y) == len(x) and y.std() > 0 else float('nan')
    print(f'{a.model}: чистая фраза корпуса — корреляция со входом {c:.3f}, длина {"та же" if len(y) == len(x) else len(y)}: '
          f'обёртка {"исправна" if c >= 0.99 and len(y) == len(x) and not np.isnan(y).any() else "НЕ исправна"}')


def cmd_denoise(a):
    import se_zoo
    xs = chunks(a.set)
    path = den_path(a.model, a.set)
    part = path + '.part.npz'
    done = load_den(part) if os.path.exists(part) else []
    m = se_zoo.load(a.model)
    t0, step = time.time(), 50
    batch = getattr(m, 'batch', False)
    for i in range(len(done), len(xs), step):
        sl = xs[i:i + step]
        done += m(sl) if batch else [m(x) for x in sl]
        save_den(part, done)
        print(f'  {a.model} {a.set}: {len(done)} из {len(xs)} · {time.time() - t0:.0f} с', flush=True)
    assert all(len(y) == len(x) for x, y in zip(xs, done)), 'длина выхода не равна длине входа'
    save_den(path, done)
    if os.path.exists(part):
        os.remove(part)
    sec = sum(len(x) for x in xs) / SR
    print(f'{a.model} {a.set}: готово, {len(xs)} кусков, {sec / 60:.0f} мин звука за {(time.time() - t0) / 60:.1f} мин', flush=True)


# ---- распознавание --------------------------------------------------------------------------------------------------

def asr_path(arm, set_, prec):
    return os.path.join(PRIV, 'asr', f'{arm}.{set_}.{prec}.json')


def arm_audio(arm, set_):
    raw = chunks(set_)
    if arm == 'raw':
        return raw
    if arm.startswith('mix6-'):
        den = load_den(den_path(arm[5:], set_))
        g = 10 ** (-MIX_DB / 20)
        return [g * x + (1 - g) * y for x, y in zip(raw, den)]
    return load_den(den_path(arm, set_))


def cmd_asr(a):
    import onnxruntime as ort
    import parakeet_ort as po
    if 'CUDAExecutionProvider' not in ort.get_available_providers():
        sys.exit('нет CUDAExecutionProvider — см. начало файла')
    path = asr_path(a.arm, a.set, a.prec)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    done = json.load(open(path, encoding='utf-8')) if os.path.exists(path) else {'model': ASR_DIR[a.prec], 'texts': [], 'sec': 0.0}
    assert done['model'] == ASR_DIR[a.prec]
    xs = arm_audio(a.arm, a.set)
    if len(done['texts']) >= len(xs):
        print(f'{a.arm} {a.set} {a.prec}: уже есть'); return
    pk = po.Parakeet(ASR_DIR[a.prec], providers=['CUDAExecutionProvider', 'CPUExecutionProvider'], feats='sherpa')
    for k in range(len(done['texts']), len(xs)):
        t0 = time.time()
        done['texts'].append(pk.text([y for _, y, *_ in pk.greedy(pk.encode(xs[k]))]))
        done['sec'] += time.time() - t0
        if k % 50 == 49:
            json.dump(done, open(path + '.tmp', 'w', encoding='utf-8'), ensure_ascii=False); os.replace(path + '.tmp', path)
    json.dump(done, open(path + '.tmp', 'w', encoding='utf-8'), ensure_ascii=False); os.replace(path + '.tmp', path)
    print(f'{a.arm} {a.set} {a.prec}: {len(done["texts"])} кусков, распознавание {done["sec"] / 60:.1f} мин', flush=True)


def texts(arm, set_, prec):
    if set_ == 'room' and arm == 'raw':
        out = []
        for name in room_names():
            d = json.load(open(os.path.join(ROOM, f'{name}.ft16-{ROOM_RAW[prec]}.json'), encoding='utf-8'))
            assert d['model'] == ASR_DIR[prec], f'{name}: сырой звук распознан другой моделью'
            out += d['texts']
        return out
    return json.load(open(asr_path(arm, set_, prec), encoding='utf-8'))['texts']


# ---- счёт -----------------------------------------------------------------------------------------------------------

def boot(E0, E1, N, level, n=10000, seed=1):
    """Парный бутстрэп по кластерам: разница WER (вариант − сырой), п.п., и интервал уровня level."""
    E0, E1, N = (np.asarray(v, float) for v in (E0, E1, N))
    d = 100 * (E1.sum() - E0.sum()) / N.sum()
    idx = np.random.default_rng(seed).integers(0, len(N), (n, len(N)))
    ds = 100 * (E1[idx].sum(1) - E0[idx].sum(1)) / N[idx].sum(1)
    return d, float(np.percentile(ds, 50 * (1 - level))), float(np.percentile(ds, 50 * (1 + level)))


def live_score(arms, prec, level):
    import live_ref_compare as lrc
    meta = json.load(open(os.path.join(PRIV, 'live.json'), encoding='utf-8'))
    pos = {t['n']: i for i, t in enumerate(meta['turns'])}
    gate = [t['snr'] < GATE_DB for t in meta['turns']]
    T = {arm: texts(arm, 'live', prec) for arm in ['raw'] + arms}
    for arm, v in T.items():
        assert len(v) == len(pos), f'{arm}: досчитано {len(v)} из {len(pos)}'
    clusters = sorted({(b['set'], b['k'], b['chat']) for b in meta['blocks']})
    ci = {c: i for i, c in enumerate(clusters)}

    def run(arm, policy):
        """Правки и слова эталона по кластерам: без фона (решающее) и полный; «каша», слои, лишние слова."""
        E = {'nobg': np.zeros(len(clusters)), 'full': np.zeros(len(clusters))}
        N = {'nobg': np.zeros(len(clusters)), 'full': np.zeros(len(clusters))}
        kasha, kt, lay, leak = 0, 0, collections.defaultdict(lambda: [0, 0]), 0
        for b in meta['blocks']:
            ii = [pos[n] for n in b['turns']]
            hyp = ' '.join((T[arm][i] if (policy == 'всё' or gate[i]) else T['raw'][i]) for i in ii)
            h = lrc.norm(hyp)
            c = ci[(b['set'], b['k'], b['chat'])]
            full = lrc.norm(' '.join(t for t, _ in b['units']))
            nobg = lrc.norm(' '.join(t for t, lg in b['units'] if lg != 'фон'))
            for key, r in (('full', full), ('nobg', nobg)):
                e = lrc.edits(r, h)[0] if r else len(h)
                E[key][c] += e; N[key][c] += len(r)
                if key == 'nobg':
                    if r:
                        kasha += len(ii) * (e / len(r) >= 0.5); kt += len(ii)
                    else:
                        leak += len(h)
            words = collections.Counter()
            for t, lg in b['units']:
                words[lg or 'без слоя'] += len(lrc.norm(t))
            main = max(words, key=words.get) if words else 'без слоя'
            ef = lrc.edits(full, h)[0]
            lay[main][0] += ef; lay[main][1] += len(full)
        return E, N, (kasha, kt), lay, leak

    base = run('raw', 'всё')
    res = {}
    print(f'живые разговоры, распознавание {prec}: реплик {len(pos)}, блоков {len(meta["blocks"])}, разговоров '
          f'{len(clusters)}, при шуме {sum(gate)} реплик · сырой звук: без фона '
          f'{100 * base[0]["nobg"].sum() / base[1]["nobg"].sum():.2f} %, полный '
          f'{100 * base[0]["full"].sum() / base[1]["full"].sum():.2f} %, «каша» {100 * base[2][0] / base[2][1]:.0f} %, '
          f'лишних слов на чистом фоне {base[4]}')
    print(f'| вариант | правило | без фона, разница [{100 * level:.1f} %] | полный, разница | «каша» | лишних слов на фоне |')
    print('|---|---|---|---|---|---|')
    for arm in arms:
        for policy in ('всё', 'при шуме'):
            E, N, (ks, kt), lay, leak = run(arm, policy)
            d, lo, hi = boot(base[0]['nobg'], E['nobg'], base[1]['nobg'], level)
            df, lof, hif = boot(base[0]['full'], E['full'], base[1]['full'], level)
            res[(arm, policy)] = (d, lo, hi, lay)
            print(f'| {arm} | {policy} | {100 * E["nobg"].sum() / N["nobg"].sum():.2f} % ({d:+.2f} [{lo:+.2f}; {hi:+.2f}]) | '
                  f'{100 * E["full"].sum() / N["full"].sum():.2f} % ({df:+.2f} [{lof:+.2f}; {hif:+.2f}]) | '
                  f'{100 * ks / kt:.0f} % | {leak} |', flush=True)
    return res, base


def cmd_score(a):
    level = a.level
    if a.set == 'live':
        res, base = live_score(a.arms, a.prec, level)
        print('\nпо слоям, полный эталон (сырой → вариант, правило «всё»):')
        for arm in a.arms:
            lay = res[(arm, 'всё')][3]
            print(f'  {arm}: ' + '; '.join(f'{lg} {100 * base[3][lg][0] / max(1, base[3][lg][1]):.0f}→'
                                            f'{100 * lay[lg][0] / max(1, lay[lg][1]):.0f} %'
                                            for lg in sorted(base[3], key=lambda k: -base[3][k][1])))
        if a.stage:
            print(f'\nэтап {a.stage}: WER без фона ниже хотя бы на 1 п.п., верх интервала {100 * level:.1f} % ниже нуля')
            for arm in a.arms:
                ok = [p for p in ('всё', 'при шуме') if res[(arm, p)][0] <= -1 and res[(arm, p)][2] < 0]
                print(f'  {arm}: {"КАНДИДАТ (" + ", ".join(ok) + ")" if ok else "нет"}')
        return
    import asr_confidence as ac
    import dualmic_eval as de
    T = {arm: texts(arm, 'room', a.prec) for arm in ['raw'] + a.arms}
    xs = chunks('room')
    gate = [snr_db(x) < GATE_DB for x in xs]
    for arm in a.arms:
        for policy in ('всё', 'при шуме'):
            tot0, tot1, harm, off = [], [], [], 0
            print(f'\n{arm}, правило «{policy}», распознавание {a.prec}:')
            for name in room_names():
                cache = json.load(open(os.path.join(ROOM, name + '.json'), encoding='utf-8'))
                x, piece, plays, gap, lang = ac.load(name)
                segs = [tuple(s) for s in cache['segs']]
                n = len(segs)
                t0 = T['raw'][off:off + n]
                t1 = [T[arm][off + i] if (policy == 'всё' or gate[off + i]) else t0[i] for i in range(n)]
                g = sum(gate[off:off + n])
                off += n
                r0, r1 = de.per_phrase(segs, t0, plays, gap, lang), de.per_phrase(segs, t1, plays, gap, lang)
                tot0 += r0; tot1 += r1
                d, lo, hi = de.boot(r0, r1, level=0.975)
                w = sum(r[2] for r in r0)
                if d >= 1 and lo > 0:
                    harm.append(name)
                print(f'  {name:20s} сырой {100 * sum(r[1] for r in r0) / w:5.1f} % · {100 * sum(r[1] for r in r1) / w:5.1f} % '
                      f'({d:+.1f} [{lo:+.1f}; {hi:+.1f}]) · при шуме {g} из {n} кусков', flush=True)
            d, lo, hi = de.boot(tot0, tot1)
            w = sum(r[2] for r in tot0)
            print(f'  все 21: сырой {100 * sum(r[1] for r in tot0) / w:.2f} % · {100 * sum(r[1] for r in tot1) / w:.2f} % '
                  f'({d:+.2f} [{lo:+.2f}; {hi:+.2f}])')
            print(f'  этап 2б: все вместе не хуже на 0,5 п.п. — {"да" if not (d >= 0.5 and lo > 0) else "НЕТ"}; ни одна запись '
                  f'не хуже на 1 п.п. — {"да" if not harm else "НЕТ: " + ", ".join(harm)}')


def cmd_build_rnnoise(a):
    d = os.path.join(MAIN, 'models', 'se-try', 'rnnoise')
    src = os.path.join(d, 'rnnoise-0.2')
    if not os.path.exists(src):
        subprocess.run(['tar', 'xzf', os.path.join(d, 'rnnoise-0.2.tar.gz'), '-C', d], check=True)
    b = os.path.join(d, 'build')
    os.makedirs(b, exist_ok=True)
    subprocess.run([os.path.join(src, 'configure'), '--disable-shared', '--quiet'], cwd=b, check=True)
    subprocess.run(['taskset', '-c', '0', 'make', '-s', '-j1'], cwd=b, check=True)
    print('собрано:', os.path.join(b, 'examples', 'rnnoise_demo'))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['turns', 'check', 'denoise', 'asr', 'score', 'build-rnnoise'])
    ap.add_argument('args', nargs='*')
    ap.add_argument('--set', default='live', choices=['live', 'room'])
    ap.add_argument('--prec', default='fp32', choices=['fp32', 'int8'])
    ap.add_argument('--level', type=float, default=0.975)
    ap.add_argument('--stage', type=int, default=0)
    a = ap.parse_args()
    if a.cmd in ('check', 'denoise'):
        a.model = a.args[0]
    if a.cmd == 'asr':
        a.arm = a.args[0]
    if a.cmd == 'score':
        a.arms = a.args
    {'turns': cmd_turns, 'check': cmd_check, 'denoise': cmd_denoise, 'asr': cmd_asr, 'score': cmd_score,
     'build-rnnoise': cmd_build_rnnoise}[a.cmd](a)


if __name__ == '__main__':
    main()
