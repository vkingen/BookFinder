"""Read text and barcodes from a photo, locally, and group text lines into rows (one spine or line)."""
import io
import math
import re
import threading
from dataclasses import dataclass, field

import numpy as np
import zxingcpp
from PIL import Image, ImageOps

MAX_SIDE = 4000
DETECT_SIDE = 2560

_engine = None
_lock = threading.Lock()


@dataclass
class Line:
    text: str
    box: list  # four [x, y] corners, first edge along the reading direction
    score: float = 1.0
    alt: str = ""  # a different reading of the same line, at another size
    centre: tuple = field(init=False)
    axis: tuple = field(init=False)
    length: float = field(init=False)
    height: float = field(init=False)

    def __post_init__(self):
        p = self.box
        e1 = (p[1][0] - p[0][0], p[1][1] - p[0][1])
        e2 = (p[3][0] - p[0][0], p[3][1] - p[0][1])
        a, b = math.hypot(*e1), math.hypot(*e2)
        long, self.length, self.height = (e1, a, b) if a >= b else (e2, b, a)
        n = self.length or 1
        self.axis = (long[0] / n, long[1] / n)
        self.centre = (sum(q[0] for q in p) / 4, sum(q[1] for q in p) / 4)

    @property
    def vertical(self):
        return abs(self.axis[1]) > abs(self.axis[0])


def load_image(data: bytes) -> Image.Image:
    img = ImageOps.exif_transpose(Image.open(io.BytesIO(data))).convert("RGB")
    img.thumbnail((MAX_SIDE, MAX_SIDE))
    return img


def read_text(img: Image.Image) -> list[Line]:
    """Small photos are read twice, as they are and enlarged. Each reading gets some lines right
    that the other misses, so a line keeps both when they differ."""
    base = _read(img)
    if max(img.size) >= 1800:
        return base
    big = _read(img.resize((img.width * 2, img.height * 2), Image.LANCZOS))
    lines = [Line(l.text, [[x / 2, y / 2] for x, y in l.box], l.score) for l in big]
    fresh = []
    for b in base:
        same = [l for l in lines if l.vertical == b.vertical and _overlaps(l, b)]
        if not same:
            fresh.append(b)
        for l in same:
            if b.text != l.text:
                l.alt = f"{l.alt} {b.text}".strip()
    return lines + fresh


def _overlaps(a: Line, b: Line) -> bool:
    along, across = _offsets(a, b)
    return abs(across) < 0.5 * min(a.height, b.height) and abs(along) < 0.4 * (a.length + b.length)


def _read(img: Image.Image) -> list[Line]:
    global _engine
    with _lock:
        if _engine is None:
            from rapidocr import LangRec, ModelType, OCRVersion, RapidOCR
            _engine = RapidOCR(params={
                "Det.ocr_version": OCRVersion.PPOCRV5, "Det.model_type": ModelType.MOBILE,
                "Det.limit_side_len": DETECT_SIDE, "Det.limit_type": "max",
                "Rec.ocr_version": OCRVersion.PPOCRV5, "Rec.model_type": ModelType.MOBILE,
                "Rec.lang_type": LangRec.LATIN,
                "Global.max_side_len": MAX_SIDE, "Global.text_score": 0.5,
            })
        r = _engine(np.asarray(img)[:, :, ::-1])
    if r.boxes is None:
        return []
    return [Line(t.strip(), [[float(x), float(y)] for x, y in b], float(s))
            for b, t, s in zip(r.boxes, r.txts, r.scores) if t.strip()]


def isbn_ok(s: str) -> bool:
    if re.fullmatch(r"97[89]\d{10}", s):
        return sum(int(c) * (3 if i % 2 else 1) for i, c in enumerate(s)) % 10 == 0
    if re.fullmatch(r"\d{9}[\dX]", s):
        return sum((10 if c == "X" else int(c)) * (10 - i) for i, c in enumerate(s)) % 11 == 0
    return False


def read_isbns(img: Image.Image, lines: list[Line]) -> list[str]:
    found = [b.text for b in zxingcpp.read_barcodes(img)]
    for line in lines:
        for text in (line.text, line.alt):
            if re.search("[I1l]SBN", text, re.I):  # digits misread as letters
                text = re.sub("[I1l]SBN", " ", text, flags=re.I).translate(str.maketrans("OolI", "0011"))
            found += re.findall(r"(?:97[89][-–—. ]{0,3})?(?:\d[-–—. ]{0,3}){9}[\dXx]", text)
    out = []
    for f in found:
        s = re.sub(r"[^\dX]", "", f.upper())
        if isbn_ok(s) and s not in out:
            out.append(s)
    return out


def _offsets(a: Line, b: Line):
    """Position of b relative to a, along and across a's reading axis."""
    dx, dy = b.centre[0] - a.centre[0], b.centre[1] - a.centre[1]
    return dx * a.axis[0] + dy * a.axis[1], dx * a.axis[1] - dy * a.axis[0]


def same_row(a: Line, b: Line) -> bool:
    if a.vertical != b.vertical:
        return False
    ref, other = (a, b) if a.length >= b.length else (b, a)
    along, across = _offsets(ref, other)
    gap = abs(along) - (a.length + b.length) / 2
    big = max(a.height, b.height)
    return abs(across) < 0.6 * big and gap < 9 * big


def stacked(a: Line, b: Line) -> bool:
    """True for neighbouring parallel lines, such as a title split over two lines."""
    if a.vertical != b.vertical:
        return False
    ref, other = (a, b) if a.length >= b.length else (b, a)
    along, across = _offsets(ref, other)
    overlap = (a.length + b.length) / 2 - abs(along)
    return (abs(across) < (0.75 if a.vertical else 1.1) * (a.height + b.height)
            and overlap > 0.4 * min(a.length, b.length)
            and max(a.height, b.height) < 2.5 * min(a.height, b.height))


def rows(lines: list[Line]) -> list[list[int]]:
    parent = list(range(len(lines)))

    def root(i):
        while parent[i] != i:
            i = parent[i]
        return i

    for i in range(len(lines)):
        for j in range(i):
            if same_row(lines[i], lines[j]):
                parent[root(i)] = root(j)
    groups: dict[int, list[int]] = {}
    for i in range(len(lines)):
        groups.setdefault(root(i), []).append(i)
    return list(groups.values())
