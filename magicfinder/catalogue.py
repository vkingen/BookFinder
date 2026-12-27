"""Royal Danish Library catalogue: which book is this? By ISBN, or by words read on the book."""
import json
import re
import threading
import time
import xml.etree.ElementTree as ET

import httpx

from . import bogbasen

URL = "https://kbdk-kgl.alma.exlibrisgroup.com/view/sru/45KBDK_KGL"
MARC = "{http://www.loc.gov/MARC21/slim}"
CACHE_AGE = 60 * 86400
_slots = threading.Semaphore(4)  # keep the load on the library low
_client = httpx.Client(timeout=20)


def _clean(s: str | None) -> str | None:
    s = re.sub(r"\s+", " ", s or "").strip(" :/;,.=")
    return s or None


def parse_records(xml: str) -> list[dict]:
    out = []
    for rec in ET.fromstring(xml).iter(f"{MARC}record"):
        leader = rec.findtext(f"{MARC}leader") or ""
        if len(leader) > 7 and (leader[6] != "a" or leader[7] not in "ms"):
            continue  # articles, recordings, manuscripts

        def subs(tag, code):
            return [_clean(e.text) for e in rec.findall(
                f"{MARC}datafield[@tag='{tag}']/{MARC}subfield[@code='{code}']") if _clean(e.text)]

        title = next(iter(subs("245", "a")), None)
        if not title:
            continue
        people = list(dict.fromkeys(subs("100", "a") + subs("700", "a")))
        years = re.findall(r"\d{4}", " ".join(subs("260", "c") + subs("264", "c")))
        out.append(dict(title=title, subtitle=next(iter(subs("245", "b")), None),
                        author=people[0] if people else next(iter(subs("245", "c")), None),
                        people=people or subs("245", "c"), year=years[0] if years else None))
    return out


def _cached(key: str, fetch) -> list[dict]:
    con = bogbasen.connect()
    try:
        con.execute("CREATE TABLE IF NOT EXISTS catalogue(query TEXT PRIMARY KEY, records TEXT, fetched REAL)")
        row = con.execute("SELECT records FROM catalogue WHERE query=? AND fetched>?",
                          (key, time.time() - CACHE_AGE)).fetchone()
    finally:
        con.close()
    if row:
        return json.loads(row[0])
    with _slots:
        records = fetch()
    con = bogbasen.connect()
    try:
        with con:
            con.execute("INSERT OR REPLACE INTO catalogue VALUES(?,?,?)", (key, json.dumps(records), time.time()))
    finally:
        con.close()
    return records


def search(query: str, limit: int = 50) -> list[dict]:
    def fetch():
        r = _client.get(URL, params={"version": "1.2", "operation": "searchRetrieve", "recordSchema": "marcxml",
                                     "maximumRecords": str(limit), "query": query})
        r.raise_for_status()
        if "<diagnostic" in r.text:
            raise ValueError(f"query refused: {query[:200]}")
        return parse_records(r.text)
    return _cached(f"{limit}|{query}", fetch)


def open_library(query: str) -> list[dict]:
    def fetch():
        r = _client.get("https://openlibrary.org/search.json", params={
            "q": query, "limit": "10", "fields": "title,subtitle,author_name,first_publish_year"})
        r.raise_for_status()
        return [dict(title=d["title"], subtitle=d.get("subtitle"), author=d["author_name"][0],
                     people=d["author_name"], year=str(d.get("first_publish_year") or "") or None)
                for d in r.json()["docs"] if d.get("author_name") and d.get("title")]
    return _cached(f"ol|{query}", fetch)


def by_isbn(isbn: str) -> dict | None:
    return next(iter(search(f"alma.isbn={isbn}", 5) or open_library(f"isbn:{isbn}")), None)
