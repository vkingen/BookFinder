import pytest

from magicfinder import bogbasen, catalogue, identify, matcher, reader, scans
from magicfinder.reader import Line


def spine(text, x, y0, y1, up=False):
    w = 40
    box = [[x + w, y0], [x + w, y1], [x, y1], [x, y0]]
    return Line(text, box[::-1] if up else box)


def flat(text, x, y, w, h=40):
    return Line(text, [[x, y], [x + w, y], [x + w, y + h], [x, y + h]])


INDEX = matcher.TitleIndex([
    (1, "storken-en-kultur-og-naturhistorie"), (2, "storken-langeben-"), (3, "froken-smillas-fornemmelse-for-sne"),
    (4, "den-sproglige-dagsorden-dansk-sprogpolitik-i-perspektiv"), (5, "peter-hoeg-en-biografi"),
    (6, "haervaerk"), (7, "danske-ikoner-the-new-icon-school-of-denmark"),
    (8, "hans-skov-christensen-fortalt-af-33-stemmer"), (9, "ole-degn"), (10, "borgere-og-bybefolkning-vejledning"), (11, "storken")])


def test_slug_matches_bogbasen_style():
    assert matcher.slugify("Frøken Smillas fornemmelse, på Ærø!") == "froken-smillas-fornemmelse-pa-aero"


def test_search_handles_subtitle_and_misreads():
    assert INDEX.search("Den sproglige dagsorden")[0][0].startswith("den-sproglige")
    assert INDEX.search("Frøken Smillas fornemmeise for sne")[0][0].startswith("froken")
    assert INDEX.search("HÆRVÆRK")[0][0] == "haervaerk"


@pytest.mark.parametrize("text", ["Zxqv Brimlefnug", "GYLDENDAL", "12", "og", "Dansk"])
def test_search_ignores_noise(text):
    assert INDEX.search(text) == []


@pytest.mark.parametrize("author,texts,ok", [
    ("Kidde, Harald", ["Harald Kidde"], True), ("Harald Kidde", ["KIDDE"], True),
    ("Hans Skov", ["Hans Hvass"], False), ("Michael Blædel (red.)", ["Blædel"], True),
    ("Henrik Mahncke, Meik Wiking", ["Meik Wiking"], True), (None, ["Skov"], False), ("Hans Skov", [], False)])
def test_author(author, texts, ok):
    assert matcher.author_seen(author, texts) is ok


PAGE = """<a>Lars Daneskov</a><p>Senest opdateret 25. oktober</p><h1>Helten</h1><i>Af</i><b>Kidde, Harald</b>
5.<i>udgave fra</i><b>1949</b><i>på forlaget</i><b>Gyldendal</b><i>pris:</i><b>1.060 kr</b>
<p>Senest opdateret 1. maj</p><h1>Anden</h1><i>pris:</i><b>5 kr</b>"""


def test_page_parsing():
    assert bogbasen.parse_page(PAGE) == dict(title="Helten", author="Kidde, Harald", year="1949",
                                             publisher="Gyldendal", price=1060)
    assert bogbasen.parse_page("<p>gone</p>")["price"] is None


def test_isbn():
    assert reader.isbn_ok("9788703086569") and reader.isbn_ok("8712036919")
    assert not reader.isbn_ok("9788703086560") and not reader.isbn_ok("5701234567890")


def marc(title, author, leader="00000nam"):
    return f"""<record xmlns="http://www.loc.gov/MARC21/slim"><leader>{leader}</leader><datafield tag="100"><subfield code="a">{author}</subfield>
    </datafield><datafield tag="245"><subfield code="a">{title} :</subfield></datafield></record>"""


def test_catalogue_record():
    xml = f"<r>{marc('I dine øjne', 'Ravn, Malene')}{marc('En anmeldelse', 'X', '00000nab')}</r>"
    rec, = catalogue.parse_records(xml)  # the article is left out
    assert (rec["title"], rec["author"]) == ("I dine øjne", "Ravn, Malene")
    assert catalogue.parse_records("<r/>") == []


def rec(title, *people, subtitle=None):
    return dict(title=title, subtitle=subtitle, author=people[0], people=list(people), year=None)


@pytest.mark.parametrize("read,want", [("sporgsmäl", "spørgsmål"), ("sjalen", "sjælen"), ("granser", "grænser"), ("wilber", "wilber")])
def test_danish_letters_are_restored(read, want):
    assert identify.spellings(read)[0] == want


@pytest.mark.parametrize("record,lines,ok", [
    (rec("Bevidsthed uden grænser", "Wilber, Ken"), ["KEN WILBER BEVIDSTHED UDEN GRANSER"], True),
    (rec("Syv eksperimenter som kan forandre din verden", "Sheldrake, Rupert"), ["RUPERT SHELDRAKE SYV EKSPERIMENTER"], True),
    (rec("Coaching - og kunsten at leve", "Dahl, Ole Vadum"), ["Ole Vadum Dahl", "COACHING"], True),
    (rec("Adventures of Huckleberry Finn", "Twain, Mark"), ["HUCKIEBERRY FINN", "TWAIN"], True),
    (rec("Verden af i går", "Zweig, Stefan"), ["verden", "aarhus"], False),
    (rec("Macroeconomics", "Mankiw, N. Gregory"), ["KALKULUS", "Mankiw"], False)])
def test_judge(record, lines, ok):
    assert bool(identify.judge(record, lines)) is ok


@pytest.fixture
def library(monkeypatch):
    shelf = []
    monkeypatch.setattr(catalogue, "search", lambda q, limit=50: shelf)
    monkeypatch.setattr(catalogue, "open_library", lambda q: [])
    return shelf


def test_spines_side_by_side_get_their_own_author(library):
    library += [rec("Storken", "Skov, Hans"), rec("Storken", "Hvass, Hans"), rec("Danske ikoner", "Leander, Mogens")]
    lines = [spine("Storken", 0, 500, 800), spine("Hans Skov", 0, 50, 300),
             spine("Danske ikoner", 100, 500, 900, up=True), spine("Mogens Leander", 100, 50, 350, up=True)]
    books, healthy = identify.identify(lines)
    assert healthy and {(b["title"], b["author"]) for b in books} == {("Storken", "Skov, Hans"), ("Danske ikoner", "Leander, Mogens")}


def test_lone_common_word_is_not_a_book(library):
    library += [rec("Verden", "En, Anden"), rec("Martin", "Tredje, Person")]
    assert identify.identify([flat("verden", 0, 0, 200), flat("MARTIN", 0, 300, 200)])[0] == []


def test_title_alone_is_only_likely_and_needs_one_author(library):
    library += [rec("Mennesker og typer", "Helweg, Hjalmar")]
    line = [flat("MENNESKER OG TYPER", 0, 0, 400)]
    assert [b["sure"] for b in identify.identify(line)[0]] == [False]
    library += [rec("Mennesker og typer", "Anden, En")]
    assert identify.identify(line)[0] == []


def test_edition_in_the_right_language_wins(library):
    library += [rec("Prinssi", "Michael, Ib"), rec("Prins", "Michael, Ib")]
    assert [b["title"] for b in identify.identify([flat("IB MICHAEL PRINS", 0, 0, 400)])[0]] == ["Prins"]


def test_cover_with_reviews_and_publisher(library):
    """Title at the bottom, author at the top, newspapers and publisher in small print."""
    library += [rec("Ude for uden", "Krause-Kjær, Niels"), rec("Kristeligt Dagblad", "Jubilæumsnummer"),
                rec("Lindhardt og Ringhof", "Schmidt-Madsen, Sune"), rec("Berlingske", "Lund, Niels")]
    lines = [flat("Niels", 90, 22, 120, 54), flat("Krause-Kjæer", 20, 64, 260, 60), flat("Roman", 130, 126, 40, 15),
             flat("KRISTELIGT DAGBLAD", 20, 354, 90, 10), flat("BERLINGSKE", 215, 354, 60, 8),
             flat("Ude for uden", 25, 366, 250, 52), flat("Lindhardt og Ringhof", 100, 418, 100, 16)]
    books, _ = scans._text_books(lines)
    assert [(b["title"], b["author"], b["sure"]) for b in books] == [("Ude for uden", "Krause-Kjær, Niels", True)]


@pytest.mark.parametrize("text", ["ISBN: 978-87-87698-33-7", "ISBN 978 87 87698 33 7", "1SBN:978-87-87698-33-7", "ISBN 978-87-87698-33-7 www.x.dk", "9788787698337"])
def test_printed_isbn(text):
    from PIL import Image
    assert reader.read_isbns(Image.new("RGB", (50, 50)), [flat(text, 0, 0, 40)]) == ["9788787698337"]


def test_catalogue_failure_is_reported(monkeypatch):
    def down(*a):
        raise OSError("offline")
    monkeypatch.setattr(catalogue, "search", down)
    monkeypatch.setattr(catalogue, "open_library", down)
    assert identify.identify([flat("Mennesker og typer", 0, 0, 400)]) == ([], False)


def book(*prices, pending=0, sure=True, known=True):
    return dict(pages=[dict(price=p) for p in prices], pending=pending, sure=sure, known=known)


@pytest.mark.parametrize("b,kind,price", [
    (book(200), "take", 200), (book(200, sure=False), "maybe", 200), (book(60), "low", 60), (book(60, 200, 210), "take", 200),
    (book(pending=1), "waiting", None), (book(None), "noprice", None), (book(known=False), "unknown", None)])
def test_verdict(b, kind, price):
    v = scans.verdict(b, 150)
    assert (v["kind"], v["price"]) == (kind, price)


def test_listing_by_another_author_is_never_shown():
    b = dict(people=["Skov, Hans"], pages=[], pending=2)
    scans._add_page(b, dict(price=900, author="Hvass, Hans"))
    scans._add_page(b, dict(price=100, author="Hans Skov"))
    assert [p["price"] for p in b["pages"]] == [100] and b["pending"] == 0


def test_common_title_tries_each_distinct_book_first():
    index = matcher.TitleIndex([(1, "storken"), (2, "storken"), (3, "storken"), (4, "storken-en-kulturhistorie")])
    assert [i for i, _ in matcher.listings_for(index, "Storken", 8)] == [3, 4, 2, 1]
