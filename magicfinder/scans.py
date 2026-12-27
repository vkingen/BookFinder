"""Scan jobs: read a photo, identify the books, then fetch price hints one page at a time."""
import html
import io
import itertools
import logging
import queue
import statistics
import threading

from PIL import UnidentifiedImageError
from rapidfuzz import fuzz

from . import bogbasen, catalogue, identify, matcher, reader

LISTINGS_PER_BOOK = 4  # by the right author
LISTINGS_TO_FIND_AUTHOR = 8
KEEP_SCANS = 20
log = logging.getLogger("magicfinder")

_scans: dict[int, dict] = {}
_ids = itertools.count(1)
_order = itertools.count()
_lookups: queue.PriorityQueue = queue.PriorityQueue()
_photos: queue.Queue = queue.Queue()
_guard = threading.RLock()

index: matcher.TitleIndex | None = None
index_state = {"state": "missing", "detail": "", "count": 0}


# ---- index ---------------------------------------------------------------

def _load_index():
    global index
    con = bogbasen.connect()
    try:
        listings = con.execute("SELECT id, slug FROM listing").fetchall()
    finally:
        con.close()
    if listings:
        index = matcher.TitleIndex(listings)
        index_state.update(state="ready", count=len(listings), detail="")


def _index_worker():
    try:
        _load_index()
        age = bogbasen.index_age()
        if age is None or age > bogbasen.INDEX_MAX_AGE:
            if index is None:
                index_state.update(state="downloading", detail="starting")
            bogbasen.build_index(lambda d, t: index_state.update(detail=f"file {d + 1} of {t}"))
            _load_index()
    except Exception as e:
        log.exception("index update failed")
        if index is None:
            index_state.update(state="failed", detail=str(e))
        else:
            index_state["detail"] = f"update failed, using the older list: {e}"


# ---- verdict -------------------------------------------------------------

def verdict(book: dict, limit: int) -> dict:
    """Pages only holds listings of this book, so any price here is a price for it."""
    prices = [p["price"] for p in book["pages"] if p["price"]]
    price = round(statistics.median(prices)) if prices else None
    if not book["known"]:
        kind = "unknown"
    elif price is None:
        kind = "waiting" if book["pending"] else "noprice"
    elif price >= limit:
        kind = "take" if book["sure"] else "maybe"
    else:
        kind = "low"
    return dict(kind=kind, price=price, samples=len(prices))


# ---- workers -------------------------------------------------------------

def _book(title, author=None, people=(), known=True, sure=True, boxes=(), isbn=None):
    return dict(title=title, author=author, people=list(people), known=known, sure=sure, boxes=list(boxes), isbn=isbn)


def _isbn_books(isbns):
    out = []
    for isbn in isbns:
        try:
            rec = catalogue.by_isbn(isbn)
        except Exception as e:
            log.warning("catalogue lookup failed for %s: %s", isbn, e)
            rec = None
        log.info("ISBN %s: %s", isbn, rec["title"] if rec else "not in the catalogues")
        out.append(_book(rec["title"], rec["author"], rec["people"], isbn=isbn) if rec
                   else _book(f"ISBN {isbn}", known=False, isbn=isbn))
    return out


def _text_books(lines):
    """Identified books, then the leftover text, one entry per row."""
    found, healthy = identify.identify(lines)
    books = [_book(b["title"], b["author"], b["people"], sure=b["sure"], boxes=[lines[i].box for i in b["line_ids"]])
             for b in found]
    used = {i for b in found for i in b["line_ids"]}
    titles = {i for b in found for i in b["title_ids"]}
    for members in reader.rows(lines):
        if titles & set(members) or used >= set(members):
            continue
        text = " ".join(lines[i].text for i in members)
        if all(identify.is_noise(lines[i].text) or len(found) == 1 and identify.is_small_print(lines, i) for i in members):
            continue  # reviews, publisher and other small print
        if sum(c.isalpha() for c in text) >= 5 and identify.content(text):
            books.append(_book(text, known=False, boxes=[lines[i].box for i in members]))
    return books, healthy


def _process(scan):
    img = reader.load_image(scan.pop("data"))
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=85)
    scan.update(image=buf.getvalue(), width=img.width, height=img.height)
    lines = reader.read_text(img)
    by_isbn = _isbn_books(reader.read_isbns(img, lines))
    books, healthy = _text_books(lines)
    # The cover text of a scanned barcode is the same book; keep the barcode version
    for b in by_isbn:
        books = [x for x in books if fuzz.ratio(matcher.slugify(x["title"]), matcher.slugify(b["title"])) < 85]
    if len(by_isbn) == 1 and by_isbn[0]["known"]:
        # A back cover: the rest is blurb and quotes, not more books
        books = [b for b in books if b["known"] and b["sure"]]
    books = by_isbn + books
    for n, b in enumerate(books):
        b["listings"] = matcher.listings_for(index, b["title"], LISTINGS_TO_FIND_AUTHOR) if b["known"] and b["people"] else []
        b.update(id=n, pages=[], failed=0, pending=len(b["listings"]))
    with _guard:
        scan.update(books=books, incomplete=not healthy, state="pricing")
        for b in books:
            for rnd, (lid, slug) in enumerate(b["listings"]):
                cached = bogbasen.cached_page(lid)
                if cached:
                    _add_page(b, cached)
                else:  # newest photo first, one page per book before second opinions
                    _lookups.put((-scan["id"], rnd, next(_order), scan["id"], b["id"], lid, slug))


def _add_page(book, page):
    with _guard:
        # Same title by someone else is another book: neither price nor link may show
        if matcher.author_seen(page["author"], book["people"]):
            book["pages"].append(page)
        book["pending"] -= 1


def _photo_worker():
    while True:
        scan = _photos.get()
        try:
            _process(scan)
        except UnidentifiedImageError:
            scan.update(state="failed", error="This file is not a photo I can open. Use JPG, PNG or WebP.")
        except Exception as e:
            log.exception("scan failed")
            scan.update(state="failed", error=f"Could not read this photo: {e}")


def _lookup_worker():
    while True:
        *_, scan_id, book_id, lid, slug = _lookups.get()
        scan = _scans.get(scan_id)
        if not scan:
            continue
        book = scan["books"][book_id]
        if len(book["pages"]) >= LISTINGS_PER_BOOK:
            with _guard:
                book["pending"] -= 1
            continue
        try:
            _add_page(book, bogbasen.fetch_page(lid, slug))
        except Exception as e:
            log.warning("listing %s failed: %s", lid, e)
            with _guard:
                book["pending"] -= 1
                book["failed"] += 1


def start():
    for target in (_index_worker, _photo_worker, _lookup_worker):
        threading.Thread(target=target, daemon=True).start()


# ---- API used by the web layer -------------------------------------------

def add(name: str, data: bytes) -> int:
    with _guard:
        sid = next(_ids)
        _scans[sid] = dict(id=sid, name=name, data=data, state="reading", books=[])
        for old in sorted(_scans)[:-KEEP_SCANS]:
            del _scans[old]
    _photos.put(_scans[sid])
    return sid


def get(sid: int) -> dict | None:
    return _scans.get(sid)


def view(sid: int, limit: int) -> dict | None:
    scan = _scans.get(sid)
    if not scan:
        return None
    with _guard:
        books = [dict(
            id=b["id"], title=b["title"], author=b["author"], isbn=b["isbn"], sure=b["sure"], boxes=b["boxes"],
            pending=b["pending"], failed=b["failed"], **verdict(b, limit),
            pages=[dict(url=f"{bogbasen.BASE}/showBook?id={p['id']}", price=p["price"],
                        **{k: html.unescape(p[k] or "") for k in ("title", "author", "year", "publisher")}) for p in b["pages"]],
        ) for b in scan["books"]]
        pending = sum(b["pending"] for b in scan["books"])
        state = "done" if scan["state"] == "pricing" and not pending else scan["state"]
        return dict(id=sid, name=scan["name"], state=state, error=scan.get("error"), incomplete=scan.get("incomplete", False),
                    width=scan.get("width"), height=scan.get("height"), pending=pending, books=books)
