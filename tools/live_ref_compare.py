#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Шаг 18 results/2026-10-27-asr-confidence.md: живые разговоры против эталона владельца. Части — от
tools/live_long_split.py; эталон для части N — файл в том же каталоге, в имени которого есть «частьN» (или «partN»,
«part_N», «чN»), формата .srt, .vtt, .json или .txt. Данные — разговоры владельца: сопоставление по репликам пишется
рядом (…-частьN.compare.tsv, private/), в вывод идут только числа.

    .venv/bin/python -I tools/live_ref_compare.py <каталог частей> <каталог разговоров телефона (chats/)> [N …]

Эталон — слова или отрезки с началом и концом (сек, мс или «чч:мм:сс»), текстом и, если есть, говорящим. Кусок
эталона относится к реплике, с окном которой (±0,3 с) перекрывается больше всего; вне окон — к ближайшей в пределах
1 с, иначе «вне реплик». Отрезок, перекрывающий несколько реплик, склеивает их в блок.

Без меток времени — по тексту: слова эталона выравниваются со словами приложения по порядку (якоря difflib, между
ними Левенштейн). Сюда же — расшифровка блоками «Говорящий:» / «* Оригинал (PT-BR): …» / «* Перевод: …»: оригинал —
эталон распознавания, перевод — эталон перевода (chrF, нужен sacrebleu из .venv), заголовок — говорящий; фразы на
кириллице — «русская речь», не в счёте. Реплики, которым не досталось ни слова эталона, — «нет в эталоне», тоже не в
счёте: показано, сколько их и сколько подряд. Если рядом есть …-частьN.whisper.tsv (tools/live_whisper.py), по
кускам разговоров выводится и третий распознаватель — кто расходится с эталоном: приложение или сам эталон.
"""
import difflib
import glob
import json
import os
import re
import sys
import unicodedata
from collections import Counter

PAD, NEAR = 0.3, 1.0
TIME_OK = 1.5                                            # метка эталона в окне своей реплики (по тексту) ± с
NUM = set('zero um uma dois duas três tres quatro cinco seis sete oito nove dez onze doze treze catorze quatorze quinze '
          'dezesseis dezessete dezoito dezenove vinte trinta quarenta cinquenta sessenta setenta oitenta noventa cem cento '
          'duzentos duzentas trezentos trezentas quatrocentos quinhentos seiscentos setecentos oitocentos novecentos mil '
          'milhão milhões primeiro primeira segundo segunda terceiro terceira meia'.split())


def norm(s):
    s = unicodedata.normalize('NFC', (s or '').lower()).replace('ё', 'е')
    return re.sub(r'[^\w\s]', ' ', s).split()


def align(r, h):
    """Левенштейн по словам: число правок и пары индексов [(i эталона|None, j гипотезы|None)]."""
    n, m = len(r), len(h)
    d = [list(range(m + 1))] + [[i] + [0] * m for i in range(1, n + 1)]
    for i in range(1, n + 1):
        di, dp, ri = d[i], d[i - 1], r[i - 1]
        for j in range(1, m + 1):
            di[j] = min(dp[j] + 1, di[j - 1] + 1, dp[j - 1] + (ri != h[j - 1]))
    i, j, al = n, m, []
    while i or j:
        if i and j and d[i][j] == d[i - 1][j - 1] + (r[i - 1] != h[j - 1]): al.append((i - 1, j - 1)); i -= 1; j -= 1
        elif i and d[i][j] == d[i - 1][j] + 1: al.append((i - 1, None)); i -= 1
        else: al.append((None, j - 1)); j -= 1
    return d[n][m], al[::-1]


def edits(r, h):
    """Правки Левенштейна по словам и выравнивание: [(слово эталона|None, слово гипотезы|None)]."""
    e, al = align(r, h)
    return e, [(None if i is None else r[i], None if j is None else h[j]) for i, j in al]


FILLERS = set('ah ahn ahã aham ã ãh eh hã hm hmm hum mm mmm uh uhum oh'.split())


def clean(words):
    """Без междометий и без повтора того же слова подряд («o o pão» → «o pão»): эталон дословный, распознаватели такое
    обычно выбрасывают."""
    out = []
    for w in words:
        if w in FILLERS or (out and out[-1] == w): continue
        out.append(w)
    return out


def lang_of(s):
    """«ru», если кириллицы больше латиницы, иначе «pt»."""
    return 'ru' if len(re.findall(r'[а-яё]', s, re.I)) > len(re.findall(r'[a-zà-ÿ]', s, re.I)) else 'pt'


# ---- эталон: SRT, VTT, JSON, текст ----------------------------------------------------------------------------

TS = r'(\d{1,2}:)?\d{1,2}:\d{2}(?:[.,]\d{1,3})?'


def secs(t):
    if isinstance(t, (int, float)): return float(t)
    t = str(t).strip().replace(',', '.')
    if re.fullmatch(r'-?\d+(\.\d+)?', t): return float(t)
    p = [float(x) for x in t.split(':')]
    return sum(v * 60 ** k for k, v in enumerate(reversed(p)))


SPK = re.compile(r'^\s*[\[(]?((?:speaker|спикер|говорящий|собеседник|person|voz|locutor|falante)[\s_-]*[\w]{1,3}|[A-Z]{1,2}|S\d{1,2}|SPEAKER_\d+)[\])]?\s*[:：-]\s*', re.I)


INLINE = re.compile(r'(?i)(?<!\w)[\[(]?(?:speaker|спикер|говорящий|собеседник|person|locutor|falante)[\s_-]*\w{1,3}[\])]?\s*[:：]\s*')


def split_speaker(text):
    m = SPK.match(text)
    return (m.group(1).strip(), text[m.end():]) if m else ('', text)


def parse_cues(text):
    out = []
    for b in re.split(r'\n\s*\n', text.replace('\r', '').strip()):
        lines = [l for l in b.split('\n') if l.strip()]
        k = next((i for i, l in enumerate(lines) if '-->' in l), None)
        if k is None: continue
        a, z = [x.strip().split()[0] for x in lines[k].split('-->')[:2]]
        body = ' '.join(lines[k + 1:])
        v = re.match(r'<v\s+([^>]+)>', body)
        spk = v.group(1).strip() if v else ''
        body = re.sub(r'<[^>]+>', '', body)
        if not spk: spk, body = split_speaker(body)
        out.append(dict(start=secs(a), end=secs(z), text=body.strip(), speaker=spk))
    return out


def parse_json(obj):
    lists = []

    def walk(x, path):
        if isinstance(x, list) and x and all(isinstance(e, dict) for e in x[:5]):
            lists.append((path, x))
        if isinstance(x, dict):
            for k, v in x.items(): walk(v, path + [k])
        elif isinstance(x, list):
            for e in x[:3] if lists and lists[-1][1] is x else x: walk(e, path)
    walk(obj, [])
    keyset = lambda d, names: next((d[n] for n in names if n in d and d[n] is not None), None)
    best = None
    for path, l in lists:
        rows = []
        for e in l:
            if e.get('type') in ('spacing', 'audio_event'): continue
            st, en = keyset(e, ('start', 'start_time', 'begin', 'from', 'startTime', 'start_ms')), keyset(e, ('end', 'end_time', 'to', 'endTime', 'end_ms', 'stop'))
            tx = keyset(e, ('punctuated_word', 'text', 'word', 'transcript', 'content', 'utterance'))
            if st is None or tx is None or not isinstance(tx, str): continue
            rows.append(dict(start=secs(st), end=secs(en) if en is not None else None, text=tx,
                             speaker=str(keyset(e, ('speaker', 'speaker_id', 'speaker_label', 'spk', 'voice', 'speakerTag')) or '')))
        if not rows: continue
        words = sum(len(r['text'].split()) for r in rows) / len(rows) <= 1.5
        score = (words, len(rows))                       # слова — точнее отрезков; при равенстве — больше кусков
        if best is None or score > best[0]: best = (score, rows)
    return best[1] if best else []


def parse_txt(text):
    out = []
    for line in text.replace('\r', '').split('\n'):
        if not line.strip(): continue
        ts = list(re.finditer(TS, line))
        if not ts or ts[0].start() > 40:
            if out: out[-1]['text'] += ' ' + line.strip()          # продолжение строки без метки
            else: out.append(dict(start=None, end=None, text=line.strip(), speaker=''))
            continue
        st = secs(ts[0].group(0)); en = secs(ts[1].group(0)) if len(ts) > 1 and ts[1].start() - ts[0].end() < 6 else None
        rest = line[(ts[1] if en is not None else ts[0]).end():]
        before = line[:ts[0].start()]
        rest = re.sub(r'^[\s\])>:\-–—]+', '', rest)
        spk, body = split_speaker(rest)
        if not spk and before.strip():
            spk = re.sub(r'[\[(:\s]+$', '', before).strip(' [(')
        out.append(dict(start=st, end=en, text=body.strip(), speaker=spk))
    for a, b in zip(out, out[1:]):
        if a['start'] is not None and a['end'] is None and b['start'] is not None: a['end'] = b['start']
    return out


DIALOG = re.compile(r'^\s*[*•\-–]\s*([^:\n]{1,80}?)\s*:\s*(.*)$')
NOTE = ('примечание', 'комментарий', 'пояснение', 'note', 'nota', 'comment')
TRANS = ('перевод', 'translation', 'tradução', 'traducao')


def is_dialog(text):
    return sum(1 for l in text.split('\n') if re.match(r'^\s*[*•\-–]\s*(оригинал|original)\b', l, re.I)) >= 3


def parse_dialog(text):
    """Расшифровка блоками, без меток времени: строка «Говорящий (пояснение):», под ней «* Оригинал (PT-BR): …» и
    «* Перевод: …». Прочие пункты — тоже речь (говорящий — метка пункта), кроме примечаний; строки вне пунктов
    («Блок 2. …») — заголовки. Язык фразы — по письму; пояснения на кириллице в скобках внутри португальской
    фразы — не слова."""
    out, spk = [], ''
    for line in text.replace('\r', '').split('\n'):
        s = line.strip()
        if not s: continue
        m = DIALOG.match(s)
        if m:
            lab, body = m.group(1).strip(), m.group(2).strip()
            low = lab.lower()
            if low.startswith(TRANS):
                if out: out[-1]['tr'] = (out[-1]['tr'] + ' ' + body).strip()
                continue
            if low.startswith(NOTE): continue
            lang = lang_of(body)
            if lang == 'pt':
                body = re.sub(r'\[[^\]]*\]|\([^)]*\)', lambda x: ' ' if re.search(r'[а-яё]', x.group(0), re.I)
                              and not re.search(r'[a-zà-ÿ]', x.group(0), re.I) else x.group(0), body)
            who = spk if low.startswith(('оригинал', 'original')) else \
                (spk + ' / ' + re.sub(r'\s*[\[(].*$', '', lab)).strip(' /')
            out.append(dict(start=None, end=None, text=body, speaker=who, lang=lang, tr=''))
        elif s.endswith(':') and len(s) <= 120:
            spk = s[:-1].strip()
    return out


TSV_COLS = (('start', ('start', 'begin', 'from', 'начало', 'время')), ('end', ('end', 'stop', 'to', 'конец')),
            ('tr', ('translation', 'перевод', 'tradução')), ('layer', ('volume', 'layer', 'громкость', 'слой')),
            ('speaker', ('speaker', 'спикер', 'говорящий', 'spk', 'кто')),
            ('text', ('source', 'text', 'текст', 'transcript', 'оригинал', 'original', 'utterance', 'фраза')))


def secs_or_none(t):
    try:
        return secs(t) if t else None
    except ValueError:
        return None


SEG = re.compile(r'^\s*\[(\d+)\]\s*(.*)$')


def parse_tsv(text):
    """Таблица с заголовком: колонки узнаются по имени (Start, End, Speaker, Volume_Layer, Source_Text,
    Translation_RU и т. п.); время — сек или «мм:сс»."""
    lines = [l for l in text.replace('\r', '').split('\n') if l.strip()]
    head = [h.strip().lower() for h in lines[0].split('\t')]
    col = {}
    for key, names in TSV_COLS:
        j = next((j for j, h in enumerate(head) if j not in col.values() and any(h.startswith(n) for n in names)), None)
        if j is not None: col[key] = j
    out = []
    for l in lines[1:]:
        c = l.split('\t')
        if len(c) < 2: continue                                     # обрывки разметки («```[cite: 1]») — не строки
        if [x.strip().lower() for x in c] == head: continue        # заголовок продолжения, дописанного в тот же файл
        get = lambda k: c[col[k]].strip() if k in col and col[k] < len(c) else ''
        st, en, seg = get('start'), get('end'), None
        m = SEG.match(st)                               # «[017] 00:02»: номер отрезка и время внутри него
        if m: seg, st = int(m.group(1)), m.group(2)
        m = SEG.match(en)
        if m: en = m.group(2)
        out.append(dict(start=secs_or_none(st), end=secs_or_none(en), text=get('text'),
                        speaker=get('speaker'), tr=get('tr'), layer=get('layer'), seg=seg))
    return out


# служебное в тексте эталона — не слова: «[cite: 1]» от Gemini, «[неразборчиво]» и т. п.
MARKS = re.compile(r'(?i)\[\s*(?:cite\s*:[^\]]*|неразборчиво|inaud[íi]vel|incompreens[íi]vel|unintelligible|inaudible|\.\.\.|…)\s*\]')


def load_ref(path, dur):
    raw = open(path, encoding='utf-8-sig').read()
    ext = os.path.splitext(path)[1].lower()
    if ext == '.json': units = parse_json(json.loads(raw))
    elif ext in ('.srt', '.vtt') or '-->' in raw: units = parse_cues(raw)
    elif ext == '.tsv': units = parse_tsv(raw)
    elif is_dialog(raw): units = parse_dialog(raw)
    else: units = parse_txt(raw)
    timed = [u for u in units if u['start'] is not None]
    if timed and max((u['end'] or u['start']) for u in timed) > dur * 5:    # миллисекунды
        for u in timed:
            u['start'] /= 1000
            if u['end'] is not None: u['end'] /= 1000
    for u in timed:
        if u['end'] is None or u['end'] < u['start']: u['end'] = u['start'] + 0.3
    for k, u in enumerate(units):                       # метка говорящего посреди текста («… Speaker 2: …») — не слова
        u['text'] = MARKS.sub(' ', INLINE.sub(' ', u['text']))
        u.setdefault('lang', lang_of(u['text'])); u.setdefault('tr', ''); u.setdefault('layer', ''); u['order'] = k
    return units, len(timed) == len(units) and bool(units)


# ---- сопоставление -------------------------------------------------------------------------------------------

def assign_by_time(turns, units):
    """{реплика: [куски]} и блоки: реплики, связанные отрезком эталона, — вместе."""
    parent = list(range(len(turns)))

    def find(i):
        while parent[i] != i: parent[i] = parent[parent[i]]; i = parent[i]
        return i
    got, outside = {}, 0
    for u in units:
        ov = [(min(u['end'], t['end'] + PAD) - max(u['start'], t['start'] - PAD), i) for i, t in enumerate(turns)]
        hit = [i for o, i in ov if o > 0]
        if not hit:
            dist = [(min(abs(u['start'] - t['end']), abs(u['end'] - t['start'])), i) for i, t in enumerate(turns)]
            d, i = min(dist)
            if d > NEAR: outside += 1; continue
            hit = [i]
        main = max(hit, key=lambda i: ov[i][0])
        got.setdefault(main, []).append(u)
        big = [i for i in hit if ov[i][0] > 0.5 * (turns[i]['end'] - turns[i]['start'] + 2 * PAD)]
        for i in big[1:] if len(big) > 1 else []:
            parent[find(i)] = find(big[0])
    blocks = {}
    for i in range(len(turns)): blocks.setdefault(find(i), []).append(i)
    return got, sorted(blocks.values()), outside


GAP_DP = 3_000_000                                       # клеток Левенштейна между якорями; больше — пропорционально


def align_long(hyp, ref):
    """Для каждого слова эталона — индекс слова приложения (совпало или заменено) или None (пропущено): якоря —
    общие куски difflib, между якорями — Левенштейн."""
    at = [None] * len(ref)
    pa = pb = 0
    for a, b, n in difflib.SequenceMatcher(None, hyp, ref, autojunk=False).get_matching_blocks():
        gh, gr = a - pa, b - pb
        if gh and gr:
            if gh * gr <= GAP_DP:
                for i, j in align(ref[pb:b], hyp[pa:a])[1]:
                    if i is not None and j is not None: at[pb + i] = pa + j
            else:
                for i in range(gr): at[pb + i] = pa + i * gh // gr
        for k in range(n): at[b + k] = a + k
        pa, pb = a + n, b + n
    return at


def assign_by_text(turns, units):
    """Без меток времени: слова эталона выравниваются со словами приложения по порядку. Фраза эталона — к реплике,
    где больше всего её слов; если она заметно легла и на соседние (≥2 слов или половина реплики), они — один блок."""
    hyp, owner, tw = [], [], [0] * len(turns)
    for i, t in enumerate(turns):
        w = norm(t['src']); hyp += w; owner += [i] * len(w); tw[i] = len(w)
    ref, uown = [], []
    for k, u in enumerate(units):
        w = norm(u['text']); ref += w; uown += [k] * len(w)
    at = align_long(hyp, ref)
    cnt = [{} for _ in units]
    for r, h in enumerate(at):
        if h is not None:
            c = cnt[uown[r]]; c[owner[h]] = c.get(owner[h], 0) + 1
    parent = list(range(len(turns)))

    def find(i):
        while parent[i] != i: parent[i] = parent[parent[i]]; i = parent[i]
        return i
    main = [None] * len(units)
    for k, c in enumerate(cnt):
        if not c: continue
        m = max(c, key=lambda i: (c[i], -i)); main[k] = m
        span = [i for i, v in c.items() if v >= 2 or v >= 0.5 * tw[i]] + [m]
        for i in range(min(span), max(span) + 1): parent[find(i)] = find(m)
    got, outside = {}, 0
    for k, u in enumerate(units):                       # фраза без единого сопоставленного слова — к соседней
        m = main[k]
        if m is None:
            m = next((main[j] for j in range(k - 1, -1, -1) if main[j] is not None), None)
            if m is None: m = next((main[j] for j in range(k + 1, len(units)) if main[j] is not None), None)
        if m is None: outside += 1; continue
        got.setdefault(m, []).append(u)
    blocks = {}
    for i in range(len(turns)): blocks.setdefault(find(i), []).append(i)
    return got, sorted(blocks.values()), outside


def layer_group(layer):
    """Слой громкости эталона. Русские метки → «громко», «средне», «тише и фоном» (по первому слову); английские
    (Foreground_Normal, Overlap_Quiet, Background_Quiet…) → «передний план» (± громко/тихо), «наложение», «фон»."""
    l = (layer or '').strip().lower()
    if not re.search(r'[^\W\d_]', l): return ''                    # пусто или «0» — слоя нет
    if re.fullmatch(r'[a-z_ ()-]+', l):
        if l.startswith('background'): return 'фон'
        if l.startswith('overlap'): return 'наложение'
        return 'передний план' + (' громко' if 'loud' in l else ' тихо' if 'quiet' in l or 'soft' in l else '')
    if l.startswith(('передний', 'основн', 'фон,', 'фонов', 'перебива', 'наложен')):
        # «Передний план, тихо», «Основная (громко)», «Фон, тихо», «Фоновая (средне)», «Перебивание…», «Перебивающая (…)»
        if l.startswith('фон'): return 'фон'
        if l.startswith(('перебива', 'наложен')): return 'наложение'
        return 'передний план' + (' громко' if 'громк' in l else ' тихо' if 'тих' in l else '')
    w = l.split(' ')[0].strip('(,')
    return 'громко' if w.startswith('громк') else 'средне' if w.startswith('средн') else 'тише и фоном'


def is_side(layer):
    """Фон или наложение (чужая речь поверх) — не передний план."""
    return layer_group(layer) in ('фон', 'наложение') or 'фон' in (layer or '').lower() or 'перебива' in (layer or '').lower()


def groups(turns, most=60):
    """Подпись куска для каждой реплики: номер разговора в части (по порядку), длинный разговор — кусками не больше
    most реплик (8а, 8б, …), и минуты части."""
    order, pos = [], []
    for t in turns:
        if not order or order[-1][0] != t['chat']: order.append([t['chat'], 0])
        pos.append((len(order), order[-1][1])); order[-1][1] += 1
    size = {n + 1: c for n, (_, c) in enumerate(order)}
    keys = []
    for n, p in pos:
        parts = -(-size[n] // most)
        keys.append((n, p * parts // size[n] if parts > 1 else -1))
    first, last = {}, {}
    for t, k in zip(turns, keys):
        first.setdefault(k, t['start']); last[k] = t['end']
    tag = lambda j: '' if j < 0 else 'абвгдежзик'[j] if j < 10 else f'.{j + 1}'
    name = lambda k: f"{k[0]}{tag(k[1])} · мин {first[k] / 60:.0f}–{last[k] / 60:.0f}"
    return [name(k) for k in keys]


def chrf_ci(pairs):
    """Корпусный chrF перевода приложения к переводу эталона и половина 95 % интервала — tools/mt_metrics.py
    (sacrebleu: запуск из .venv); без него — None."""
    if len(pairs) < 2: return None
    try:
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        from mt_metrics import chrf
        return chrf([a for a, _ in pairs], [b for _, b in pairs])
    except ImportError:
        return None


def pct(a, b):
    return 100 * a / max(1, b)


def main():
    base_dir, chats_dir, rest = sys.argv[1], sys.argv[2], sys.argv[3:]
    opt = {}
    for key in ('--до', '--кусок'):                    # --до МИН: эталон надёжен только до этой минуты части
        if key in rest:                                 # --кусок N: длинный разговор в таблице Whisper — по N реплик
            j = rest.index(key); opt[key] = float(rest[j + 1]); del rest[j:j + 2]
    until = opt.get('--до', 1e9) * 60
    want = set(rest)
    meta = {}
    for f in glob.glob(os.path.join(chats_dir, '*.json')):
        o = json.load(open(f, encoding='utf-8'))
        for x in o.get('turns', []):
            meta[(str(o.get('id', '')), str(x.get('at', '')))] = (x.get('by', ''), x.get('doubt', ''), x.get('src', ''))
    T, TR, speakers = Counter(), {'все': [], 'чисто': [], 'каша': []}, set()
    CAT, TOT3, LAY = Counter(), Counter(), {}                # по всем частям: двое из трёх, три расхождения, громкость
    num = lambda p: int(m.group(1)) if (m := re.search(r'-часть(\d+)\.tsv$', p)) else 0
    for idx in sorted(glob.glob(os.path.join(base_dir, '*-часть*.tsv')), key=num):
        m = re.search(r'-часть(\d+)\.tsv$', idx)             # указатель — рядом его .flac; не …compare, не …whisper
        if not m or not os.path.exists(idx[:-4] + '.flac'): continue
        k = m.group(1)
        if want and k not in want: continue
        head, *rows = open(idx, encoding='utf-8').read().rstrip('\n').split('\n')
        turns = []
        for r in rows:
            c = r.split('\t')
            turns.append(dict(n=c[0], start=float(c[1]), end=float(c[2]), chat=c[3], at=c[5], who=c[6], src=c[8],
                              tr=c[9] if len(c) > 9 else ''))
        pat = re.compile(rf'(часть|part[_ -]?|ч)0*{k}(?!\d)', re.I)
        refs = [p for p in glob.glob(os.path.join(base_dir, '*')) if pat.search(os.path.basename(p))
                and os.path.splitext(p)[1].lower() in ('.srt', '.vtt', '.json', '.txt', '.tsv')
                and not p.endswith(('.compare.tsv', '.whisper.tsv'))
                and not (p.lower().endswith('.tsv') and os.path.exists(os.path.splitext(p)[0] + '.flac'))]
        if not refs:
            print(f'часть {k}: эталона нет'); continue
        units, timed = load_ref(refs[0], turns[-1]['end'] + 1)
        how = 'с метками времени' if timed else 'без меток — по тексту'
        if timed:                                       # метки распознавателя-ИИ бывают выдуманы: сверить с текстом
            tg = assign_by_text(turns, units)[0]
            fit = [turns[i]['start'] - TIME_OK <= u['start'] <= turns[i]['end'] + TIME_OK for i, us in tg.items() for u in us]
            share = sum(fit) / max(1, len(fit))
            if share < 0.8:
                timed = False
                how = f'метки времени не сходятся с репликами (в окне своей реплики {100 * share:.0f} % строк) — по тексту'
        got, blocks, outside = (assign_by_time if timed else assign_by_text)(turns, units)
        has = [bi for bi, bl in enumerate(blocks) if any(got.get(i) for i in bl)]
        segs = [(u['seg'], i) for i, us in got.items() for u in us if u.get('seg') is not None]
        if segs:                                        # номера отрезков эталона против реплик, найденных по тексту
            off = [sg - (i + 1) for sg, i in segs]
            print(f"часть {k}: номера отрезков эталона — {len(set(sg for sg, _ in segs))} на {len(turns)} реплик; номер "
                  f"совпал с репликой у {pct(sum(o == 0 for o in off), len(off)):.0f} % строк, ±1 — "
                  f"{pct(sum(abs(o) <= 1 for o in off), len(off)):.0f} %")
        lo, hi = (has[0], has[-1]) if has else (0, -1)
        t, chats, layers = Counter(outside=outside), {}, {}
        wh = {}                                         # третий распознаватель: tools/live_whisper.py
        if os.path.exists(idx[:-4] + '.whisper.tsv'):
            for ln in open(idx[:-4] + '.whisper.tsv', encoding='utf-8').read().split('\n')[1:]:
                if ln: c = ln.split('\t'); wh[c[0]] = (c[1], c[2] == '1')
        group, g3 = groups(turns, int(opt.get('--кусок', 60))), {}
        cat, tot3 = Counter(), Counter()
        run = 0
        out = [['n', 'начало', 'конец', 'разговор', 'голос_приложения', 'говорящий_эталона', 'приложение', 'эталон',
                'правок', 'слов_эталона', 'расхождение', 'вид', 'перевод_приложения', 'перевод_эталона', 'whisper', 'слой',
                'доля_говорящего']]
        bdump = []                                      # шаг 20: блоки со строками эталона и их слоем — …-частьN.blocks.json
        for bi, bl in enumerate(blocks):
            us = sorted([u for i in bl for u in got.get(i, [])], key=lambda u: (u['start'] or 0, u['order']))
            pt, ru = [u for u in us if u['lang'] != 'ru'], [u for u in us if u['lang'] == 'ru']
            app = ' '.join(turns[i]['src'] for i in bl)
            app_tr = ' '.join(turns[i]['tr'] for i in bl).strip()
            ref_text = ' '.join(u['text'] for u in pt)
            ref_tr = ' '.join(u['tr'] for u in pt if u['tr']).strip()
            r_w, h_w = norm(ref_text), norm(app)
            t['hyp_all'] += len(h_w); t['ref_all'] += len(r_w)
            t['ru_units'] += len(ru); t['ru_words'] += sum(len(norm(u['text'])) for u in ru)
            spk = {}
            for u in us:
                if u['speaker']: spk[u['speaker']] = spk.get(u['speaker'], 0) + len(norm(u['text'])); speakers.add((k, u['speaker']))
            s = max(spk, key=spk.get) if spk else ''
            share = spk[s] / max(1, sum(spk.values())) if spk else 0.0      # доля слов главного говорящего в блоке
            by = [meta.get((turns[i]['chat'], turns[i]['at']), ('', '', ''))[0] for i in bl]
            kind = 'правлено человеком' if 'user' in by else ('' if r_w else ('русская речь' if ru else
                    'нет в эталоне' if lo <= bi <= hi else 'вне эталона: до его начала или после конца'))
            if turns[bl[0]]['start'] >= until: kind = f"вне эталона: после {until / 60:.0f}-й минуты"
            bdump.append(dict(turns=[turns[i]['n'] for i in bl], chat=turns[bl[0]]['chat'], kind=kind,
                              start=turns[bl[0]]['start'], units=[[u['text'], layer_group(u['layer'])] for u in pt]))
            run = run + len(bl) if kind == 'нет в эталоне' else 0
            t['noref_run'] = max(t['noref_run'], run)
            e, w, lg = 0, None, ''
            if kind == 'правлено человеком':
                t['user'] += len(bl)
            elif kind.startswith('вне эталона'):
                t['beyond'] += len(bl)
            elif kind:
                t['noref'] += len(bl); t['noref_ru'] += len(bl) * (kind == 'русская речь')
                t['noref_words'] += len(h_w) * (kind == 'нет в эталоне')
            else:
                e, al = edits(r_w, h_w)
                rn, hn = [x for x in r_w if x not in NUM and not x.isdigit()], [x for x in h_w if x not in NUM and not x.isdigit()]
                t['turns'] += len(bl); t['edits'] += e; t['ref'] += len(r_w); t['hyp'] += len(h_w)
                for rw, hw in al:                          # виды правок
                    t['sub'] += rw is not None and hw is not None and rw != hw
                    t['del'] += hw is None; t['ins'] += rw is None
                r_c, h_c = clean(r_w), clean(h_w)          # после замера: без междометий и повторов подряд
                t['edits_clean'] += edits(r_c, h_c)[0]; t['ref_clean'] += len(r_c)
                r_fg = norm(' '.join(u['text'] for u in pt if not is_side(u['layer'])))
                t['edits_fg'] += edits(r_fg, h_w)[0]; t['ref_fg'] += len(r_fg)
                t['edits_nonum'] += edits(rn, hn)[0]; t['ref_nonum'] += len(rn)
                t['blocks_multi'] += len(bl) > 1
                w = e / len(r_w)
                t['kasha'] += len(bl) * (w >= 0.5); t['k30'] += len(bl) * (w >= 0.3)
                t['spk_turns'] += len(bl) * bool(s)
                lay = {}
                for u in pt: lay[u['layer']] = lay.get(u['layer'], 0) + len(norm(u['text']))
                lg = layer_group(max(lay, key=lay.get)) if lay else ''
                if lg:
                    g = layers.setdefault(lg, Counter())
                    g['turns'] += len(bl); g['edits'] += e; g['ref'] += len(r_w); g['kasha'] += len(bl) * (w >= 0.5)
                ch = chats.setdefault(turns[bl[0]]['chat'], Counter())
                ch['turns'] += len(bl); ch['edits'] += e; ch['ref'] += len(r_w); ch['kasha'] += len(bl) * (w >= 0.5)
                if ref_tr and app_tr:
                    TR['все'].append((app_tr, ref_tr))
                    if w < 0.3: TR['чисто'].append((app_tr, ref_tr))
                    elif w >= 0.5: TR['каша'].append((app_tr, ref_tr))
                if len(bl) == 1:                           # пометки — по реплике: отрезки знаков в её тексте
                    i = bl[0]; dz = meta.get((turns[i]['chat'], turns[i]['at']), ('', '', ''))[1]
                    if dz:
                        src = turns[i]['src']; marked_words = set()
                        for part in dz.split(','):
                            a, _, b = part.partition('-')
                            if a.isdigit() and b.isdigit(): marked_words.update(norm(src[int(a):int(b)]))
                        for rw, hw in al:
                            if hw is None: continue
                            wrong = rw != hw; mk = hw in marked_words
                            t['marked'] += mk; t['marked_wrong'] += mk and wrong; t['wrong'] += wrong; t['wrong_marked'] += wrong and mk
            if wh and all(turns[i]['n'] in wh for i in bl) and (kind in ('', 'нет в эталоне') or
                                                                 kind.startswith('вне эталона: после')):
                g = g3.setdefault(group[bl[0]] + (' (не в счёте)' if kind.startswith('вне') else '')
                                  if kind != 'нет в эталоне' else 'нет в эталоне', Counter())
                if any(wh[turns[i]['n']][1] for i in bl):
                    g['loops'] += len(bl)
                else:
                    w_w = norm(' '.join(wh[turns[i]['n']][0] for i in bl))
                    g['turns'] += len(bl); g['sec'] += sum(turns[i]['end'] - turns[i]['start'] for i in bl)
                    g['app'] += len(h_w); g['wh'] += len(w_w); g['ref'] += len(r_w)
                    ar = e if not kind else (edits(r_w, h_w)[0] if r_w else 0)
                    wr = edits(r_w, w_w)[0] if r_w else 0
                    aw = edits(w_w, h_w)[0]
                    g['app_ref'] += ar; g['wh_ref'] += wr; g['app_wh'] += aw
                    if not kind:                         # двое из трёх: кто в стороне
                        a_r, w_r, a_w = ar / len(r_w), wr / len(r_w), aw / max(1, len(w_w))
                        near, far = lambda x: x < 0.3, lambda x: x >= 0.5
                        who = ('все близко' if near(a_r) and near(w_r) and near(a_w) else
                               'приложение в стороне' if far(a_r) and far(a_w) and near(w_r) else
                               'эталон в стороне' if far(a_r) and far(w_r) and near(a_w) else
                               'Whisper в стороне' if far(w_r) and far(a_w) and near(a_r) else
                               'все врозь' if far(a_r) and far(w_r) and far(a_w) else 'между')
                        cat[who] += len(bl)
                        tot3['ref'] += len(r_w); tot3['app_ref'] += ar; tot3['wh_ref'] += wr
                        tot3['wh'] += len(w_w); tot3['app_wh'] += aw
            for i in bl:
                first = i == bl[0]
                out.append([turns[i]['n'], f"{turns[i]['start']:.2f}", f"{turns[i]['end']:.2f}", turns[i]['chat'], turns[i]['who'],
                            s, turns[i]['src'], ref_text if first else '(в блоке выше)', str(e) if first else '',
                            str(len(r_w)) if first else '', f'{100 * w:.0f}' if w is not None and first else '', kind,
                            turns[i]['tr'], ref_tr if first else '', wh.get(turns[i]['n'], ('',))[0], lg, f'{share:.2f}'])
        with open(idx[:-4] + '.compare.tsv', 'w', encoding='utf-8') as f:
            for r in out: f.write('\t'.join(x.replace('\t', ' ').replace('\n', ' ') for x in r) + '\n')
        with open(idx[:-4] + '.blocks.json', 'w', encoding='utf-8') as f:
            json.dump(bdump, f, ensure_ascii=False)
        for key, v in t.items():
            T[key] = max(T[key], v) if key == 'noref_run' else T[key] + v
        CAT.update(cat); TOT3.update(tot3)
        for name, g in layers.items(): LAY.setdefault(name, Counter()).update(g)
        print(f"часть {k}: эталон «{os.path.splitext(refs[0])[1]}» {how}, "
              f"слов: приложение {t['hyp_all']}, эталон {t['ref_all']} (+ русских {t['ru_words']})")
        print(f"  сверено реплик {t['turns']} (блоков из нескольких {t['blocks_multi']}) · нет в эталоне {t['noref'] - t['noref_ru']} "
              f"(подряд до {t['noref_run']}, {t['noref_words']} слов приложения) · только русская речь {t['noref_ru']} · "
              f"правлены человеком {t['user']} · фраз вне реплик {t['outside']}" +
              (f" · вне эталона (до начала, после конца или после --до) {t['beyond']}" if t['beyond'] else ''))
        if t['edits']:
            print(f"  правки: замены {pct(t['sub'], t['edits']):.0f} %, пропуски слов эталона {pct(t['del'], t['edits']):.0f} %, "
                  f"лишние слова {pct(t['ins'], t['edits']):.0f} % · без междометий и повторов подряд (после замера) "
                  f"{pct(t['edits_clean'], t['ref_clean']):.1f} %")
        if t['ref_fg'] < t['ref']:
            print(f"  в эталоне фон и наложения — {pct(t['ref'] - t['ref_fg'], t['ref']):.0f} % слов; без них расхождение "
                  f"{pct(t['edits_fg'], t['ref_fg']):.1f} %")
        print(f"  расхождение {pct(t['edits'], t['ref']):.1f} % (без чисел {pct(t['edits_nonum'], t['ref_nonum']):.1f} %) · "
              f"«каша» ≥50 % — {t['kasha']} ({pct(t['kasha'], t['turns']):.0f} %), ≥30 % — {t['k30']} ({pct(t['k30'], t['turns']):.0f} %)")
        print('  по разговорам (реплик · расхождение · «каша»): ' + '; '.join(
            f"{n}) {c['turns']} · {pct(c['edits'], c['ref']):.0f} % · {pct(c['kasha'], c['turns']):.0f} %"
            for n, c in enumerate(chats.values(), 1)))
        if layers:
            print('  по громкости в эталоне (реплик · расхождение · «каша»): ' + '; '.join(
                f"{name} {g['turns']} · {pct(g['edits'], g['ref']):.0f} % · {pct(g['kasha'], g['turns']):.0f} %"
                for name, g in sorted(layers.items(), key=lambda x: -x[1]['turns'])))
        if g3:
            loops = sum(g['loops'] for g in g3.values())
            print(f'  третий распознаватель — Whisper (реплик со срывом {loops}, они не в счёте). Разговор · минуты части · '
                  f'реплик · слов/с приложение, Whisper, эталон · расхождение: приложение↔эталон, Whisper↔эталон, приложение↔Whisper')
            for name, g in g3.items():
                if not g['turns']: continue
                ref = f"{g['ref'] / g['sec']:.1f}" if name != 'нет в эталоне' else '—'
                both = (f"{pct(g['app_ref'], g['ref']):.0f} %, {pct(g['wh_ref'], g['ref']):.0f} %, " if name != 'нет в эталоне'
                        else '—, —, ')
                print(f"    {name} · {g['turns']} · {g['app'] / g['sec']:.1f}, {g['wh'] / g['sec']:.1f}, {ref} · "
                      f"{both}{pct(g['app_wh'], g['wh']):.0f} %")
            if tot3['ref']:
                print(f"    в счёте вместе: приложение↔эталон {pct(tot3['app_ref'], tot3['ref']):.1f} %, Whisper↔эталон "
                      f"{pct(tot3['wh_ref'], tot3['ref']):.1f} %, приложение↔Whisper {pct(tot3['app_wh'], tot3['wh']):.1f} %")
                print('    двое из трёх, реплик (близко — <30 %, в стороне — ≥50 % от обоих): ' + ' · '.join(
                    f'{c} {cat[c]}' for c in ('все близко', 'приложение в стороне', 'эталон в стороне', 'Whisper в стороне',
                                              'все врозь', 'между') if cat[c]))
    if not T['turns']: return
    print(f"вместе: сверено реплик {T['turns']} · расхождение {pct(T['edits'], T['ref']):.1f} % · без чисел "
          f"{pct(T['edits_nonum'], T['ref_nonum']):.1f} % · «каша» {pct(T['kasha'], T['turns']):.0f} % · говорящих в эталоне "
          f"{len(speakers)}, реплик с говорящим {T['spk_turns']}")
    if TOT3['ref'] and len(want) != 1:
        n = sum(CAT.values())
        print(f"  три распознавателя, все части (без срывов Whisper): приложение↔эталон {pct(TOT3['app_ref'], TOT3['ref']):.1f} %, "
              f"Whisper↔эталон {pct(TOT3['wh_ref'], TOT3['ref']):.1f} %, приложение↔Whisper {pct(TOT3['app_wh'], TOT3['wh']):.1f} %")
        print('  двое из трёх, все части: ' + ' · '.join(f'{c} {CAT[c]} ({pct(CAT[c], n):.0f} %)' for c in (
            'все близко', 'приложение в стороне', 'эталон в стороне', 'Whisper в стороне', 'все врозь', 'между')) + f' · всего {n}')
    if LAY and len(want) != 1:
        print('  по громкости в эталоне, все части (реплик · расхождение · «каша»): ' + '; '.join(
            f"{name} {g['turns']} · {pct(g['edits'], g['ref']):.0f} % · {pct(g['kasha'], g['turns']):.0f} %"
            for name, g in sorted(LAY.items(), key=lambda x: -x[1]['turns'])))
    print(f"  пометки: помечено слов {T['marked']}, из них расходятся {T['marked_wrong']} · расходящихся {T['wrong']}, "
          f"из них помечено {T['wrong_marked']}")
    res = {g: chrf_ci(p) for g, p in TR.items()}
    if res['все']:
        print('  перевод приложения к переводу эталона, chrF: ' + ' · '.join(
            f"{g} ({len(TR[g])}) {res[g][0]:.1f}±{res[g][1]:.1f}" for g in TR if res[g]) +
            '  [чисто — расхождение <30 %, каша — ≥50 %]')
    elif TR['все']:
        print(f"  перевод: пар {len(TR['все'])}, chrF не посчитан — нужен .venv/bin/python (sacrebleu)")


if __name__ == '__main__':
    main()
