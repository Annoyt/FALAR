"""Облачные правки — подсказкой локальному уточнителю: набор и сравнение (results/2026-11-01-mt-cloud-memory.md).

  build ТЕЛЕФОН… --out НАБОР.json   из разговоров телефонов (папки private/<телефон>, в них chats/ и rerec.jsonl) —
                                    набор для mt_bench: проверочные реплики с прошлыми репликами (ctx) и примерами из
                                    памяти (mem — три самых похожих, mem_t — только с похожестью от 0,3); рядом —
                                    прогоны «облачная правка из памяти как есть» и «черновик» для повторов
  report НАБОР.json ПАПКА           сравнение прогонов mtmem-{base,mem,mem_t}_<напр>.json по критериям отчёта
  gloss ТЕЛЕФОН… --set НАБОР.json   шаг 2: в тот же набор — термины облачных словарей прошлых разговоров (поле gloss)
  gloss-report НАБОР.json ПАПКА     шаг 2: mtmem-gloss_<напр>.json против mtmem-base_<напр>.json
  selftest                          своя проверка норм, похожести и проверки «вобрал фон»

Частные данные: набор и прогоны — только в закрытой папке (private/), печатаются только числа.
"""
import argparse
import json
import math
import re
import statistics
import sys
import unicodedata
from collections import Counter
from pathlib import Path

WARM = 0.3          # первые 30 % правок телефона — только память
K = 3               # примеров в подсказке
TAU = 0.3           # вариант mem_t: только примеры с такой похожестью и выше
MAX_SRC = 150       # исходник примера длиннее — не берём (длина подсказки — секунды на телефоне)
DOUBT = 0.3         # реплика с такой долей неуверенных токенов — про слух, не про перевод (шаги 5–8)
NGRAMS = (3, 5)
FUZZY, MAX_WORDS = 0.12, 12   # Phrasebook: нечёткое совпадение и длина ключа «выученного»
GLOSS_MAX = 8       # TranslatorService.terms: пар в подсказке не больше восьми
CONTR = {"vc": "você", "tá": "está", "ta": "está", "pra": "para", "pro": "para o", "né": "não é", "tô": "estou",
         "to": "estou", "cadê": "onde está", "q": "que", "tb": "também"}


# ---------------------------------------------------------------- как в приложении
def norm(s):
    """Phrasebook.norm: регистр, «ё», всё, кроме букв, цифр, пробела, «'» и «-», — пробел; сокращения pt."""
    s = unicodedata.normalize("NFC", s or "").lower().replace("ё", "е")
    s = "".join(c if c.isalnum() or c.isspace() or c in "'-" else " " for c in s)
    return " ".join(CONTR.get(w, w) for w in s.split())


def lev(a, b):
    d = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        prev, d[0] = d[0], i
        for j in range(1, len(b) + 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (a[i - 1] != b[j - 1]))
    return d[len(b)]


def fuzzy(key, keys):
    """Нечёткое совпадение Phrasebook.lookup: ключ от 8 знаков, длины близки, правок меньше 12 %."""
    if len(key) < 8:
        return False
    return any(abs(len(k) - len(key)) <= 3 and lev(key, k) / max(len(key), len(k)) < FUZZY for k in keys)


def _words(s):
    """Brief.words: нижний регистр, «ё» как «е», всё, кроме букв и цифр, — граница."""
    s = unicodedata.normalize("NFC", s or "").lower().replace("ё", "е")
    return re.sub(r"[\W_]+", " ", s).split()


def _cover(w, texts, run=3):
    c = [False] * len(w)
    for t in texts or []:
        v = _words(t)
        d = [0] * (len(v) + 1)
        for i in range(len(w)):
            for j in range(len(v), 0, -1):
                d[j] = d[j - 1] + 1 if w[i] == v[j - 1] else 0
                if d[j] >= run:
                    for k in range(i - d[j] + 1, i + 1):
                        c[k] = True
    return c


def _copied(out, own, others):
    w = _words(out)
    alien, mine = _cover(w, others), _cover(w, own)
    best, cur = "", []
    for i in range(len(w) + 1):
        if i < len(w) and alien[i] and not mine[i]:
            cur.append(w[i])
            continue
        if len(" ".join(cur)) > len(best):
            best = " ".join(cur)
        cur = []
    return best


def swallowed(out, src, draft, others):
    """Brief.swallowed: ответ уточнителя, вобравший фон (None — годится)."""
    n, ref = len(out or ""), max(len(src or ""), len(draft or ""))
    if n > 2.5 * ref + 12:
        return "раздут"
    if n > 1.5 * ref + 10 and len(_copied(out, [src, draft], others)) >= 20:
        return "списан кусок"
    return None


# ---------------------------------------------------------------- похожесть
def grams(s):
    """Буквенные n-граммы внутри слов (как char_wb): слово с пробелами по краям; короткое — одним куском."""
    out = Counter()
    for w in norm(s).split():
        w = f" {w} "
        for n in range(NGRAMS[0], NGRAMS[1] + 1):
            if len(w) < n:
                out[w] += 1
                break
            for i in range(len(w) - n + 1):
                out[w[i:i + n]] += 1
    return out


class Tfidf:
    """TF-IDF (tf — 1 + ln, idf — сглаженный, вектор единичной длины) по исходникам памяти."""

    def __init__(self, docs):
        df = Counter()
        for g in docs:
            df.update(g.keys())
        n = len(docs)
        self.idf = {k: math.log((1 + n) / (1 + v)) + 1 for k, v in df.items()}
        self.idf_new = math.log(1 + n) + 1      # n-грамма, которой в памяти нет

    def vec(self, g):
        v = {k: (1 + math.log(c)) * self.idf.get(k, self.idf_new) for k, c in g.items()}
        z = math.sqrt(sum(x * x for x in v.values())) or 1.0
        return {k: x / z for k, x in v.items()}


def cos(a, b):
    if len(a) > len(b):
        a, b = b, a
    return sum(x * b.get(k, 0.0) for k, x in a.items())


# ---------------------------------------------------------------- набор
def load_phone(pdir):
    conf = {}
    rr = pdir / "rerec.jsonl"
    if rr.exists():
        for line in rr.open(encoding="utf-8"):
            r = json.loads(line)
            pr = [math.exp(v) for v in r["lp"]]
            if pr:
                conf[r["audio"]] = sum(1 for p in pr if p < 0.5) / len(pr)
    chats = []
    for f in sorted(pdir.glob("chats/*.json")):
        o = json.loads(f.read_text(encoding="utf-8"))
        ts = o.get("turns", [])
        if ts:
            chats.append({"id": str(o.get("id", f.stem)), "start": min(t["at"] for t in ts), "turns": ts,
                          "terms": [(x.get("pt", ""), x.get("ru", "")) for x in o.get("terms") or []]})
    return sorted(chats, key=lambda c: c["start"]), conf


def is_cloud(t):
    return (t.get("by") == "cloud" and (t.get("fixed") or "").strip() and (t.get("src") or "").strip()
            and not t.get("stand") and not t.get("photo"))


def one_line(s):
    return " ".join((s or "").split())


def background(turns, i):
    """Прошлые реплики разговора на языке исходника реплики i (как realset_ctx шагов 5–8): свои — как
    распознаны, чужие — нашим черновым переводом, без облачной правки."""
    lang, ctx = turns[i]["dir"][:2], []
    for p in turns[:i]:
        if p.get("stand") or p.get("photo") or not (p.get("src") or "").strip():
            continue
        text = p["src"] if p["dir"][:2] == lang else p.get("dst", "")
        if text and text.strip():
            ctx.append(text.strip())
    return ctx


def build(phones, out):
    out = Path(out)
    items = {"pt_to_ru": [], "ru_to_pt": []}
    reuse, draft = [], []
    for pdir in map(Path, phones):
        phone = pdir.name.split("-")[0]
        chats, conf = load_phone(pdir)
        mem = [{"dir": t["dir"], "src": one_line(t["src"]), "dst": one_line(t["fixed"]), "at": t["at"],
                "chat": c["id"], "key": norm(t["src"])} for c in chats for t in c["turns"] if is_cloud(t)]
        ats = sorted(m["at"] for m in mem)
        warm = ats[int(WARM * len(ats))]
        stat = Counter()
        for c in chats:
            if c["start"] < warm:
                continue
            for d in ("pt2ru", "ru2pt"):
                pool = {}
                for m in mem:   # из повторов исходника — последняя правка
                    if m["dir"] == d and m["chat"] != c["id"] and m["at"] < c["start"]:
                        if m["key"] not in pool or m["at"] > pool[m["key"]]["at"]:
                            pool[m["key"]] = m
                cand = [m for m in pool.values() if len(m["src"]) <= MAX_SRC]
                tf = Tfidf([grams(m["src"]) for m in pool.values()])
                cvec = [(m, tf.vec(grams(m["src"]))) for m in cand]
                for i, t in enumerate(c["turns"]):
                    if t["dir"] != d or not is_cloud(t):
                        continue
                    if conf.get(t.get("audio"), 0) >= DOUBT:
                        stat["плохо расслышаны"] += 1
                        continue
                    key = norm(t["src"])
                    exact = key in pool
                    new = not exact and not fuzzy(key, pool.keys())
                    v = tf.vec(grams(t["src"]))
                    near = sorted(((cos(v, mv), m["at"], m) for m, mv in cvec), key=lambda x: (-x[0], -x[1]))
                    near = [(s, m) for s, _, m in near[:K] if s > 0]
                    iid = f"{phone}:{c['id']}:{i}"
                    src, tgt = d[:2], d[3:]
                    items["pt_to_ru" if d == "pt2ru" else "ru_to_pt"].append({
                        "id": iid, src: one_line(t["src"]), tgt: one_line(t["fixed"]), "ctx": background(c["turns"], i),
                        "mem": [[m["src"], m["dst"]] for _, m in near],
                        "mem_t": [[m["src"], m["dst"]] for s, m in near if s >= TAU],
                        "sim": [round(s, 4) for s, _ in near], "new": new, "exact": exact,
                        "draft": one_line(t.get("dst", "")), "phone": phone, "pool": len(pool)})
                    stat[f"{d} {'новые' if new else 'повторы'}"] += 1
                    if exact and len(key.split()) <= MAX_WORDS:   # ключ «выученного»: точный, до 12 слов
                        base = {"set": "real", "id": iid, "src": one_line(t["src"]), "ref": one_line(t["fixed"]), "dir": d}
                        reuse.append(dict(base, hyp=pool[key]["dst"]))
                        draft.append(dict(base, hyp=one_line(t.get("dst", ""))))
        print(f"{phone}: правок в памяти {len(mem)}, разговоров {len(chats)}, проверочные — из разговоров после первых "
              f"{WARM:.0%} правок; " + ", ".join(f"{k} {v}" for k, v in sorted(stat.items())))
    out.write_text(json.dumps(items, ensure_ascii=False))
    for name, rows in (("reuse", reuse), ("draft", draft)):
        (out.parent / f"mtmem-{name}.json").write_text(json.dumps({"summary": {"engine": name}, "results": rows},
                                                                 ensure_ascii=False, indent=1))
    for k, v in items.items():
        new = [x for x in v if x["new"]]
        top = sorted(x["sim"][0] if x["sim"] else 0 for x in new)
        print(f"{k}: всего {len(v)}, новых {len(new)}; похожесть ближайшего у новых: медиана "
              f"{statistics.median(top):.2f}, от {TAU} — {sum(s >= TAU for s in top)}; примеров в mem_t в среднем "
              f"{statistics.mean(len(x['mem_t']) for x in new):.2f}; память — медиана {statistics.median(x['pool'] for x in v)}")
    print(f"повторы с той же фразой в «выученном» (до {MAX_WORDS} слов): {len(reuse)}")


def gloss(phones, setfile):
    """Шаг 2: термины облачных словарей (поле terms разговора) из разговоров того же телефона, начатых раньше
    разговора реплики. Повтор по португальской стороне заменяет прежнюю пару, как Chats.addTerms. В подсказку — пары,
    чья сторона исходника стоит в нормализованном исходнике целым словом (словами), как TranslatorService.terms,
    не больше восьми."""
    setfile = Path(setfile)
    S = json.loads(setfile.read_text(encoding="utf-8"))
    chats = {}
    for pdir in map(Path, phones):
        chats[pdir.name.split("-")[0]] = load_phone(pdir)[0]
    cover = Counter()
    for key, items in S.items():
        src = key[:2]
        for x in items:
            phone, cid, _ = x["id"].split(":")
            cs = chats[phone]
            start = next(c["start"] for c in cs if c["id"] == cid)
            pool = {}
            for c in cs:
                if c["id"] != cid and c["start"] < start:
                    for pt, ru in c["terms"]:
                        if pt.strip() and ru.strip():
                            pool[norm(pt)] = (pt.strip(), ru.strip())
            low = " " + norm(x[src]) + " "
            got = []
            for pt, ru in pool.values():
                a, b = (pt, ru) if src == "pt" else (ru, pt)
                if norm(a) and f" {norm(a)} " in low and len(got) < GLOSS_MAX:
                    got.append([a, b])
            x["gloss"] = got
            cover[key] += bool(got)
            cover[key + " пар"] += len(got)
            cover[key + " словарь"] += len(pool)
    setfile.write_text(json.dumps(S, ensure_ascii=False))
    for key, items in S.items():
        print(f"{key}: реплик {len(items)}, с терминами {cover[key]} ({100 * cover[key] / len(items):.0f} %), пар в "
              f"среднем у них {cover[key + ' пар'] / max(1, cover[key]):.1f}; словарь прошлых разговоров — в среднем "
              f"{cover[key + ' словарь'] / len(items):.0f} пар")


# ---------------------------------------------------------------- сравнение
def report(setfile, work):
    sys.path.insert(0, str(Path(__file__).parent))
    import mt_metrics as mm
    work = Path(work)
    S = json.loads(Path(setfile).read_text(encoding="utf-8"))
    level, n_boot = 0.975, 10000

    def fmt(title, r, metric="COMET"):
        c = r[metric]
        f = ".4f" if metric == "COMET" else ".1f"
        return (f"{title:44s} n={r['n']:3d}: {metric} {c['A']:{f}} → {c['B']:{f}} Δ {c['delta']:+{f}} "
                f"[{c['ci95'][0]:+{f}}; {c['ci95'][1]:+{f}}] p={c['p']:.3f}")

    verdict = {}
    for d, key in (("pt2ru", "pt_to_ru"), ("ru2pt", "ru_to_pt")):
        src, tgt = d[:2], d[3:]
        byid = {x["id"]: x for x in S[key]}
        new = {i for i, x in byid.items() if x["new"]}
        rep = set(byid) - new
        base = work / f"mtmem-base_{d}.json"
        runs = {arm: json.loads((work / f"mtmem-{arm}_{d}.json").read_text())["results"] for arm in ("base", "mem", "mem_t")}
        print(f"== {d}: новых {len(new)}, повторов {len(rep)}")
        for arm in ("mem", "mem_t"):
            r = mm.compare(base, work / f"mtmem-{arm}_{d}.json", n_boot=n_boot, ci=level, ids=new)["real"]
            print(fmt(f"{arm} против base, новые", r))
            print(fmt(f"{arm} против base, новые", r, "chrF"))
            verdict.setdefault(arm, {})[d] = r["COMET"]
            if rep:
                rr = mm.compare(base, work / f"mtmem-{arm}_{d}.json", n_boot=n_boot, ci=level, ids=rep)["real"]
                print(fmt(f"{arm} против base, повторы", rr))
        # по похожести ближайшего примера у новых — трети
        top = sorted((byid[i]["sim"][0] if byid[i]["sim"] else 0, i) for i in new)
        for k in range(3):
            part = {i for _, i in top[k * len(top) // 3:(k + 1) * len(top) // 3]}
            lo, hi = top[k * len(top) // 3][0], top[(k + 1) * len(top) // 3 - 1][0]
            r = mm.compare(base, work / f"mtmem-mem_{d}.json", n_boot=n_boot, ci=level, ids=part)["real"]
            print(fmt(f"mem, новые, похожесть {lo:.2f}–{hi:.2f}", r))
        # «вобрал фон» и длина подсказки — на новых
        for arm, rs in runs.items():
            bad, ptok = Counter(), []
            for r in rs:
                if r["id"] not in new:
                    continue
                x = byid[r["id"]]
                ex = x.get(arm, []) if arm != "base" else []
                why = swallowed(r["hyp"], x[src], x["draft"], x["ctx"] + [s for p in ex for s in p])
                if why:
                    bad[why] += 1
                if "ptok" in r:
                    ptok.append(r["ptok"])
            q = sorted(ptok)
            print(f"   {arm}: отброшено проверкой {sum(bad.values())} ({', '.join(f'{k} {v}' for k, v in bad.items()) or '—'}); "
                  f"токенов в подсказке: медиана {statistics.median(q) if q else 0}, 90 % — {q[int(0.9 * len(q))] if q else 0}")
            verdict.setdefault("bad", {}).setdefault(d, {})[arm] = sum(bad.values())
        verdict.setdefault("n", {})[d] = len(new)
    print("== критерии (на новых, порог p < 0,025)")
    for arm in ("mem", "mem_t"):
        v = verdict[arm]
        gain = any(c["delta"] >= 0.01 and c["p"] < 0.025 for c in v.values())
        harm = any(c["delta"] <= -0.005 and c["p"] < 0.025 for c in v.values())
        copy = all(verdict["bad"][d][arm] <= verdict["bad"][d]["base"] + 0.01 * verdict["n"][d] for d in v)
        print(f"{arm}: польза {'да' if gain else 'нет'} · вред {'есть' if harm else 'нет'} · не списывает "
              f"{'да' if copy else 'нет'} → {'ПРОШЁЛ' if gain and not harm and copy else 'не прошёл'}")
    # облачная правка из памяти как есть против черновика — повторы, оба направления вместе
    pr, pd = work / "mtmem-reuse.json", work / "mtmem-draft.json"
    if pr.exists() and json.loads(pr.read_text())["results"]:
        r = mm.compare(pd, pr, n_boot=n_boot)["real"]
        print(fmt("правка из памяти против черновика, повторы", r))
        ok = r["n"] >= 20 and r["COMET"]["delta"] >= 0.02 and r["COMET"]["p"] < 0.05
        print(f"со второго повтора: {'ПРОШЛО' if ok else 'не прошло' if r['n'] >= 20 else 'мало повторов — без решения'}")


def report_gloss(setfile, work):
    """Шаг 2: Г (термины прошлых разговоров) против Б — на репликах, где термины нашлись (главное), и на всех."""
    sys.path.insert(0, str(Path(__file__).parent))
    import mt_metrics as mm
    work = Path(work)
    S = json.loads(Path(setfile).read_text(encoding="utf-8"))
    res = {}
    for d, key in (("pt2ru", "pt_to_ru"), ("ru2pt", "ru_to_pt")):
        src = d[:2]
        byid = {x["id"]: x for x in S[key]}
        hit = {i for i, x in byid.items() if x.get("gloss")}
        a, b = work / f"mtmem-base_{d}.json", work / f"mtmem-gloss_{d}.json"
        for title, ids in (("с терминами", hit), ("все", set(byid))):
            r = mm.compare(a, b, n_boot=10000, ids=ids)["real"]
            c, f = r["COMET"], r["chrF"]
            print(f"{d} {title:12s} n={r['n']:3d}: COMET {c['A']:.4f} → {c['B']:.4f} Δ {c['delta']:+.4f} "
                  f"[{c['ci95'][0]:+.4f}; {c['ci95'][1]:+.4f}] p={c['p']:.3f} · chrF Δ {f['delta']:+.1f}")
            if title == "с терминами":
                res[d] = (c, len(ids))
        for arm, path in (("base", a), ("gloss", b)):
            bad, ptok = 0, []
            for r in json.loads(path.read_text())["results"]:
                if r["id"] in hit:
                    x = byid[r["id"]]
                    ex = x["gloss"] if arm == "gloss" else []
                    bad += swallowed(r["hyp"], x[src], x["draft"], x["ctx"] + [s for p in ex for s in p]) is not None
                    ptok.append(r.get("ptok", 0))
            q = sorted(ptok)
            print(f"   {arm}: отброшено проверкой {bad} из {len(q)}; токенов в подсказке: медиана "
                  f"{statistics.median(q) if q else 0}, 90 % — {q[int(0.9 * len(q))] if q else 0}")
            res.setdefault("bad", {}).setdefault(d, {})[arm] = bad
    gain = any(c["delta"] >= 0.01 and c["p"] < 0.05 for c, _ in (res["pt2ru"], res["ru2pt"]))
    harm = any(c["delta"] <= -0.005 and c["p"] < 0.05 for c, _ in (res["pt2ru"], res["ru2pt"]))
    copy = all(res["bad"][d]["gloss"] <= res["bad"][d]["base"] + 0.01 * res[d][1] for d in ("pt2ru", "ru2pt"))
    print(f"критерии (с терминами, p < 0,05): польза {'да' if gain else 'нет'} · вред {'есть' if harm else 'нет'} · "
          f"не списывает {'да' if copy else 'нет'} → {'ПРОШЁЛ' if gain and not harm and copy else 'не прошёл'}")


def selftest():
    assert norm("Tá bom, VC vem?") == "está bom você vem"
    assert norm("Ёлка — ёж!") == "елка еж"
    assert lev("kitten", "sitting") == 3
    assert fuzzy("onde fica a farmacia", ["onde fica a farmácia"]) and not fuzzy("bom dia", ["bom dia!"])
    g = grams("Bom dia")
    assert g[" bo"] == 1 and g["dia "] == 1 and g[" dia "] == 1
    tf = Tfidf([grams("onde fica a farmácia"), grams("quanto custa"), grams("bom dia")])
    a, b = tf.vec(grams("onde fica a farmácia?")), tf.vec(grams("onde é a farmácia"))
    assert abs(cos(a, a) - 1) < 1e-9 and cos(a, b) > cos(a, tf.vec(grams("quanto custa")))
    # Brief.swallowed: раздутый ответ и списанный кусок фона (BriefTest)
    assert swallowed("Привет", "Oi", "Привет", []) is None
    assert swallowed("x" * 40, "Oi", "Привет", []) == "раздут"
    bg = ["Мы завтра едем на вокзал за билетами на автобус"]
    assert swallowed("Да. Мы завтра едем на вокзал за билетами", "Sim, vamos amanhã", "Да, едем", bg) == "списан кусок"
    assert swallowed("Да, мы едем", "Sim, vamos", "Да, едем", bg) is None
    print("mt_memory: самопроверка прошла")


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    b.add_argument("phones", nargs="+")
    b.add_argument("--out", required=True)
    r = sub.add_parser("report")
    r.add_argument("setfile")
    r.add_argument("work")
    g = sub.add_parser("gloss")
    g.add_argument("phones", nargs="+")
    g.add_argument("--set", required=True)
    gr = sub.add_parser("gloss-report")
    gr.add_argument("setfile")
    gr.add_argument("work")
    sub.add_parser("selftest")
    a = ap.parse_args()
    if a.cmd == "build":
        build(a.phones, a.out)
    elif a.cmd == "report":
        report(a.setfile, a.work)
    elif a.cmd == "gloss":
        gloss(a.phones, a.set)
    elif a.cmd == "gloss-report":
        report_gloss(a.setfile, a.work)
    else:
        selftest()


if __name__ == "__main__":
    main()
