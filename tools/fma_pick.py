#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Музыка для проверки на свежем шуме (results/2026-11-07-cafe-gate.md, «Свежий шум на ПК»): треки из одной части
набора Free Music Archive (benjamin-paine/free-music-archive-commercial-16khz-full, parquet) — по правилу, записанному
до замера.

Треки под CC и общественным достоянием (без «FMA Sound Recording Common Law»), не короче 90 с, в порядке
перемешивания с seed 14; от каждого — 60 с из середины, приведённые к одной громкости (RMS −20 dBFS), края — по 50 мс
плавно. Выход: <выход>/music-NN.wav (16 кГц, моно) и <выход>/tracks.tsv — откуда каждый (название, автор, альбом,
лицензия, адрес, исходный уровень отрезка) — для атрибуции CC BY.

Читает скачанный файл, поэтому запускается так (pyarrow есть в venv-nemo; -I — не подхватывать модули из чужих папок):
    ~/tools/venv-nemo/bin/python -I tools/fma_pick.py <часть.parquet> data/noise/fma [--n 48]
"""
import argparse
import os
import random
import subprocess
import sys
import wave

import numpy as np
import pyarrow.parquet as pq

SR = 16000
LICENSES = ['CC-BY 1.0', 'CC-BY 2.0', 'CC-BY 2.5', 'CC-BY 3.0', 'CC-BY 4.0', 'CC-Sampling+ 1.0', 'CC0 1.0',
            'FMA Sound Recording Common Law', 'Free Art License', 'Public Domain Mark 1.0']
EXCLUDE = 'FMA Sound Recording Common Law'


def decode(data):
    r = subprocess.run(['ffmpeg', '-v', 'error', '-i', 'pipe:0', '-f', 's16le', '-ac', '1', '-ar', str(SR), 'pipe:1'],
                       input=data, capture_output=True)
    if r.returncode != 0:
        return None
    return np.frombuffer(r.stdout, '<i2').astype(np.float32) / 32768


def write(p, x):
    with wave.open(p, 'wb') as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes(np.round(np.clip(x, -1, 32767 / 32768) * 32768).astype('<i2').tobytes())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('parquet')
    ap.add_argument('out')
    ap.add_argument('--n', type=int, default=48)
    ap.add_argument('--seed', type=int, default=14)
    ap.add_argument('--min', type=float, default=90.0, help='не короче, с')
    ap.add_argument('--sec', type=float, default=60.0, help='отрезок из середины, с')
    a = ap.parse_args()
    t = pq.read_table(a.parquet, columns=['title', 'url', 'artist', 'album_title', 'license'])
    meta = t.to_pylist()
    lic = [LICENSES[m['license']] if isinstance(m['license'], int) else str(m['license']) for m in meta]
    order = [i for i in range(len(meta)) if lic[i] != EXCLUDE]
    random.Random(a.seed).shuffle(order)
    print(f'треков в части {len(meta)}, под CC и PD {len(order)}', file=sys.stderr)
    audio = pq.read_table(a.parquet, columns=['audio']).column('audio')   # ~0,5 ГБ: сжатый звук, в память целиком

    def audio_bytes(i):
        v = audio[i].as_py()
        return v['bytes'] if isinstance(v, dict) else v
    os.makedirs(a.out, exist_ok=True)
    rows, short, bad = [], 0, 0
    fade = int(0.05 * SR)
    ramp = np.linspace(0, 1, fade, dtype=np.float32)
    for i in order:
        if len(rows) == a.n:
            break
        x = decode(audio_bytes(i))
        if x is None or len(x) == 0:
            bad += 1; continue
        if len(x) < a.min * SR:
            short += 1; continue
        n = int(a.sec * SR)
        st = (len(x) - n) // 2
        y = x[st:st + n].astype(np.float64)
        lvl = 10 * np.log10(np.mean(y ** 2) + 1e-12)
        y *= 10 ** ((-20 - lvl) / 20)
        y = y.astype(np.float32)
        y[:fade] *= ramp; y[-fade:] *= ramp[::-1]
        k = len(rows) + 1
        write(os.path.join(a.out, f'music-{k:02d}.wav'), y)
        m = meta[i]
        rows.append([f'music-{k:02d}', str(i), m['title'] or '', m['artist'] or '', m['album_title'] or '', lic[i],
                     m['url'] or '', f'{len(x) / SR:.0f}', f'{lvl:.1f}'])
    with open(os.path.join(a.out, 'tracks.tsv'), 'w', encoding='utf-8') as f:
        f.write('файл\tстрока\tназвание\tавтор\tальбом\tлицензия\tадрес\tдлина_с\tуровень_отрезка_dBFS\n')
        for r in rows:
            f.write('\t'.join(c.replace('\t', ' ').replace('\n', ' ') for c in r) + '\n')
    print(f'взято {len(rows)}, коротких пропущено {short}, не прочитано {bad}', file=sys.stderr)


if __name__ == '__main__':
    main()
