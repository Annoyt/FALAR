#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Живые проверки синтетических выводов по переводу (results/2026-11-04-real-tests.md): код перевода приложения
(bench/quality/MtRun.java) переводит распознанный текст живых реплик жадно и с шириной 4; эталон — облачная правка той
же реплики из разговора (черновой: облако видело весь разговор и правило черновик приложения).

Реплики личные: набор, переводы, оценки и кэш COMET — только в private/work/real-mt (вне git); кэш COMET — свой, а не
общий .stand/comet-cache.tsv. Сюда и в чат — только числа.

    set                    набор: реплики с облачной правкой (by: cloud), без стенда и снимков → set.json
    run                    перевод набора кодом приложения: -Dfalar.beam=1 и 4, оба направления
    score                  COMET (видеокарта, если есть) и chrF; ширина 4 против жадного — всего и по периодам
                           (до 10.10 черновик был жадным, с 10.10 — шириной 4: перекос эталона к своему черновику)

score — в окружении с torch и comet; для видеокарты:
    V=~/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
    LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib ~/tools/venv-comet-gpu/bin/python tools/real_mt.py score
"""
import datetime
import glob
import json
import os
import subprocess
import sys
from pathlib import Path

R = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(R / 'tools'))
import stand_paths  # noqa: E402

SRC = Path(stand_paths.private('redmi-20261027'))
WORK = Path(stand_paths.private('work', 'real-mt'))
SPLIT = '2026-10-10'                                    # с 0.32.0 перевод по умолчанию — ширина 4
DIRS = {'pt2ru': ('pt', 'ru'), 'ru2pt': ('ru', 'pt')}


def secure(p):
    p.mkdir(parents=True, exist_ok=True)
    os.chmod(p, 0o700)
    return p


def build_set():
    out = {f'{a}_to_{b}': [] for a, b in DIRS.values()}
    skipped = 0
    for f in sorted(glob.glob(str(SRC / 'chats' / '*.json'))):
        try:
            turns = json.load(open(f, encoding='utf-8')).get('turns', [])
        except (OSError, ValueError):
            continue
        for i, t in enumerate(turns):
            if t.get('stand') or t.get('photo') or t.get('by') != 'cloud' or t.get('dir') not in DIRS:
                continue
            src, ref = (t.get('src') or '').strip(), (t.get('fixed') or '').strip()
            if not src or not ref:
                skipped += 1
                continue
            a, b = DIRS[t['dir']]
            day = datetime.datetime.fromtimestamp(int(t['at']) / 1000).strftime('%Y-%m-%d')
            out[f'{a}_to_{b}'].append({a: src, b: ref, 'pid': f'{Path(f).stem}:{i}', 'rid': '0', 'added': day})
    secure(WORK)
    json.dump(out, open(WORK / 'set.json', 'w', encoding='utf-8'), ensure_ascii=False)
    for k, v in out.items():
        print(f'{k}: {len(v)} реплик · до {SPLIT}: {sum(1 for x in v if x["added"] < SPLIT)} · с {SPLIT}: '
              f'{sum(1 for x in v if x["added"] >= SPLIT)}')
    print(f'пропущено пустых: {skipped}')


def run():
    """Классы — как в bench/quality/gate.sh: Engine.java + sherpa-java-api + MtRun на настольной JVM."""
    ort = Path(stand_paths.stand('jars', 'onnxruntime-1.29.0.jar'))
    main_ = Path(stand_paths.root())
    jar = lambda p: str(R / p) if (R / p).exists() else str(main_ / p)  # noqa: E731
    cp_lib = f'{ort}:{jar("tools/json.jar")}:{jar("tools/android.jar")}'
    cls = secure(WORK / 'classes')
    a = R / 'bench' / 'apk'
    subprocess.run(['javac', '--release', '11', '-nowarn', '-encoding', 'UTF-8', '-cp', cp_lib, '-sourcepath', str(a / 'src'),
                    '-d', str(cls), str(a / 'src/dev/agenttranslator/Engine.java'), *glob.glob(str(a / 'sherpa-java-api/*.java')),
                    str(R / 'bench/quality/MtRun.java')], check=True)
    models = R / 'models' if (R / 'models' / 'mt').exists() else main_ / 'models'
    for beam in (1, 4):
        for d in DIRS:
            out = WORK / f'mt-b{beam}_{d}.json'
            if out.exists():
                continue
            subprocess.run(['java', f'-Dfalar.beam={beam}', '-cp', f'{cls}:{cp_lib}', 'dev.agenttranslator.MtRun', str(models), d,
                            str(out), f'{WORK / "set.json"}=live'], check=True)
            print(f'переведено: ширина {beam}, {d}')


def score():
    os.environ.setdefault('FALAR_COMET_CACHE', str(WORK / 'comet-cache.tsv'))   # личные тексты — не в общий кэш
    import mt_metrics as mm
    comet = mm.Comet(0)
    files = [WORK / f'mt-b{b}_{d}.json' for b in (1, 4) for d in DIRS]
    for f in files:
        mm.rescore(str(f), comet)
    for d in DIRS:
        b1, b4 = WORK / f'mt-b1_{d}.json', WORK / f'mt-b4_{d}.json'
        same = changed = 0
        h1 = {r['src']: r['hyp'] for r in json.load(open(b1, encoding='utf-8'))['results']}
        for r in json.load(open(b4, encoding='utf-8'))['results']:
            same, changed = (same + 1, changed) if h1.get(r['src']) == r['hyp'] else (same, changed + 1)
        for label, keep in (('все', None), (f'до {SPLIT}', lambda x: x < SPLIT), (f'с {SPLIT}', lambda x: x >= SPLIT)):
            pa, pb = b1, b4
            if keep:
                pa, pb = (cut(p, keep, label) for p in (b1, b4))
            res = mm.compare(str(pa), str(pb)).get('live')
            if not res:
                continue
            c, h = res.get('COMET'), res['chrF']
            cs = f"COMET {c['A']:.4f} → {c['B']:.4f} (Δ {c['delta']:+.4f}, 95 % [{c['ci95'][0]:+.4f}; {c['ci95'][1]:+.4f}], p = {c['p']:.3f})" \
                if c else 'COMET —'
            print(f"{d} · {label} (n = {res['n']}): {cs}; chrF Δ {h['delta']:+.2f} [{h['ci95'][0]:+.2f}; {h['ci95'][1]:+.2f}]")
        print(f'{d}: перевод с шириной 4 другой у {changed} из {same + changed} реплик')


def cut(path, keep, label):
    d = json.load(open(path, encoding='utf-8'))
    d['results'] = [r for r in d['results'] if keep(r.get('added', ''))]
    out = WORK / (path.stem + ('-before' if label.startswith('до') else '-after') + '.json')
    json.dump(d, open(out, 'w', encoding='utf-8'), ensure_ascii=False)
    return out


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    {'set': build_set, 'run': run, 'score': score}.get(cmd, lambda: sys.exit(__doc__))()
