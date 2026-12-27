"""Bogbasen: local title index (from its published sitemaps) and polite page lookups.

robots.txt asks for 10 s between requests and disallows /search. Both are respected here:
every request goes through one throttle, and /search is only ever opened by the user.
"""
import html
import re
import sqlite3
import threading
import time
from pathlib import Path

import httpx

BASE = "https://bogbasen.dk"
CRAWL_DELAY = 10.0
INDEX_MAX_AGE = 7 * 86400
PAGE_MAX_AGE = 14 * 86400

DB = Path(__file__).parent.parent / "data" / "magicfinder.db"

_throttle = threading.Lock()
_last_request = 0.0


def connect() -> sqlite3.Connection:
    DB.parent.mkdir(exist_ok=True)
    con = sqlite3.connect(DB, timeout=30)
    con.executescript(
        """
        CREATE TABLE IF NOT EXISTS listing(id INTEGER PRIMARY KEY, slug TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS page(id INTEGER PRIMARY KEY, title TEXT, author TEXT, year TEXT,
            publisher TEXT, price INTEGER, fetched REAL NOT NULL);
        CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT);
        """
    )
    return con


def _get(path: str) -> str:
    """GET with at least CRAWL_DELAY between requests, across all threads."""
    global _last_request
    with _throttle:
        wait = _last_request + CRAWL_DELAY - time.monotonic()
        if _last_request and wait > 0:
            time.sleep(wait)
        try:
            r = httpx.get(BASE + path, timeout=30, follow_redirects=True)
            r.raise_for_status()
            return r.text
        finally:
            _last_request = time.monotonic()


def parse_sitemap(xml: str) -> list[tuple[int, str]]:
    return [(int(i), s) for i, s in re.findall(r"showBook\?id=(\d+)-([^<]*)</loc>", xml)]


def index_age() -> float | None:
    con = connect()
    try:
        row = con.execute("SELECT value FROM meta WHERE key='indexed'").fetchone()
        return time.time() - float(row[0]) if row else None
    finally:
        con.close()


def build_index(progress=lambda done, total: None) -> int:
    """Download every sitemap, then swap the index in one go so a failure keeps the old one."""
    names = re.findall(r"<loc>https?://[^/]+(/sitemap\d+\.xml)", _get("/sitemap.xml"))
    if not names:
        raise RuntimeError("Bogbasen's listing index had no files in it")
    rows: dict[int, str] = {}
    for n, name in enumerate(names):
        progress(n, len(names))
        rows.update(parse_sitemap(_get(name)))
    if not rows:
        raise RuntimeError("Bogbasen's listing index was empty")
    con = connect()
    try:
        with con:
            con.execute("DELETE FROM listing")
            con.executemany("INSERT INTO listing VALUES(?,?)", rows.items())
            con.execute("INSERT OR REPLACE INTO meta VALUES('indexed',?)", (str(time.time()),))
    finally:
        con.close()
    return len(rows)


def parse_page(source: str) -> dict:
    """Read the main listing on a showBook page. Other books are linked above it, so start
    at the 'Senest opdateret' line."""
    t = re.sub(r"(?s)<(script|style).*?</\1>", "", source)
    t = html.unescape(re.sub(r"<[^>]+>", "\n", t))
    lines = [x.strip() for x in t.split("\n") if x.strip()]
    start = next((i for i, x in enumerate(lines) if x.startswith("Senest opdateret")), None)
    out = dict(title=None, author=None, year=None, publisher=None, price=None)
    if start is None:
        return out
    block = lines[start + 1:]
    end = next((i for i, x in enumerate(block) if x.startswith("Senest opdateret")), len(block))
    block = block[:end]
    if not block:
        return out
    out["title"] = block[0]

    def after(label):
        for i, x in enumerate(block[:-1]):
            if x.lower() == label:
                return block[i + 1]

    out["author"] = after("af")
    out["publisher"] = after("på forlaget")
    year = after("udgave fra")
    out["year"] = year if year and re.fullmatch(r"\d{4}", year) else None
    m = re.match(r"([\d.]+)(?:,\d+)?\s*kr", after("pris:") or "")
    out["price"] = int(m[1].replace(".", "")) if m and m[1].strip(".") else None
    return out


def cached_page(listing_id: int) -> dict | None:
    con = connect()
    try:
        con.row_factory = sqlite3.Row
        row = con.execute("SELECT * FROM page WHERE id=? AND fetched>?",
                          (listing_id, time.time() - PAGE_MAX_AGE)).fetchone()
        return dict(row) if row else None
    finally:
        con.close()


def fetch_page(listing_id: int, slug: str) -> dict:
    hit = cached_page(listing_id)
    if hit:
        return hit
    p = parse_page(_get(f"/showBook?id={listing_id}-{slug}"))
    con = connect()
    try:
        with con:
            con.execute("INSERT OR REPLACE INTO page VALUES(?,?,?,?,?,?,?)",
                        (listing_id, p["title"], p["author"], p["year"], p["publisher"], p["price"], time.time()))
    finally:
        con.close()
    return {"id": listing_id, **p}


if __name__ == "__main__":
    print("listings:", build_index(lambda d, t: print(f"file {d + 1} of {t}", flush=True)))
