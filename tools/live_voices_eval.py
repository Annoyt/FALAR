#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 18, пункт 4 results/2026-10-27-asr-confidence.md: кто говорит — номера голосов на живых разговорах против
говорящих эталона владельца. Тем же кодом, что замер 05.11 (tools/voices_policy_eval.py ветки voices-public,
.worktrees/voicefix): отпечатки CAM++ на видеокарте, правило B (чужой, но чёткий — от 12 дБ), П3 (слепки растут все),
номер со 2-й фразы. Разговор идёт лентой, по порядку реплик; номера сверяются с говорящим эталона (большинство слов
блока сверки, tools/live_ref_compare.py) — по каждому разговору и куску эталона: верно, лишний номер, номер другого,
без номера. Рядом: какие реплики правило B не пустило бы в перевод — «каша» это или речь.

Набор — каталог частей, номера частей и (необязательно) предел в минутах: private/work/long:1:25.35 private/work/long25:1-8.

    embed  отпечатки и «чёткость» реплик — на видеокарте (владелец 01.11: «запускай только на гпу»):
        V=~/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
        LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib PYTHONPATH=~/tools/ort-gpu-pkg ~/tools/venv-comet-gpu/bin/python \\
            tools/live_voices_eval.py embed <наборы>        (без -I: onnxruntime-gpu берётся из PYTHONPATH)
    score  taskset -c 0 .venv/bin/python -I tools/live_voices_eval.py score <наборы>

Отпечатки голосов — биометрия людей из разговоров владельца: только в private/ (…-частьN.voices.npz рядом с указателем).
В вывод — только числа.
"""
import collections
import os
import re
import subprocess
import sys

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAIN = os.path.dirname(os.path.dirname(R)) if os.path.basename(os.path.dirname(R)) == '.worktrees' else R
VPE = os.path.join(MAIN, '.worktrees', 'voicefix', 'tools')        # тот же код, что замер 05.11
MODEL = os.path.join(MAIN, 'models', 'speaker', '3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx')
SR = 16000
STARTS = ('кнопку никто не нажимал', 'кнопкой говорил собеседник')
TRY = os.path.join(MAIN, 'models', 'speaker-try')           # шаг 19: другие отпечатки того же семейства 3D-Speaker
MODELS = {'adv': '3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx',
          'eres2net': '3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx',
          'eres2netv2': '3dspeaker_speech_eres2netv2_sv_zh-cn_16k-common.onnx'}
NAMES = {'cam': 'CAM++ VoxCeleb (сейчас)', 'adv': 'CAM++ zh+en advanced', 'eres2net': 'ERes2Net VoxCeleb',
         'eres2netv2': 'ERes2NetV2 common'}


def sets(args):
    """«каталог:1-8[:25.35]» → [(каталог, номер части, предел в с)]."""
    out = []
    for a in args:
        d, parts, *lim = a.split(':')
        until = float(lim[0]) * 60 if lim else 1e12
        for p in parts.split(','):
            lo, _, hi = p.partition('-')
            for k in range(int(lo), int(hi or lo) + 1):
                idx = next((os.path.join(d, f) for f in sorted(os.listdir(d))
                            if re.search(rf'-часть{k}\.tsv$', f) and os.path.exists(os.path.join(d, f[:-4] + '.flac'))), None)
                if idx: out.append((idx, k, until))
    return out


def read_tsv(path):
    head, *rows = open(path, encoding='utf-8').read().rstrip('\n').split('\n')
    h = head.split('\t')
    return [dict(zip(h, r.split('\t'))) for r in rows]


def load_audio(path):
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-f', 'f32le', '-ac', '1', '-ar', str(SR), '-'],
                         check=True, capture_output=True).stdout
    return np.frombuffer(raw, np.float32)


def embed(args):
    sys.path.insert(0, VPE)
    import onnxruntime as ort
    import voiceprint_ref as vp
    import voices_policy_eval as vpe
    so = ort.SessionOptions(); so.log_severity_level = 3
    sess = ort.InferenceSession(MODEL, so, providers=['CUDAExecutionProvider', 'CPUExecutionProvider'])
    print('отпечаток на', sess.get_providers()[0], flush=True)
    for idx, k, until in sets(args):
        out = idx[:-4] + '.voices.npz'
        if os.path.exists(out):
            continue
        rows = [r for r in read_tsv(idx) if float(r['начало_с']) < until]
        x = load_audio(idx[:-4] + '.flac')
        E, S, D = [], [], []
        for r in rows:
            a = x[int(float(r['начало_с']) * SR):int(float(r['конец_с']) * SR)]
            f = vp.fbank(a) if len(a) >= vpe.MIN_S * SR else np.zeros((0, 80), np.float32)
            if len(f):
                e = sess.run(None, {'x': f[None]})[0][0].astype(np.float64); e /= np.linalg.norm(e)
            else:
                e = np.zeros(512)
            E.append(e.astype(np.float32)); S.append(vpe.snr_db(a)); D.append(len(a) / SR)
        np.savez(out + '.tmp.npz', n=np.array([r['n'] for r in rows]), e=np.array(E), snr=np.array(S), dur=np.array(D))
        os.replace(out + '.tmp.npz', out)
        print(f'{os.path.basename(idx)}: реплик {len(rows)}', flush=True)


def embed2(args):
    """Шаг 19: отпечатки тех же реплик другими моделями — признаки один раз, в каждую модель (вход у всех одинаковый)."""
    sys.path.insert(0, VPE)
    import onnxruntime as ort
    import voiceprint_ref as vp
    import voices_policy_eval as vpe
    so = ort.SessionOptions(); so.log_severity_level = 3
    sess = {t: ort.InferenceSession(os.path.join(TRY, f), so, providers=['CUDAExecutionProvider', 'CPUExecutionProvider'])
            for t, f in MODELS.items()}
    print('отпечатки на', next(iter(sess.values())).get_providers()[0], flush=True)
    for idx, k, until in sets(args):
        outs = {t: idx[:-4] + f'.voices-{t}.npz' for t in MODELS}
        if all(os.path.exists(o) for o in outs.values()):
            continue
        rows = [r for r in read_tsv(idx) if float(r['начало_с']) < until]
        x = load_audio(idx[:-4] + '.flac')
        E = {t: [] for t in MODELS}
        for r in rows:
            a = x[int(float(r['начало_с']) * SR):int(float(r['конец_с']) * SR)]
            f = vp.fbank(a) if len(a) >= vpe.MIN_S * SR else None
            for t, ss in sess.items():
                if f is None or not len(f):
                    E[t].append(np.zeros(192, np.float32)); continue
                e = ss.run(None, {'x': f[None]})[0][0].astype(np.float64)
                E[t].append((e / np.linalg.norm(e)).astype(np.float32))
        for t in MODELS:
            np.savez(outs[t] + '.tmp.npz', n=np.array([r['n'] for r in rows]), e=np.array(E[t]))
            os.replace(outs[t] + '.tmp.npz', outs[t])
        print(f'{os.path.basename(idx)}: реплик {len(rows)}', flush=True)


def turns(args):
    """Все реплики наборов по порядку: что сказало приложение, отпечаток, чёткость, говорящий эталона, «каша», слой."""
    sys.path.insert(0, os.path.join(R, 'tools'))
    from live_ref_compare import norm
    out = {}
    for idx, k, until in sets(args):
        cmp = read_tsv(idx[:-4] + '.compare.tsv')
        z = np.load(idx[:-4] + '.voices.npz')
        emb = {n: (e, s) for n, e, s in zip(z['n'], z['e'], z['snr'])}
        block = None
        for r in cmp:
            if float(r['начало']) >= until or r['n'] not in emb:
                continue
            if r['эталон'] != '(в блоке выше)': block = r
            kind = block['вид']
            w = block['расхождение']
            e, snr = emb[r['n']]
            out[int(r['n'])] = dict(
                n=int(r['n']), chat=r['разговор'], piece=(os.path.basename(os.path.dirname(idx)), k),
                words=len(norm(r['приложение'])), e=e if np.any(e) else None, snr=float(snr),
                who=(r['говорящий_эталона'].strip().lower() or None) if not kind.startswith(('нет в', 'вне')) else None,
                kasha=None if w == '' else float(w) >= 50, layer=r.get('слой', ''), kind=kind,
                share=float(r.get('доля_говорящего') or 0))
    return [out[n] for n in sorted(out)]


def score(args):
    sys.path.insert(0, VPE)
    import voices_policy_eval as vpe
    rows = turns(args)
    chats = collections.OrderedDict()
    for r in rows: chats.setdefault(r['chat'], []).append(r)
    print(f'реплик {len(rows)}, разговоров {len(chats)}, с говорящим эталона {sum(r["who"] is not None for r in rows)}, '
          f'с отпечатком (от {vpe.MIN_S} с) {sum(r["e"] is not None for r in rows)}, чётких (от {vpe.CLEAR} дБ) '
          f'{sum(r["snr"] >= vpe.CLEAR for r in rows)}')
    for st in STARTS:
        C, B, G = collections.Counter(), collections.Counter(), collections.defaultdict(collections.Counter)
        for chat, rs in chats.items():
            pw, enr = [], set()
            if st == STARTS[1]:
                cnt = collections.Counter(r['who'] for r in rs if r['who'])
                if not cnt: continue
                me = cnt.most_common(1)[0][0]
                mine = [r for r in rs if r['who'] == me and r['e'] is not None][:vpe.ENR]
                pw = [r['e'].astype(np.float64) for r in mine]; enr = {r['n'] for r in mine}
            tape = [r for r in rs if r['n'] not in enr]
            labs, vs = vpe.label_run(tape, pw, vpe.RULES[2], None)
            labs, _ = vpe.tentative(labs, st == STARTS[1])
            for piece in sorted({r['piece'] for r in tape}):        # говорящие эталона сверяются в пределах куска
                sub = [(r, l) for r, l in zip(tape, labs) if r['piece'] == piece]
                vpe.label_counts(C, [r for r, _ in sub], [l for _, l in sub], vs if piece == tape[-1]['piece'] else [])
                people = len({r['who'] for r, _ in sub if r['who']})   # сколько людей у эталона в этом куске разговора
                vpe.label_counts(G['двое и меньше' if people <= 2 else 'трое–пятеро' if people <= 5 else 'шестеро и больше'],
                                 [r for r, _ in sub], [l for _, l in sub], [])
            for r, l in zip(tape, labs):                             # что пропускает правило B
                if not r['words']: continue
                acc = 'принято' if l is not None else 'не принято'
                B[(acc, 'реплик')] += 1; B[(acc, 'слов')] += r['words']
                if r['kasha'] is not None: B[(acc, 'сверено')] += 1; B[(acc, 'каша')] += r['kasha']
                lg = r['layer'] or ('русская речь' if r['kind'] == 'русская речь' else 'без слоя')
                B[(acc, 'слой', lg)] += 1
        n = max(1, C['ok'] + C['extra'] + C['other'] + C['none'])
        print(f"\n{st}: верно {100 * C['ok'] / n:.1f} % · лишний номер {100 * C['extra'] / n:.1f} % · номер другого "
              f"{100 * C['other'] / n:.1f} % · без номера {100 * C['none'] / n:.1f} % (из {n} реплик с номером или без) · "
              f"номеров {C['voices']}, людей с номером {C['people']}, номеров фона {C['bg_voices']}, кусков разговоров {C['recs']}")
        for g in ('двое и меньше', 'трое–пятеро', 'шестеро и больше'):
            c = G[g]; m = max(1, c['ok'] + c['extra'] + c['other'] + c['none'])
            if c['recs']:
                print(f"  {g} людей у эталона ({c['recs']} кусков разговоров, {m} реплик): верно {100 * c['ok'] / m:.0f} % · "
                      f"лишний {100 * c['extra'] / m:.0f} % · другого {100 * c['other'] / m:.0f} % · без номера {100 * c['none'] / m:.0f} %")
        tot = B[('принято', 'реплик')] + B[('не принято', 'реплик')]
        for acc in ('принято', 'не принято'):
            lay = sorted(((k[2], v) for k, v in B.items() if k[0] == acc and k[1] == 'слой'), key=lambda x: -x[1])
            print(f"  {acc}: реплик {B[(acc, 'реплик')]} ({100 * B[(acc, 'реплик')] / max(1, tot):.0f} %), слов приложения "
                  f"{B[(acc, 'слов')]} · «каша» {100 * B[(acc, 'каша')] / max(1, B[(acc, 'сверено')]):.0f} % из "
                  f"{B[(acc, 'сверено')]} сверенных · слои: " + ', '.join(f'{k} {v}' for k, v in lay))

    # потолок и похожесть — как after() замера 05.11: все принятые куски куска разговора разом, средней связью
    subsets = collections.OrderedDict()
    for chat, rs in chats.items():
        labs0, _ = vpe.label_run(rs, [], vpe.RULES[0], None)
        for r, l in zip(rs, labs0):
            if l: subsets.setdefault((chat, r['piece']), []).append(r)
    for t in (0.25, 0.30, 0.35):
        c = collections.Counter()
        for key, rs in subsets.items():
            lab = vpe.agglo(np.array([r['e'] for r in rs]), t)
            vpe.label_counts(c, rs, [int(x) for x in lab], sorted(set(int(x) for x in lab)))
        n = max(1, c['ok'] + c['extra'] + c['other'] + c['none'])
        print(f"потолок, порог слияния {t:.2f}: верно {100 * c['ok'] / n:.1f} % · лишний номер {100 * c['extra'] / n:.1f} % · "
              f"номер другого {100 * c['other'] / n:.1f} % · номеров {c['voices']}, людей {c['people']}")
    clean = lambda r: r['share'] >= 0.9 and r['layer'].startswith(('передний', 'громко', 'средне'))
    for title, ok in (('все реплики', lambda r: True), ('чистые: один говорящий (от 90 % слов), передний план', clean)):
        same, diff = [], []
        for key, rs in subsets.items():
            rs = [r for r in rs if r['who'] and r['e'] is not None and ok(r)]
            if len(rs) < 2: continue
            E = np.array([r['e'] for r in rs]); S = E @ E.T
            for i in range(len(rs)):
                for j in range(i + 1, len(rs)):
                    (same if rs[i]['who'] == rs[j]['who'] else diff).append(S[i, j])
        same, diff = np.array(same), np.array(diff)
        if not len(same) or not len(diff): continue
        rk = np.concatenate([same, diff]).argsort().argsort() + 1
        auc = (rk[:len(same)].sum() - len(same) * (len(same) + 1) / 2) / (len(same) * len(diff))
        print(f'похожесть двух реплик, {title}: AUC {auc:.3f}; один человек — медиана {np.median(same):.2f}, проходит '
              f'0,38 в {100 * np.mean(same >= 0.38):.0f} %; разные — медиана {np.median(diff):.2f}, проходят 0,38 в '
              f'{100 * np.mean(diff >= 0.38):.1f} % (пар {len(same)} и {len(diff)})')



def auc(same, diff):
    if not len(same) or not len(diff): return float('nan')
    rk = np.concatenate([same, diff]).argsort().argsort() + 1
    return (rk[:len(same)].sum() - len(same) * (len(same) + 1) / 2) / (len(same) * len(diff))


def models(args):
    """Шаг 19: модели и сочетания — AUC похожести пар на чистых репликах (бутстрэп по кускам разговоров против нынешней
    CAM++), затем лента номеров при пороге, сдвинутом к той же доле проходящих разных людей, что у CAM++ при 0,38."""
    sys.path.insert(0, VPE)
    import voices_policy_eval as vpe
    rows = turns(args)
    emb = {'cam': {r['n']: r['e'] for r in rows}}
    for t in MODELS:
        emb[t] = {}
        for idx, k, until in sets(args):
            z = np.load(idx[:-4] + f'.voices-{t}.npz')
            for n, e in zip(z['n'], z['e']): emb[t][int(n)] = e if np.any(e) else None
    singles = ['cam'] + list(MODELS)
    combos = [c for m in (2, 3, 4) for c in __import__('itertools').combinations(singles, m)]
    variants = [(t,) for t in singles] + combos

    def vec(v, n):                                               # сочетание: косинус = среднее косинусов моделей
        parts = [emb[t][n] for t in v]
        if any(p is None for p in parts): return None
        return np.concatenate([p.astype(np.float64) / np.sqrt(len(v)) for p in parts])
    clean = lambda r: r['share'] >= 0.9 and r['layer'].startswith(('передний', 'громко', 'средне'))
    pieces = collections.OrderedDict()
    for r in rows:
        if r['who'] and r['e'] is not None: pieces.setdefault((r['chat'], r['piece']), []).append(r)
    pair = {}                                                    # вариант → [(same, diff) по кускам] для всех и чистых
    for v in variants:
        pair[v] = {'все': [], 'чистые': []}
        for key, rs in pieces.items():
            for title, ok in (('все', lambda r: True), ('чистые', clean)):
                q = [r for r in rs if ok(r)]
                if len(q) < 2: pair[v][title].append((np.zeros(0), np.zeros(0))); continue
                E = np.array([vec(v, r['n']) for r in q]); S = E @ E.T
                iu = np.triu_indices(len(q), 1)
                w = np.array([r['who'] for r in q])
                same = (w[:, None] == w[None, :])[iu]
                pair[v][title].append((S[iu][same], S[iu][~same]))
    rng = np.random.default_rng(1)
    B = rng.integers(0, len(pieces), (1000, len(pieces)))
    base = ('cam',)
    def pooled(v, title, sel):
        ss = [pair[v][title][i] for i in sel]
        return auc(np.concatenate([a for a, _ in ss]), np.concatenate([b for _, b in ss]))
    allsel = np.arange(len(pieces))
    boot_base = np.array([pooled(base, 'чистые', b) for b in B])
    cam_all = np.concatenate([b for _, b in pair[base]['все']])
    far = np.mean(cam_all >= 0.38)                               # доля разных людей, проходящих 0,38 у CAM++
    print(f'кусков разговоров {len(pieces)}; у CAM++ разные люди проходят 0,38 в {100 * far:.1f} % пар — к этой доле '
          f'сдвигается порог остальных')
    print('| вариант | МБ | AUC чистые | разница с CAM++ [95 %] | AUC все | порог | верно | номер другого | лишний | без номера |')
    print('|---|---|---|---|---|---|---|---|---|---|')
    size = {'cam': 29.6, 'adv': 28.3, 'eres2net': 26.5, 'eres2netv2': 71.4}
    hear0 = vpe.hear
    for v in variants:
        a_clean, a_all = pooled(v, 'чистые', allsel), pooled(v, 'все', allsel)
        d = np.array([pooled(v, 'чистые', b) for b in B]) - boot_base
        lo, hi = np.percentile(d, [2.5, 97.5])
        diff_all = np.concatenate([b for _, b in pair[v]['все']])
        thr = float(np.quantile(diff_all, 1 - far))              # та же доля проходящих разных людей
        vpe.hear = lambda k, s=thr - 0.38: hear0(k) + s
        C = collections.Counter()
        chats = collections.OrderedDict()
        for r in rows: chats.setdefault(r['chat'], []).append(dict(r, e=vec(v, r['n'])))
        for chat, rs in chats.items():
            labs, vs = vpe.label_run(rs, [], vpe.RULES[2], None)
            labs, _ = vpe.tentative(labs, False)
            for piece in sorted({r['piece'] for r in rs}):
                sub = [(r, l) for r, l in zip(rs, labs) if r['piece'] == piece]
                vpe.label_counts(C, [r for r, _ in sub], [l for _, l in sub], [])
        vpe.hear = hear0
        m = max(1, C['ok'] + C['extra'] + C['other'] + C['none'])
        name = ' + '.join(NAMES[t] for t in v)
        print(f"| {name} | {sum(size[t] for t in v):.0f} | {a_clean:.3f} | {a_clean - pooled(base, 'чистые', allsel):+.3f} "
              f"[{lo:+.3f}; {hi:+.3f}] | {a_all:.3f} | {thr:.2f} | {100 * C['ok'] / m:.1f} % | {100 * C['other'] / m:.1f} % | "
              f"{100 * C['extra'] / m:.1f} % | {100 * C['none'] / m:.1f} % |", flush=True)


if __name__ == '__main__':
    {'embed': embed, 'embed2': embed2, 'score': score, 'models': models}[sys.argv[1]](sys.argv[2:])
