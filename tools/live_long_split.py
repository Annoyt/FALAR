#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Длинный файл живого звука (tools/live_long_audio.py) — частями для эталонного распознавателя владельца (08.11:
«длинна каждого отрывка не более часа размер файла не более 100 мб»). Режет в паузах между репликами, по возможности —
на границе разговоров; реплика не разрывается. У каждой части свой указатель (время — от начала части).
Данные — только в private/, в вывод идут только числа.

    python3 -I tools/live_long_split.py <выход live_long_audio без расширения> [предел, мин] [предел, МБ] [--с N] [--в ПУТЬ]
      → <выход>-часть1.flac, <выход>-часть1.tsv, …

--с N — начать с реплики N (номер из указателя), --в ПУТЬ — куда и под каким именем класть части (ПУТЬ-часть1.flac …).
Так 08.11 хвост перерезан по 25 минут: эталон-ИИ владельца на часовых частях сбивается после ~34-й минуты.
"""
import os
import subprocess
import sys


def main():
    args, opt = sys.argv[1:], {}
    for key in ('--с', '--в'):
        if key in args:
            j = args.index(key); opt[key] = args[j + 1]; del args[j:j + 2]
    base = args[0]
    lim = float(args[1]) * 60 if len(args) > 1 else 3600.0
    lim_mb = float(args[2]) if len(args) > 2 else 100.0
    dest = opt.get('--в', base)
    head, *rows = open(base + '.tsv', encoding='utf-8').read().rstrip('\n').split('\n')
    rows = [r.split('\t') for r in rows]
    total = float(subprocess.run(['ffprobe', '-v', 'error', '-show_entries', 'format=duration', '-of', 'default=nw=1:nk=1',
                                  base + '.flac'], capture_output=True, text=True, check=True).stdout)
    mb_per_s = os.path.getsize(base + '.flac') / 1e6 / total
    room = min(lim, lim_mb / mb_per_s) - 30          # запас 30 с: размер у частей чуть разный
    # куски: [первая реплика, последняя]; рез — посередине паузы перед первой репликой следующей части
    first = next(i for i, r in enumerate(rows) if r[0] == opt['--с']) if '--с' in opt else 0
    parts, start_i = [], first
    for i in range(first + 1, len(rows) + 1):
        if i == len(rows):
            parts.append((start_i, i - 1)); break
        part_start = 0.0 if start_i == 0 else (float(rows[start_i - 1][2]) + float(rows[start_i][1])) / 2
        if float(rows[i][2]) - part_start > room:
            # дальше не влезет: режем на последней границе разговоров в этой части, если она не раньше 3/4 предела
            cut = i
            for j in range(i, start_i, -1):
                if rows[j][3] != rows[j - 1][3]:
                    if float(rows[j][1]) - part_start >= 0.75 * room: cut = j
                    break
            parts.append((start_i, cut - 1)); start_i = cut
    for k, (a, b) in enumerate(parts, 1):
        t0 = 0.0 if a == 0 else (float(rows[a - 1][2]) + float(rows[a][1])) / 2
        t1 = total if b == len(rows) - 1 else (float(rows[b][2]) + float(rows[b + 1][1])) / 2
        out = f'{dest}-часть{k}'
        subprocess.run(['ffmpeg', '-v', 'error', '-y', '-ss', f'{t0:.3f}', '-to', f'{t1:.3f}', '-i', base + '.flac',
                        '-c:a', 'flac', '-compression_level', '8', out + '.flac'], check=True)
        with open(out + '.tsv', 'w', encoding='utf-8') as f:
            f.write(head + '\n')
            for r in rows[a:b + 1]:
                f.write('\t'.join([r[0], f'{float(r[1]) - t0:.2f}', f'{float(r[2]) - t0:.2f}'] + r[3:]) + '\n')
        dur = float(subprocess.run(['ffprobe', '-v', 'error', '-show_entries', 'format=duration', '-of', 'default=nw=1:nk=1',
                                    out + '.flac'], capture_output=True, text=True, check=True).stdout)
        chats = len({r[3] for r in rows[a:b + 1]})
        print(f'часть {k}: {dur / 60:.1f} мин · {os.path.getsize(out + ".flac") / 1e6:.0f} МБ · реплики {rows[a][0]}–{rows[b][0]} · '
              f'разговоров {chats}')


if __name__ == '__main__':
    main()
