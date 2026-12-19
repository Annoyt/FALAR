#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Длинный файл из живого звука собеседников («Хранить звук собеседников») — для эталонного распознавателя владельца
(08.11: «сформируй файл длинное аудио я запихаю его в эталонный распознователь с восстановлением фразы»).

Реплики идут по порядку: разговоры — по времени первой реплики, внутри разговора — по метке at. Между репликами 1,5 с
тишины, между разговорами 3 с. Рядом — указатель: где в файле реплика, что распознало и перевело приложение; по нему
ответ эталона сверяется с репликами. Тестовые разговоры («ТЕСТ…»), реплики стенда и снимки — не берутся.
Данные — разговоры владельца: файлы пишутся только в private/, в вывод идут только числа.

    python3 -I tools/live_long_audio.py <каталог с chats/ и audio/> <выход без расширения>
      → <выход>.flac (16 кГц, моно, без потерь), <выход>.tsv (указатель)
"""
import glob
import json
import os
import subprocess
import sys
import wave

SR, GAP_TURN, GAP_CHAT = 16000, 1.5, 3.0


def decode(path):
    r = subprocess.run(['ffmpeg', '-v', 'error', '-i', path, '-f', 's16le', '-ac', '1', '-ar', str(SR), '-'],
                       capture_output=True, check=True)
    return r.stdout


def main():
    src, out = sys.argv[1], sys.argv[2]
    chats, skipped = [], {'тестовый разговор': 0, 'стенд': 0, 'нет файла': 0, 'не расшифровался': 0}
    for f in glob.glob(os.path.join(src, 'chats', '*.json')):
        o = json.load(open(f, encoding='utf-8'))
        turns = [x for x in o.get('turns', []) if x.get('audio')]
        if not turns:
            continue
        if o.get('name', '').startswith('ТЕСТ'):
            skipped['тестовый разговор'] += len(turns); continue
        keep = []
        for x in turns:
            if x.get('stand') == 1 or 'photo' in x:
                skipped['стенд'] += 1; continue
            keep.append(x)
        if keep:
            chats.append((min(x.get('at', 0) for x in keep), o.get('id', os.path.basename(f)[:-5]), o.get('name', ''), sorted(keep, key=lambda x: x.get('at', 0))))
    chats.sort()
    wav = out + '.wav'
    w = wave.open(wav, 'wb'); w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
    pos, n, rows = 0, 0, []
    silence = lambda s: b'\x00\x00' * int(s * SR)
    for ci, (_, cid, name, turns) in enumerate(chats):
        if ci:
            w.writeframes(silence(GAP_CHAT)); pos += int(GAP_CHAT * SR)
        first = True
        for x in turns:
            base = os.path.splitext(x['audio'])[0]
            cand = [p for p in [os.path.join(src, 'audio', x['audio'])] + glob.glob(os.path.join(src, 'audio', base + '.*'))
                    if os.path.exists(p) and not p.endswith('.part')]
            if not cand:
                skipped['нет файла'] += 1; continue
            try:
                pcm = decode(cand[0])
            except subprocess.CalledProcessError:
                skipped['не расшифровался'] += 1; continue
            if not first:
                w.writeframes(silence(GAP_TURN)); pos += int(GAP_TURN * SR)
            first = False
            n += 1
            start = pos / SR; w.writeframes(pcm); pos += len(pcm) // 2
            rows.append([n, f'{start:.2f}', f'{pos / SR:.2f}', cid, name, x.get('at', 0), x.get('who', ''), x.get('dir', ''),
                         x.get('src', '').replace('\t', ' ').replace('\n', ' '),
                         x.get('fixed', x.get('dst', '')).replace('\t', ' ').replace('\n', ' ')])
    w.close()
    subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', wav, '-c:a', 'flac', '-compression_level', '8', out + '.flac'], check=True)
    os.remove(wav)                     # промежуточный: FLAC тот же звук без потерь
    with open(out + '.tsv', 'w', encoding='utf-8') as f:
        f.write('n\tначало_с\tконец_с\tразговор\tназвание\tat\tголос\tнаправление\tраспознало_приложение\tперевод\n')
        for r in rows:
            f.write('\t'.join(map(str, r)) + '\n')
    print(f'реплик {n} из {len(chats)} разговоров · {pos / SR / 3600:.2f} ч · FLAC {os.path.getsize(out + ".flac") / 1e6:.0f} МБ · '
          f'не взято: ' + ', '.join(f'{k} {v}' for k, v in skipped.items()))


if __name__ == '__main__':
    main()
