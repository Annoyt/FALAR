#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 18 results/2026-10-27-asr-confidence.md: третий распознаватель для живых частей — рассудить, кто расходится с
эталоном владельца, приложение или сам эталон. Whisper-large-v3-turbo на видеокарте ПК, как в шаге 15: fp16, луч 5,
язык pt; по репликам части, по их времени в звуке части. Реплика длиннее 29 с режется в самой тихой точке средней
трети. Срыв (правило шага 15): ответ длиннее текста приложения вдвое плюс 5 слов или zlib сжимает его сильнее 2,4.
Выход — рядом с указателем: …-частьN.whisper.tsv (n, текст, срыв, секунд); можно прервать и продолжить. Данные —
разговоры владельца: только private/.

    ~/tools/venv-comet-gpu/bin/python -I tools/live_whisper.py <указатель части …-частьN.tsv> [--model DIR]
"""
import argparse
import os
import subprocess
import time
import zlib

import numpy as np

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODEL = os.path.join(R, 'models', 'whisper-large-v3-turbo')
SR, MAXS = 16000, 29.0


def load_audio(path):
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-f', 'f32le', '-ac', '1', '-ar', str(SR), '-'],
                         check=True, capture_output=True).stdout
    return np.frombuffer(raw, np.float32)


def pieces(a):
    """Не длиннее MAXS: рез в самой тихой десятой доле секунды средней трети, пока не уложится."""
    if len(a) <= MAXS * SR:
        return [a]
    win = SR // 10
    lo, hi = len(a) // 3, 2 * len(a) // 3
    starts = range(lo, hi - win, win // 2)
    cut = min(starts, key=lambda i: float(np.mean(a[i:i + win] ** 2))) + win // 2
    return pieces(a[:cut]) + pieces(a[cut:])


def is_loop(text, app):
    if len(text.split()) > 2 * len(app.split()) + 5:
        return True
    b = text.encode('utf-8')
    return bool(b) and len(b) / len(zlib.compress(b)) > 2.4


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('index')
    ap.add_argument('--model', default=MODEL)
    ap.add_argument('--beams', type=int, default=5)
    a = ap.parse_args()
    out = a.index[:-4] + '.whisper.tsv'
    rows = [r.split('\t') for r in open(a.index, encoding='utf-8').read().rstrip('\n').split('\n')[1:]]
    done = set()
    if os.path.exists(out):
        done = {ln.split('\t')[0] for ln in open(out, encoding='utf-8').read().split('\n')[1:] if ln}
    else:
        open(out, 'w', encoding='utf-8').write('n\twhisper\tсрыв\tсек\n')
    todo = [r for r in rows if r[0] not in done]
    if not todo:
        print('уже готово')
        return
    import torch
    from transformers import WhisperForConditionalGeneration, WhisperProcessor
    torch.set_num_threads(1)
    proc = WhisperProcessor.from_pretrained(a.model)
    model = WhisperForConditionalGeneration.from_pretrained(a.model, torch_dtype=torch.float16).to('cuda').eval()
    x = load_audio(a.index[:-4] + '.flac')
    t_all, loops = time.time(), 0
    with open(out, 'a', encoding='utf-8') as f:
        for k, r in enumerate(todo):
            t0, texts = time.time(), []
            for p in pieces(x[int(float(r[1]) * SR):int(float(r[2]) * SR)]):
                feats = proc(p, sampling_rate=SR, return_tensors='pt').input_features.to('cuda', torch.float16)
                with torch.no_grad():
                    ids = model.generate(feats, language='portuguese', task='transcribe', num_beams=a.beams,
                                         max_new_tokens=200)
                texts.append(proc.batch_decode(ids, skip_special_tokens=True)[0].strip())
            text = ' '.join(t for t in texts if t).replace('\t', ' ').replace('\n', ' ')
            lp = is_loop(text, r[8])
            loops += lp
            f.write(f'{r[0]}\t{text}\t{int(lp)}\t{time.time() - t0:.2f}\n')
            f.flush()
            if k % 50 == 49:
                print(f'{k + 1}/{len(todo)}', flush=True)
    print(f'готово: реплик {len(todo)}, срывов {loops}, {time.time() - t_all:.0f} с на видеокарте', flush=True)


if __name__ == '__main__':
    main()
