#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 16д: две модели распознавания на живых репликах — слепое сравнение человеком. Реплики личные: все входы и
выходы — в каталоге private/ (в git и Colab не попадают); здесь только код, в чат — только числа.

    run TAG МОДЕЛЬ ИСТОЧНИК ВЫХОД [N]  распознать реплики (ИСТОЧНИК/rerec.jsonl — список, звук в ИСТОЧНИК/audio):
                                    признаки sherpa и жадный TDT, как в приложении (tools/parakeet_ort.py), видеокарта;
                                    N — только случайные N реплик (зерно 1, у всех моделей одни и те же)
    pairs ВЫХОД [N] [ЗЕРНО]         пары, где тексты base и ft различаются без учёта регистра и знаков: случайно до N
                                    (200), сторона A/B — случайно для каждой пары; ключ — отдельным файлом
    serve ВЫХОД ИСТОЧНИК [ПОРТ]     локальная страница оценки (127.0.0.1): звук, два текста, «A точнее» / «B точнее» /
                                    «одинаково» / «оба плохо»; ответы сразу пишутся в ВЫХОД/judgments.jsonl
    score ВЫХОД                     итог: знаковый тест по ответам «A/B точнее» (критерии — шаг 16д отчёта)

Видеокарта для run (владелец 01.11: «запускай только на гпу»):
    V=~/tools/venv-comet-gpu/lib/python3.12/site-packages/nvidia
    LD_LIBRARY_PATH=$V/cu13/lib:$V/cudnn/lib PYTHONPATH=~/tools/ort-gpu-pkg ~/tools/venv-comet-gpu/bin/python tools/live_ab.py run …
"""
import http.server
import json
import math
import os
import random
import subprocess
import sys
import time
from pathlib import Path

R = Path(__file__).resolve().parents[1]
MAIN = R.parents[1] if R.parent.name == '.worktrees' else R
sys.path.insert(0, str(R / 'bench' / 'asr2'))
from wer2 import norm  # noqa: E402

CHOICES = ('A', 'B', 'same', 'bad')


def jl(path):
    return [json.loads(line) for line in open(path, encoding='utf-8') if line.strip()] if os.path.exists(path) else []


def run(tag, model, src, out, n=None):
    sys.path.insert(0, str(R / 'tools'))
    import numpy as np
    import onnxruntime as ort
    import parakeet_ort as po
    if 'CUDAExecutionProvider' not in ort.get_available_providers():
        sys.exit('нет CUDAExecutionProvider — см. начало файла')
    model = model if os.path.isabs(model) else str(MAIN / model)
    pk = po.Parakeet(model, providers=['CUDAExecutionProvider', 'CPUExecutionProvider'], feats='sherpa')
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, f'{tag}.jsonl')
    done = {r['audio'] for r in jl(path)}
    rows = jl(os.path.join(src, 'rerec.jsonl'))
    if n:                                               # int8 на видеокарте считается в основном процессором: ~3 с на реплику
        rows = random.Random(1).sample(rows, int(n))
    todo = [r for r in rows if r['audio'] not in done]
    t0 = time.time()
    with open(path, 'a', encoding='utf-8') as f:
        for k, r in enumerate(todo):
            base = r['audio'].rsplit('.', 1)[0]
            fn = next((os.path.join(src, 'audio', base + e) for e in ('.ogg', '.wav')
                       if os.path.exists(os.path.join(src, 'audio', base + e))), None)
            if fn is None:
                continue
            raw = subprocess.run(['ffmpeg', '-v', 'quiet', '-i', fn, '-ac', '1', '-ar', '16000', '-f', 'f32le', '-'],
                                 capture_output=True).stdout
            x = np.frombuffer(raw, np.float32)
            if len(x) < 1600:
                continue
            text = pk.text([y for _, y, *_ in pk.greedy(pk.encode(x))])
            f.write(json.dumps(dict(audio=r['audio'], file=os.path.basename(fn), text=text, model=model), ensure_ascii=False) + '\n')
            f.flush()
            if k % 25 == 24:
                print(f'{tag}: {k + 1} из {len(todo)}, {time.time() - t0:.0f} с', flush=True)
    print(f'{tag}: готово, {len(jl(path))} реплик', flush=True)


def pairs(out, n=200, seed=1):
    base = {r['audio']: r for r in jl(os.path.join(out, 'base.jsonl'))}
    ft = {r['audio']: r for r in jl(os.path.join(out, 'ft.jsonl'))}
    both = sorted(set(base) & set(ft))
    diff = [a for a in both if norm(base[a]['text']) != norm(ft[a]['text'])]
    rng = random.Random(seed)
    pick = rng.sample(diff, min(n, len(diff)))
    items, key = [], {}
    for i, a in enumerate(pick):
        ft_side = rng.choice('AB')
        texts = {ft_side: ft[a]['text'], ('B' if ft_side == 'A' else 'A'): base[a]['text']}
        items.append(dict(id=i, file=base[a]['file'], A=texts['A'], B=texts['B']))
        key[str(i)] = ft_side
    json.dump(items, open(os.path.join(out, 'pairs.json'), 'w', encoding='utf-8'), ensure_ascii=False)
    json.dump(key, open(os.path.join(out, 'key.json'), 'w', encoding='utf-8'))
    print(f'реплик у обеих моделей {len(both)}, тексты различаются в {len(diff)} ({100 * len(diff) / max(1, len(both)):.0f} %); '
          f'в оценку — {len(pick)}', flush=True)


PAGE = r"""<!doctype html><html lang="ru"><head><meta charset="utf-8"><title>Слепое сравнение распознавания</title>
<style>
body{font:18px/1.5 system-ui,sans-serif;max-width:900px;margin:24px auto;padding:0 16px;color:#222;background:#fafafa}
h1{font-size:20px;margin:0 0 4px}#bar{color:#666;margin-bottom:16px}audio{width:100%;margin:8px 0 16px}
.t{background:#fff;border:1px solid #ddd;border-radius:8px;padding:12px 16px;margin:10px 0}.t b{display:inline-block;width:28px;color:#888}
mark{background:#ffe08a;border-radius:3px;padding:0 2px}.btns{display:flex;gap:10px;flex-wrap:wrap;margin:18px 0}
button{font-size:17px;padding:10px 16px;border-radius:8px;border:1px solid #bbb;background:#fff;cursor:pointer}
button:hover{background:#f0f0f0}button.on{background:#dfe9ff;border-color:#7a9cff}small{color:#777}#done{display:none;font-size:20px}
</style></head><body>
<h1>Какой текст точнее передаёт то, что сказано?</h1>
<div id="bar"></div>
<div id="work">
<audio id="au" controls></audio>
<div class="t"><b>A</b><span id="ta"></span></div>
<div class="t"><b>B</b><span id="tb"></span></div>
<div class="btns">
<button data-c="A">1 · A точнее</button><button data-c="B">2 · B точнее</button>
<button data-c="same">3 · одинаково</button><button data-c="bad">4 · оба плохо</button>
<button id="back">← назад</button><button id="again">↻ ещё раз (R)</button>
</div>
<small>Различия подсвечены. Регистр и знаки не важны — только слова. Ответ сохраняется сразу; можно закрыть и продолжить
потом.</small>
</div>
<div id="done">Готово — все реплики оценены. Можно закрыть страницу и сказать Claude, что закончили.</div>
<script>
let P = [], J = {}, k = 0;
const norm = s => s.toLowerCase().normalize('NFC').replace(/ё/g, 'е').replace(/[^\p{L}\p{N}\s]/gu, ' ').split(/\s+/).filter(Boolean);
function marks(a, b) {          // слова a, которых нет на своём месте в b (LCS по нормализованным словам)
  const wa = a.split(/\s+/).filter(Boolean), na = wa.map(w => norm(w).join(' ')), nb = b.split(/\s+/).filter(Boolean).map(w => norm(w).join(' '));
  const L = Array.from({length: na.length + 1}, () => new Array(nb.length + 1).fill(0));
  for (let i = na.length - 1; i >= 0; i--) for (let j = nb.length - 1; j >= 0; j--)
    L[i][j] = na[i] === nb[j] ? L[i + 1][j + 1] + 1 : Math.max(L[i + 1][j], L[i][j + 1]);
  const keep = new Set(); let i = 0, j = 0;
  while (i < na.length && j < nb.length) { if (na[i] === nb[j]) { keep.add(i); i++; j++; } else if (L[i + 1][j] >= L[i][j + 1]) i++; else j++; }
  const esc = s => s.replace(/[&<>]/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;'}[c]));
  return wa.map((w, i) => keep.has(i) ? esc(w) : '<mark>' + esc(w) + '</mark>').join(' ') || '<i>(пусто)</i>';
}
function show() {
  const n = Object.keys(J).length;
  if (n >= P.length) { document.getElementById('work').style.display = 'none'; document.getElementById('done').style.display = 'block'; }
  k = Math.max(0, Math.min(k, P.length - 1));
  const p = P[k];
  document.getElementById('bar').textContent = `Реплика ${k + 1} из ${P.length} · оценено ${n}`;
  const au = document.getElementById('au'); au.src = '/audio/' + p.file; au.play().catch(() => {});
  document.getElementById('ta').innerHTML = marks(p.A, p.B); document.getElementById('tb').innerHTML = marks(p.B, p.A);
  document.querySelectorAll('button[data-c]').forEach(b => b.classList.toggle('on', J[p.id] === b.dataset.c));
}
function judge(c) {
  // ответ — сразу, сохранение — в фоне: иначе быстрые нажатия до ответа сервера ложились в ту же пару
  const p = P[k];
  J[p.id] = c;
  fetch('/judge', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({id: p.id, choice: c})})
    .then(r => { if (!r.ok) throw new Error(r.status); })
    .catch(() => { delete J[p.id]; alert('Ответ на реплику ' + (P.indexOf(p) + 1) + ' не сохранился: страница оценки не отвечает. Оцените её ещё раз.'); show(); });
  const next = P.findIndex((q, i) => i > k && !(q.id in J));
  k = next >= 0 ? next : P.findIndex(q => !(q.id in J));
  if (k < 0) k = P.length - 1;
  show();
}
document.querySelectorAll('button[data-c]').forEach(b => b.onclick = () => judge(b.dataset.c));
document.getElementById('back').onclick = () => { k = Math.max(0, k - 1); show(); };
document.getElementById('again').onclick = () => { const au = document.getElementById('au'); au.currentTime = 0; au.play(); };
document.addEventListener('keydown', e => {
  const m = {'1': 'A', '2': 'B', '3': 'same', '4': 'bad'}[e.key];
  if (m) judge(m); else if (e.key === 'r' || e.key === 'к') document.getElementById('again').click();
  else if (e.key === 'ArrowLeft') document.getElementById('back').click();
});
fetch('/state').then(r => r.json()).then(s => { P = s.pairs; J = s.judged; k = P.findIndex(q => !(q.id in J)); if (k < 0) k = 0; show(); });
</script></body></html>"""


def serve(out, src, port=8765):
    items = json.load(open(os.path.join(out, 'pairs.json'), encoding='utf-8'))
    files = {p['file'] for p in items}
    jpath = os.path.join(out, 'judgments.jsonl')

    class H(http.server.BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def send(self, code, body, ctype):
            self.send_response(code)
            self.send_header('Content-Type', ctype)
            self.send_header('Content-Length', str(len(body)))
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path == '/':
                return self.send(200, PAGE.encode('utf-8'), 'text/html; charset=utf-8')
            if self.path == '/state':
                judged = {}
                for r in jl(jpath):
                    judged[r['id']] = r['choice']
                pub = [dict(id=p['id'], file=p['file'], A=p['A'], B=p['B']) for p in items]
                return self.send(200, json.dumps(dict(pairs=pub, judged=judged), ensure_ascii=False).encode('utf-8'),
                                 'application/json; charset=utf-8')
            if self.path.startswith('/audio/'):
                name = self.path[len('/audio/'):]
                if name in files:                      # только звук пар, без обхода каталогов
                    body = open(os.path.join(src, 'audio', name), 'rb').read()
                    return self.send(200, body, 'audio/ogg' if name.endswith('.ogg') else 'audio/wav')
            self.send(404, b'', 'text/plain')

        def do_POST(self):
            if self.path != '/judge':
                return self.send(404, b'', 'text/plain')
            r = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))))
            if r.get('choice') not in CHOICES or not any(p['id'] == r.get('id') for p in items):
                return self.send(400, b'', 'text/plain')
            with open(jpath, 'a', encoding='utf-8') as f:
                f.write(json.dumps(dict(id=r['id'], choice=r['choice'], t=round(time.time())), ensure_ascii=False) + '\n')
            self.send(200, b'{}', 'application/json')

    srv = http.server.ThreadingHTTPServer(('127.0.0.1', int(port)), H)
    print(f'страница оценки: http://127.0.0.1:{port}/ — пар {len(items)}', flush=True)
    srv.serve_forever()


def score(out):
    key = json.load(open(os.path.join(out, 'key.json'), encoding='utf-8'))
    last = {}
    for r in jl(os.path.join(out, 'judgments.jsonl')):
        last[str(r['id'])] = r['choice']                # последний ответ по паре
    c = {'ft': 0, 'base': 0, 'same': 0, 'bad': 0}
    for i, ch in last.items():
        if ch in ('A', 'B'):
            c['ft' if ch == key[i] else 'base'] += 1
        else:
            c[ch] += 1
    n = c['ft'] + c['base']
    k = max(c['ft'], c['base'])
    p = min(1.0, 2 * sum(math.comb(n, j) for j in range(k, n + 1)) / 2 ** n) if n else 1.0   # двусторонний знаковый
    print(f'оценено пар {len(last)} из {len(key)}: дообученная точнее {c["ft"]}, нынешняя точнее {c["base"]}, '
          f'одинаково {c["same"]}, оба плохо {c["bad"]}')
    share = c['ft'] / n if n else float('nan')
    print(f'дообученная выигрывает {100 * share:.1f} % решающих пар (n={n}), знаковый тест p={p:.4f}')
    verdict = ('дообученная лучше' if c['ft'] > c['base'] and p < 0.05 else
               'нынешняя лучше' if c['base'] > c['ft'] and p < 0.05 else 'разницы нет')
    print(f'итог шага 16д: {verdict}')


if __name__ == '__main__':
    cmd, args = sys.argv[1], sys.argv[2:]
    if cmd == 'run':
        run(*args[:5])
    elif cmd == 'pairs':
        pairs(args[0], *(int(x) for x in args[1:3]))
    elif cmd == 'serve':
        serve(*args[:3])
    elif cmd == 'score':
        score(args[0])
    else:
        sys.exit(__doc__)
