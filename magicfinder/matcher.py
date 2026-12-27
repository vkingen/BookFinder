"""Find a known book among Bogbasen's listings, and check that a listing has the right author."""
import re
import unicodedata
from collections import defaultdict

from rapidfuzz import fuzz, process

PUBLISHERS = {
    "gyldendal", "gyldendals", "gyldendals-bogklub", "gyldendals-bogklubber", "politiken", "politikens-forlag",
    "lindhardt-og-ringhof", "rosinante", "people-s-press", "peoples-press", "gad", "gads-forlag", "borgen",
    "forum", "munksgaard", "tiderne-skifter", "samleren", "aschehoug", "hans-reitzel", "hans-reitzels-forlag",
    "cicero", "modtryk", "klim", "turbine", "carlsen", "samlerens-bogklub", "roman", "krimi", "noveller",
    "digte", "bogklubben", "lademann", "fremad", "hoest-soen", "host-son", "jp-politikens-hus", "bind", "del",
}
MIN_SCORE = 88


def slugify(text: str) -> str:
    """Same style as Bogbasen's own links: ae for æ, o for ø, a for å."""
    t = text.lower().replace("æ", "ae").replace("ø", "o").replace("å", "a").replace("ß", "ss")
    t = unicodedata.normalize("NFKD", t).encode("ascii", "ignore").decode()
    return re.sub(r"[^a-z0-9]+", "-", t).strip("-")


class TitleIndex:
    def __init__(self, listings):
        self.titles: dict[str, list[int]] = defaultdict(list)
        for i, slug in listings:
            s = re.sub(r"-+", "-", slug).strip("-")
            if s:
                self.titles[s].append(i)
        self.by_token: dict[str, list[str]] = defaultdict(list)
        for s in self.titles:
            for t in set(s.split("-")):
                self.by_token[t].append(s)
        self.vocab = [t for t in self.by_token if len(t) >= 5]

    def _token(self, t: str) -> str | None:
        if t in self.by_token:
            return t
        if len(t) >= 5:
            hit = process.extractOne(t, self.vocab, scorer=fuzz.ratio, score_cutoff=80)
            if hit:
                return hit[0]
        return None

    def search(self, text: str, limit: int = 8) -> list[tuple[str, float]]:
        """Titles equal to, or starting with, the text. Allows small reading errors."""
        q = slugify(text)
        letters = re.sub(r"[^a-z]", "", q)
        if len(letters) < 4 or q in PUBLISHERS:
            return []
        known = [t for t in map(self._token, q.split("-")) if t and len(t) > 1]
        if not known:
            return []
        known.sort(key=lambda t: len(self.by_token[t]))
        pool = set(self.by_token[known[0]])
        if len(known) > 1:
            pool |= set(self.by_token[known[1]]) if len(self.by_token[known[1]]) < 5000 else set()
        n = len(q.split("-"))
        out = []
        for s in pool:
            parts = s.split("-")
            score = fuzz.ratio(q, s)
            if len(parts) > n:  # listing carries a subtitle
                score = max(score, fuzz.ratio(q, "-".join(parts[:n])) - 1)
            if score >= MIN_SCORE:
                out.append((s, score))
        out.sort(key=lambda x: (-x[1], len(x[0])))
        return out[:limit]


def surnames(people) -> frozenset[str]:
    """"Kidde, Harald" and "Harald Kidde" both give kidde."""
    out = set()
    for person in people:
        name = re.sub(r"\(.*?\)|\[.*?\]", "", person)
        parts = slugify(name.split(",")[0]).split("-")
        out |= set(parts) if "," not in name and len(parts) > 4 else {parts[-1]}  # "photos by Per Kjærbye ..."
    return frozenset(s for s in out if len(s) > 2)


def author_seen(author: str | None, people) -> bool:
    """Is the listing's author one of these people? First names alone never count."""
    if not author:
        return False
    have = surnames(people)
    names = re.split(r"\s*(?:;|&| og |/|,)\s*", re.sub(r"\(.*?\)", "", author))  # several authors, or "Last, First"
    last = [slugify(n).split("-")[-1] for n in names]
    return any(len(s) > 2 and fuzz.ratio(s, h) >= (85 if len(s) > 4 else 100) for s in last for h in have)


def listings_for(index: TitleIndex, title: str, limit: int) -> list[tuple[int, str]]:
    """(listing id, slug), newest first, one per distinct title before seconds, because a common
    title such as "Storken" covers several different books."""
    ids = [(s, sorted(index.titles[s], reverse=True)) for s, _ in index.search(title)]
    return [(i[n], s) for n in range(limit) for s, i in ids if n < len(i)][:limit]
