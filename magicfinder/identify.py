"""Work out which books are in a photo.

Every line of text is tried as a title, with the text around it as possible authors. A catalogue
record only counts when its title is really there, and its author too (or the title is distinctive
enough to belong to one author only).
"""
import functools
import itertools
import logging
import math
import re
import unicodedata
from concurrent.futures import ThreadPoolExecutor

import wordfreq
from rapidfuzz import fuzz

from . import catalogue, matcher
from .matcher import PUBLISHERS, slugify
from .reader import Line, rows, stacked

log = logging.getLogger("magicfinder")
STOP = set("""og i en et den det de der som af til fra for med om paa pa at er var ikke the a an of and in to on by
for with from und der die das udgave edition oplag bind forlag red redaktion roman noveller krimi""".split())


# Printed on covers, but never the book: review sources and prizes. Publishers are in matcher.
PRESS = """kristeligt-dagblad politiken berlingske jyllands-posten information weekendavisen boersen borsen
ekstra-bladet femina alt-for-damerne euroman litteratursiden fyens-stiftstidende nordjyske the-guardian
the-new-york-times new-york-times the-times sunday-times washington-post dagens-nyheter svenska-dagbladet
vinder-af-de-gyldne-laurbaer de-gyldne-laurbaer international-bestseller bestseller""".split()


def is_noise(text: str) -> bool:
    slug = slugify(text)
    return any(fuzz.ratio(slug, n) >= 85 for n in itertools.chain(PRESS, PUBLISHERS) if len(n) > 4)


def words(text: str) -> list[str]:
    return re.findall(r"[^\W_]+", text.lower())


def content(text: str) -> list[str]:
    return [w for w in words(text) if len(w) > 2 and slugify(w) not in STOP and slugify(w) not in PUBLISHERS]


@functools.cache
def _danish() -> dict[str, list[str]]:
    """Common Danish words with æ, ø or å, keyed by how text recognition tends to misread them."""
    table: dict[str, list[str]] = {}
    for word in wordfreq.top_n_list("da", 200000):  # most frequent first
        if not re.search("[æøå]", word):
            continue
        base = word.replace("ø", "o").replace("å", "a")
        for swap in ("a", "e", "ae"):
            table.setdefault(base.replace("æ", swap), []).append(word)
    return table


def spellings(word: str) -> list[str]:
    """Text recognition often drops Danish letters: SPORGSMÄL for SPØRGSMÅL. Most likely spelling first."""
    if re.search("[øæå]", word):
        return [word]
    plain = unicodedata.normalize("NFKD", word).encode("ascii", "ignore").decode()
    options = _danish().get(plain, [])[:2]
    if re.search("[äàâáö]", word):
        options = options + [word.translate(str.maketrans("äàâáö", "ååååø"))]
    if not options and "o" in plain and wordfreq.zipf_frequency(plain, "da") < 1.5 > wordfreq.zipf_frequency(plain, "en"):
        options = [plain] + [plain[:m.start()] + "ø" + plain[m.end():] for m in re.finditer("o", plain)][:2]
    # A normal word as it stands (MAND) goes first, the restored one (MÆND) second
    options = [plain] + options if wordfreq.zipf_frequency(plain, "da") > 3 else options + [plain]
    return list(dict.fromkeys(options))[:3]


def _query(groups: list[list[str]]) -> str:
    """The catalogue mishandles brackets, so spell out each combination: a and b or a and c."""
    combos = sorted(itertools.product(*[list(enumerate(g)) for g in groups]), key=lambda c: sum(n for n, _ in c))
    return " or ".join(" and ".join(term for _, term in c) for c in combos[:6])


def _field(field: str, word: str) -> list[str]:
    return [f'alma.{field}="{w}"' for w in spellings(word)]


def _pick(ws: list[str], n: int) -> list[str]:
    """The longest words are the most telling and the fewest are needed: each may be misread."""
    return sorted(dict.fromkeys(ws), key=lambda w: -len(w))[:n]


BOOK = ['alma.mms_material_type="BK"']


def q_title(title_words, n=3):
    return _query([_field("title", w) for w in _pick(title_words, n)] + [BOOK])


def q_title_author(title_words, author_word):
    return _query([_field("title", w) for w in _pick(title_words, 3)] + [[f'alma.creator="{author_word}"'], BOOK])


def q_any(all_words, n=4):
    return _query([_field("all_for_ui", w) for w in _pick(all_words, n)] + [BOOK])


def _alike(a: str, b: str) -> bool:
    if len(a) < 4 or len(b) < 4:
        return a == b
    return fuzz.ratio(a, b) >= (80 if min(len(a), len(b)) > 5 else 75 if a[0] == b[0] else 88)


def _texts(lines: list[str]) -> list[tuple[str, int]]:
    out = [(slugify(w).replace("-", ""), n) for n, t in enumerate(lines) for w in words(t)]
    return [(w, n) for w, n in out if w]


def judge(rec: dict, lines: list[str]) -> dict | None:
    """How well does this record explain the text? None when it does not."""
    have = _texts(lines)
    author_hits, seen_author = set(), False
    for person in rec["people"]:
        name = [slugify(w) for w in words(re.sub(r"\(.*?\)|\d+", "", person)) if len(w) > 1]
        if not name:
            continue
        last = name[0] if "," in person else name[-1]
        found = {k for k, (w, _) in enumerate(have) for p in name if len(p) > 2 and _alike(p, w)}
        if len(last) > 2 and any(_alike(last, w) for w, _ in have):
            seen_author = True
            author_hits |= found
    # Main title only: spines seldom carry the subtitle
    title = re.split(r"\s[:=–-]\s|[.:;]\s|\s*[\[(/]", rec["title"])[0] or rec["title"]
    parts = [slugify(w) for w in words(title)]
    need = [p for p in parts if p and p not in STOP] or [p for p in parts if p]
    if not need:
        return None
    used, got, lead, fit, unbroken = set(), 0, 0, 0, True
    joined = "".join(w for w, _ in have)
    for p in need:
        k = next((k for k, (w, _) in enumerate(have) if k not in author_hits and k not in used and _alike(p, w)), None)
        if k is not None:
            used.add(k)
            got += len(p)
            lead += len(p) if unbroken else 0
            w = have[k][0]
            fit += min(len(p), len(w)) * fuzz.ratio(p, w) / 100  # so Prins beats the Finnish Prinssi
        elif len(p) > 7 and p in joined:  # ERHVERVS / JURA over two lines
            fit += len(p)
            got += len(p)
            used |= {k for k, (w, _) in enumerate(have) if len(w) > 3 and w in p}
        else:
            unbroken = False
    size = sum(map(len, need))
    # With the author there, part of the title is enough: spines shorten long titles, and
    # "Huckleberry Finn" is "The Adventures of Huckleberry Finn"
    partial = seen_author and got >= 10 and len(used) >= 2 and (lead == got or got / size >= 0.55)
    if not used or got < 4 or not (got / size >= 0.8 or partial):
        return None
    extra = [p for p in map(slugify, words(rec.get("subtitle") or "")) if len(p) > 3]
    extra_got = sum(len(p) for p in extra if any(_alike(p, w) for w, _ in have))
    return dict(author=seen_author, chars=got, fit=fit, cover=got / size, need=len(need), extra=extra_got,
                title_lines={have[k][1] for k in used}, lines={have[k][1] for k in used | author_hits})


def prominent(lines, i) -> list[int]:
    """Lines on the same cover as line i judging by size, largest first. The title and author are
    set in big letters and may be at opposite ends of the cover."""
    a, out = lines[i], []
    for j, b in enumerate(lines):
        if j != i and not b.vertical and b.height >= 0.35 * a.height \
                and math.dist(a.centre, b.centre) <= 9 * max(a.height, b.height):
            out.append(j)
    return sorted(out, key=lambda j: -lines[j].height)


def is_small_print(lines, i) -> bool:
    if lines[i].vertical:
        return False
    big = prominent(lines, i)
    return bool(big) and lines[i].height < 0.35 * lines[big[0]].height


def _surround(lines, i, row_list, row_of, near):
    own = set(row_list[row_of[i]])
    around = own | near[i]
    if not lines[i].vertical:
        for _ in range(3):  # a cover is a stack of lines
            around |= {k for j in list(around) for k in near[j]}
        # Small author names sit away from big titles. The catalogue decides who belongs to what.
        x, y = lines[i].centre
        flat = [j for j in range(len(lines)) if j not in around and not lines[j].vertical and content(lines[j].text)]
        around |= set(sorted(flat, key=lambda j: (lines[j].centre[0] - x) ** 2 + (lines[j].centre[1] - y) ** 2)[:4])
        around |= set([j for j in prominent(lines, i) if content(lines[j].text) and not is_noise(lines[j].text)][:6])
    else:
        around |= {k for j in list(around) for k in near[j]}
    return around


def identify(lines: list[Line]) -> tuple[list[dict], bool]:
    """Returns the books found and whether the catalogue could be reached throughout."""
    row_list = rows(lines)
    row_of = {i: r for r, m in enumerate(row_list) for i in m}
    near = {i: {j for j in range(len(lines)) if j != i and stacked(lines[i], lines[j])} for i in range(len(lines))}
    around = {i: _surround(lines, i, row_list, row_of, near) for i in range(len(lines))}
    healthy = True

    def ask(job, source=catalogue.search):
        nonlocal healthy
        query, scope = job
        try:
            return scope, source(query)
        except Exception as e:
            log.warning("catalogue search failed: %s", e)
            healthy = False
            return scope, []

    span = max((c for l in lines for p in l.box for c in p), default=1) or 1

    def apart(title, author):
        """An author close to the title beats the same name further away. 0 to about 1."""
        return min((math.dist(lines[a].centre, lines[b].centre) / span for a in title for b in author), default=0)

    def settle(found):
        """Best first. One book per piece of text, one entry per book."""
        taken, seen, out = set(), set(), []
        for b in sorted(found, key=lambda b: -b["score"]):
            r = b["record"]
            key = slugify(r["title"]), matcher.surnames(r["people"])
            if b["title_lines"] & taken or any(k[1] & key[1] and fuzz.token_set_ratio(k[0].replace("-", " "), key[0].replace("-", " ")) > 85 for k in seen):
                continue
            taken |= b["lines"]
            seen.add(key)
            out.append(b)
        return out

    def run(jobs, source=catalogue.search):
        unique = list({q: (q, s) for q, s in jobs}.values())
        found = []
        with ThreadPoolExecutor(4) as pool:
            for scope, records in pool.map(lambda job: ask(job, source), unique):
                idx = sorted(scope)
                small = {n for n, k in enumerate(idx) if is_small_print(lines, k)}
                texts = [f"{lines[k].text} {lines[k].alt}" for k in idx]
                good = [(r, v) for r in records if (v := judge(r, texts))]
                sure = [x for x in good if x[1]["author"]]
                if not sure:
                    good = [x for x in good if not x[1]["title_lines"] <= small]
                    # Without a visible author the title must be distinctive and have only one author
                    good = [x for x in good if x[1]["cover"] > 0.95 and (
                        x[1]["chars"] >= 12 or x[1]["chars"] >= 8 and x[1]["extra"] >= 10)]
                    best = max((v["chars"] for _, v in good), default=0)
                    good = [x for x in good if x[1]["chars"] == best]
                    names = {slugify(r["people"][0]).split("-")[0] for r, _ in good if r["people"]}
                    if len(names) != 1:
                        continue
                    sure = [x for x in good if x[0]["people"]]
                for r, v in sure:
                    title, used = {idx[n] for n in v["title_lines"]}, {idx[n] for n in v["lines"]}
                    found.append(dict(record=r, sure=v["author"], title_lines=title, lines=used,
                                      score=v["fit"] * v["cover"] + 8 * v["author"] + v["extra"] / 4 - 10 * apart(title, used - title)))
        return found

    first, second = [], []
    readings = [(i, t) for i, l in enumerate(lines) for t in dict.fromkeys((l.text, l.alt)) if t]
    for i, text in readings:
        w = content(text)
        if not w or is_noise(text):
            continue
        if len(w) >= 2:
            first.append((q_any(w), around[i]))
        elif len(w[0]) >= 10:
            first.append((q_title(w), around[i]))
        if len(w) >= 2 and len("".join(w)) >= 10:
            first.append((q_title(w), around[i]))
        if len(w) <= 2:  # too common on its own, so ask for it together with each nearby name
            big = [] if lines[i].vertical else prominent(lines, i)[:4]
            beside = [j for j in around[i] - {i} if not is_noise(lines[j].text)]
            x0, y0 = lines[i].centre
            close = sorted(beside, key=lambda j: math.dist(lines[j].centre, (x0, y0)))
            # Same row first, then take turns between the biggest and the closest lines
            turns = [j for pair in itertools.zip_longest([j for j in big if j in beside], close) for j in pair if j is not None]
            others = [x for j in dict.fromkeys([j for j in close if j in row_list[row_of[i]]] + turns)
                      for x in content(lines[j].text)[-2:] if not x.isdigit() and x not in w]
            first += [(q_title_author(w, x), around[i]) for x in list(dict.fromkeys(others))[:8]]
    found = run(first)

    # Second try for lines still unexplained: two or three stacked lines, and tolerance for a misread word
    known = {k for b in settle(found) if b["sure"] for k in b["lines"]}
    for i in range(len(lines)):
        if i in known or is_noise(lines[i].text):
            continue
        w = content(lines[i].text)
        if len(w) >= 3:
            for skip in _pick(w, 3):
                second.append((q_any([x for x in w if x != skip], 3), around[i]))
        for group in [{i, j} for j in near[i]] + [{i, j, k} for j in near[i] for k in near[j] - {i}]:
            w = [x for k in sorted(group) for x in content(lines[k].text)]
            if 2 <= len(w) <= 8 and not group & known:
                second.append((q_title(w), around[i]))
    found += run(second)

    # Open Library covers foreign books that the Danish catalogue lacks
    known = {k for b in settle(found) if b["sure"] for k in b["lines"]}
    third = []
    for i, text in readings:
        w = content(text)
        if i in known or not w or is_noise(text):
            continue
        row = [x for k in row_list[row_of[i]] for x in content(lines[k].text)]
        if len(w) >= 2:
            third.append((" ".join(w[:7]), around[i]))
        if 2 <= len(row) <= 8:
            third.append((" ".join(row), around[i]))
    found += run(third[:24], catalogue.open_library)

    # "Stephen Hawking" on a spine is usually its author, not a book about Hawking
    names = {slugify(w) for b in found if b["sure"] for p in b["record"]["people"] for w in words(p)}
    found = [b for b in found if not all(slugify(w) in names for w in words(b["record"]["title"]))]

    books = [dict(title=b["record"]["title"], subtitle=b["record"]["subtitle"], author=b["record"]["author"],
                  people=b["record"]["people"], sure=b["sure"], line_ids=sorted(b["lines"]),
                  title_ids=sorted(b["title_lines"])) for b in settle(found)]
    return books, healthy
