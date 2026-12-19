#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Смеси для проверки правила «музыка» на свежем шуме (results/2026-11-07-cafe-gate.md, «Свежий шум на ПК —
критерии записаны до замера»): записи комнаты near-pt / near-ru плюс шум, которого правило ещё не слышало.

    .venv/bin/python -I tools/fresh_mix.py demand <папка с *_16k.zip / *_48k.zip DEMAND> data/noise/demand
        → <СРЕДА>.wav: первый канал, 16 кГц (48 кГц пересчитываются)
    .venv/bin/python -I tools/fresh_mix.py qut <qutnoisecafe.zip> <qutnoise.zip> data/noise/qut
        → <СЕССИЯ>.wav сценария CAFE QUT-NOISE: 10 минут левого канала, 16 кГц, отрезок — по разметке, как ниже
    .venv/bin/python -I tools/fresh_mix.py mix [условие …]
        → bench/air/rec/fr-<условие>-<язык> (не в git), папка записи как у tools/air_mix.py; без условий — все

Музыку готовит tools/fma_pick.py (data/noise/fma/music-NN.wav). Смешивание — vad_denoise_eval.mix: фон по кругу,
приведённый к RMS; два фона (кафе с музыкой) — подряд. Для pt фон DEMAND идёт с начала файла, для ru — со 150-й
секунды; отрезки музыки идут подряд, номера — по таблице критериев. QUT-NOISE (раздел «Гул в помещении на ПК»): для pt —
сессия 1, для ru — сессия 2. Отрезок — как в протоколе QUT-NOISE-TIMIT (code/getnoisydata.m), но не в случайном месте:
от начала основной части (метки start; нет разметки — от начала файла) пропустить 5 минут и взять 10 минут подряд; если
в них попадает плохой участок (метка со словом bad), начало сдвигается за его конец.
"""
import os
import shutil
import sys
import wave
import zipfile

import numpy as np
from scipy.signal import resample_poly

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(R, 'tools'))
import vad_denoise_eval as E  # noqa: E402

SR = 16000
REC = os.path.join(R, 'bench', 'air', 'rec')
NOISE = os.path.join(R, 'data', 'noise')
BASE = {'pt': 'near-pt', 'ru': 'near-ru'}
COPY = ('player.tsv', 'player.offset', 'listener.tsv', 'listener.offset')
# условие → [(источник, уровень RMS dBFS)]; источник — среда DEMAND или ('музыка', номера треков для pt, для ru)
MIXES = {
    'scafe': [('SCAFE', -38)],
    'meet': [('OMEETING', -38)],
    'square': [('SPSQUARE', -38)],
    'metro': [('TMETRO', -38)],
    'mus24': [(('music', range(1, 9), range(9, 17)), -24)],
    'mus40': [(('music', range(17, 25), range(25, 33)), -40)],
    'cafemus': [('SCAFE', -40), (('music', range(33, 41), range(41, 49)), -46)],
    # гул в помещении (QUT-NOISE CAFE): фудкорт и для сравнения уличное кафе, речь громче на 11–13 и на 5–7 дБ
    'food': [(('qut', 'CAFE-FOODCOURTB'), -38)],
    'food32': [(('qut', 'CAFE-FOODCOURTB'), -32)],
    'qcafe': [(('qut', 'CAFE-CAFE'), -38)],
    'qcafe32': [(('qut', 'CAFE-CAFE'), -32)],
}
QUT_SKIP, QUT_LEN = 300, 600     # с: пропуск от начала основной части (как в протоколе) и длина отрезка


def read(p):
    with wave.open(p) as w:
        assert w.getsampwidth() == 2 and w.getnchannels() == 1, p
        sr = w.getframerate()
        x = np.frombuffer(w.readframes(w.getnframes()), '<i2').astype(np.float32) / 32768
    return x, sr


def write(p, x):
    with wave.open(p, 'wb') as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes(np.round(np.clip(x, -1, 32767 / 32768) * 32768).astype('<i2').tobytes())


def demand(src, out):
    os.makedirs(out, exist_ok=True)
    for z in sorted(f for f in os.listdir(src) if f.endswith('.zip')):
        env = z.split('_')[0]
        with zipfile.ZipFile(os.path.join(src, z)) as zf:
            member = next(n for n in zf.namelist() if n.endswith('/ch01.wav'))
            tmp = os.path.join(out, env + '.tmp.wav')
            with zf.open(member) as f, open(tmp, 'wb') as g:
                shutil.copyfileobj(f, g)
        x, sr = read(tmp)
        os.remove(tmp)
        if sr != SR:
            assert sr % SR == 0, (env, sr)
            x = resample_poly(x.astype(np.float64), 1, sr // SR).astype(np.float32)
        write(os.path.join(out, env + '.wav'), x)
        print(f'{env}: {member}, {sr} Гц → {SR}, {len(x) / SR:.0f} с, RMS {10 * np.log10(np.mean(x.astype(np.float64) ** 2)):.1f} dBFS')


def qut_labels(text):
    """Разметка сессии QUT-NOISE (code/getlabels.m): «начало конец метка» в секундах по строке."""
    rows = []
    for line in text.splitlines():
        p = line.split(None, 2)
        if len(p) >= 2:
            rows.append((float(p[0]), float(p[1]), p[2].strip() if len(p) > 2 else ''))
    return rows


def qut_window(rows):
    """Начало 10-минутного отрезка: начало основной части + 5 минут, за концы задетых плохих участков; и конец основной."""
    st = [min(r[0], r[1]) for r in rows if r[2] == 'start']
    fin = [max(r[0], r[1]) for r in rows if r[2] == 'finish']
    bad = [(r[0], r[1]) for r in rows if 'bad' in r[2]]
    a = (min(st) if st else 0.0) + QUT_SKIP
    while True:
        hit = [b for b in bad if a < b[1] and a + QUT_LEN > b[0]]
        if not hit:
            break
        a = max(b[1] for b in hit)
    end = max(fin) if fin else None
    assert end is None or a + QUT_LEN <= end, ('отрезок не помещается в основную часть', a, end)
    return a, end, bad, bool(st)


def qut(cafe_zip, base_zip, out):
    os.makedirs(out, exist_ok=True)
    notes = []
    with zipfile.ZipFile(cafe_zip) as zc, zipfile.ZipFile(base_zip) as zb:
        labs = {}
        for z in (zb, zc):
            for n in z.namelist():
                if n.endswith('.lab.txt'):
                    labs[os.path.basename(n)[:-len('.lab.txt')]] = (z, n)
        wavs = {os.path.basename(n)[:-4]: n for n in zc.namelist()
                if n.lower().endswith('.wav') and os.path.basename(n).startswith('CAFE-')}
        for sess in sorted(wavs):
            z, n = labs.get(sess, (None, None))
            rows = qut_labels(z.read(n).decode('utf-8', 'replace')) if z else []
            a, end, bad, have_start = qut_window(rows)
            with zc.open(wavs[sess]) as f, wave.open(f) as w:
                sr, ch, sw = w.getframerate(), w.getnchannels(), w.getsampwidth()
                assert sw in (2, 3) and sr % SR == 0, (sess, sr, sw)     # CAFE-FOODCOURTB-2 — 24 бита, остальные — 16
                w.setpos(int(round(a * sr)))
                raw = w.readframes(int(QUT_LEN * sr))
                total = w.getnframes() / sr
            if sw == 2:
                y = np.frombuffer(raw, '<i2').reshape(-1, ch)[:, 0].astype(np.float64) / 32768
            else:
                b = np.frombuffer(raw, np.uint8).reshape(-1, ch, 3)[:, 0, :].astype(np.int32)
                v = b[:, 0] | (b[:, 1] << 8) | (b[:, 2] << 16)
                y = np.where(v & 0x800000, v - 0x1000000, v).astype(np.float64) / 8388608
            assert len(y) == QUT_LEN * sr, (sess, len(y))
            x = resample_poly(y, 1, sr // SR).astype(np.float32)
            write(os.path.join(out, sess + '.wav'), x)
            lvl = 10 * np.log10(np.mean(x.astype(np.float64) ** 2))
            line = (f'{sess}: {wavs[sess]}, {sr} Гц, {8 * sw} бит, каналов {ch}, длина {total / 60:.1f} мин; разметка '
                    f'{"нет" if not z else n}; основная часть с {a - QUT_SKIP:.1f} с' + ('' if have_start else ' (нет метки start — от начала)')
                    + (f' до {end:.1f} с' if end else '') + f', плохих участков {len(bad)}; взято {a:.1f}–{a + QUT_LEN:.1f} с, '
                    f'левый канал → {SR} Гц, RMS {lvl:.1f} dBFS')
            print(line)
            notes.append(line)
    return notes


def noise_for(src, lang):
    if isinstance(src, tuple) and src[0] == 'qut':
        sess = f'{src[1]}-{1 if lang == "pt" else 2}'
        x, sr = read(os.path.join(NOISE, 'qut', sess + '.wav'))
        assert sr == SR
        return x, f'QUT-NOISE {sess}'
    if isinstance(src, tuple):
        nums = src[1] if lang == 'pt' else src[2]
        return np.concatenate([read(os.path.join(NOISE, 'fma', f'music-{k:02d}.wav'))[0] for k in nums]), \
            'музыка FMA, треки %d–%d' % (nums[0], nums[-1])
    x, sr = read(os.path.join(NOISE, 'demand', src + '.wav'))
    assert sr == SR
    if lang == 'ru':
        x = np.roll(x, -150 * SR)
    return x, 'DEMAND %s%s' % (src, ' со 150 с' if lang == 'ru' else '')


def mix(only=()):
    for cond, layers in MIXES.items():
        if only and cond not in only:
            continue
        for lang, base in BASE.items():
            x, _, _ = E.load_rec(base)
            y, desc = x, []
            for src, level in layers:
                n, d = noise_for(src, lang)
                y = E.mix(y, n, level)
                desc.append(f'{d} {level} dBFS')
            name = f'fr-{cond}-{lang}'
            dst = os.path.join(REC, name)
            os.makedirs(dst, exist_ok=True)
            write(os.path.join(dst, 'room.wav'), y)
            for f in COPY:
                shutil.copyfile(os.path.join(REC, base, f), os.path.join(dst, f))
            with open(os.path.join(dst, 'rec.txt'), 'w', encoding='utf-8') as f:
                f.write(f'смесь: {base} + ' + ' + '.join(desc) + ' (по кругу, к RMS) — tools/fresh_mix.py, '
                        'проверка на свежем шуме 14.11, results/2026-11-07-cafe-gate.md\n')
            clip = float(np.mean(np.abs(y) >= 0.999)) * 100
            print(f'{name}: {" + ".join(desc)}, {len(y) / SR / 60:.1f} мин' + (f', упёрлось в край {clip:.3f} %' if clip else ''))


if __name__ == '__main__':
    if sys.argv[1] == 'demand':
        demand(sys.argv[2], sys.argv[3])
    elif sys.argv[1] == 'qut':
        qut(sys.argv[2], sys.argv[3], sys.argv[4])
    elif sys.argv[1] == 'mix':
        unknown = [c for c in sys.argv[2:] if c not in MIXES]
        if unknown:
            sys.exit('нет таких условий: ' + ', '.join(unknown))
        mix(sys.argv[2:])
    else:
        sys.exit(__doc__)
