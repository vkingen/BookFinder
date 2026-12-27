"""Data files for the Android app, made from this PC's copy: python tools/make_android_assets.py [photo ...]

Photos are optional. Their text, catalogue answers and results become a test that checks the
Android version identifies the same books as this one.
"""
import gzip
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).parent.parent
sys.path.insert(0, str(ROOT))
import wordfreq  # noqa: E402

from magicfinder import bogbasen, catalogue, identify, matcher, reader  # noqa: E402

APP = ROOT / "android/app/src"


def pack(path: Path, text: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(gzip.compress(text.encode(), 9, mtime=0))
    print(path.relative_to(ROOT), path.stat().st_size // 1024, "KB")


def word_lists():
    da, en = wordfreq.top_n_list("da", 200000), wordfreq.top_n_list("en", 200000)
    plain = lambda w: re.fullmatch("[a-z]+", w)
    danish = [w for w in da if re.search("[æøå]", w)]
    common = [w for w in da if plain(w) and wordfreq.zipf_frequency(w, "da") > 3]
    known = sorted({w for w in da if plain(w) and "o" in w and wordfreq.zipf_frequency(w, "da") >= 1.5}
                   | {w for w in en if plain(w) and "o" in w and wordfreq.zipf_frequency(w, "en") >= 1.5})
    pack(APP / "main/assets/words.gzip", "\n".join(" ".join(x) for x in (danish, common, known)))


def listings():
    con = bogbasen.connect()
    rows = con.execute("SELECT id, slug FROM listing ORDER BY id").fetchall()
    made = con.execute("SELECT value FROM meta WHERE key='indexed'").fetchone()[0]
    con.close()
    pack(APP / "main/assets/listings.gzip", f"{int(float(made))}\n" + "\n".join(f"{i} {s}" for i, s in rows))


def parity(photos):
    answers, cases, original = {}, [], catalogue._cached

    def record(key, fetch):
        answers[key] = original(key, fetch)
        return answers[key]
    catalogue._cached = record
    for p in photos:
        lines = reader.read_text(reader.load_image(Path(p).read_bytes()))
        books, healthy = identify.identify(lines)
        assert healthy, p
        cases.append(dict(name=Path(p).stem, lines=[dict(text=l.text, alt=l.alt, box=l.box) for l in lines],
                          books=[dict(title=b["title"], author=b["author"], sure=b["sure"], lines=b["line_ids"]) for b in books]))
    slugs = ["Kald englene frem, på Ærø!", "Bevidsthed uden grænser", "Émile Zola's  bog"]
    pairs = [("udodeligheden", "udodelighden"), ("prins", "prinssi"), ("verner", "romer"), ("wilber", "wilbur")]
    words = ["sporgsmäl", "sjalen", "granser", "mand", "ojenhojde", "udodeligheden", "wilber", "coaching", "hojder"]
    pack(APP / "test/resources/parity.gzip", json.dumps(dict(
        cases=cases, answers=answers, slugs={s: matcher.slugify(s) for s in slugs},
        ratios=[[a, b, identify.fuzz.ratio(a, b), identify.fuzz.token_set_ratio(a, b + " " + a)] for a, b in pairs],
        spellings={w: identify.spellings(w) for w in words}), ensure_ascii=False))


word_lists()
listings()
if sys.argv[1:]:
    parity(sys.argv[1:])
