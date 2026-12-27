# MagicFinder

Drop in a photo of books. It works out which books they are, looks for them on Bogbasen, and highlights the ones with an asking price above your limit. Personal use only.

No AI service, account or key. It only reads text; it does not recognise cover pictures.

1. Text recognition (PP-OCRv5, a small model that runs on this PC) reads the words. Small photos are read at two sizes.
2. The words are looked up in the Royal Danish Library catalogue, then Open Library. A book counts as identified when its title and author are both in the photo. Without a visible author, the title must be distinctive and belong to one author only.
   Large letters count most. Newspapers, publishers and other small print are ignored. A readable ISBN settles it directly.
3. Bogbasen listings are shown only when title and author fit the identified book.

Photos stay on this PC. The words read from them are sent to the two catalogues, and catalogue answers are cached for 60 days.

## Run

    .venv\Scripts\python -m magicfinder.server

Open http://localhost:8010. On a new PC, set it up first (Python 3.12):

    py -3.12 -m venv .venv
    .venv\Scripts\python -m pip install -r requirements.txt

The first start downloads Bogbasen's list of about 360,000 listings, which takes about 2 minutes. It refreshes weekly. The first photo also downloads the text recognition model.

## Results

| Label | Meaning |
|---|---|
| TAKE | Title and author match a listing, asking price at or above your limit |
| MAYBE | Same, but the book was identified from its title alone. Check the author |
| Below limit | Title and author match, listed for less |
| No price found on Bogbasen | Identified, but no listing by that author was found. Use the search links |
| Could not identify | Text that is misread, incomplete or not a book. Search links only |

The price is the median of about four listings (up to eight are opened to find the right author). Prices are what sellers ask, not what books sold for.

Bogbasen's `robots.txt` asks for 10 seconds between requests, so a full shelf takes several minutes. Every book gets one check before any book gets a second. Pages are cached for 14 days.

## Android app

`android/` is a standalone app: it does not need this PC or its server, only an internet connection.

- Install: copy `android/MagicFinder.apk` to the phone and open it. Android asks to allow installs from that app.
- **Photos** (the default): photograph shelves, covers or barcodes and go on. They are read in the background, also without the scanner open. Without a connection they wait.
- **Live**: point the scanner at spines, covers or a barcode. White boxes are text read, yellow is being looked up, green is an identified book. A book scanned before is recognised without a lookup and keeps its one entry.
- Prices are checked in the background, 10 seconds apart, with a notification for each book at or above your limit. On Xiaomi/Redmi, set the app's battery saver to "No restrictions", or the phone may stop it.
- Text and barcodes are read on the phone by Google's ML Kit. Pictures are never sent. A photo is deleted once something is found on it; the rest stay under Unsorted until you name or delete them. ML Kit reports usage statistics to Google. The words and barcodes read go to the two catalogues, and barcodes the library lacks go to upcitemdb.com (free, 100 a day).
- Films, music and games are sorted by themselves, most reliably from the barcode. Only books have a price source.
- Bogbasen's list is inside the app and refreshes weekly on Wi-Fi.

Build (needs a full JDK 17+, an Android SDK with platform 37.0 in `android/local.properties`):

    sh tools/gradle.sh testDebugUnitTest assembleRelease

`LIVE=1` adds tests against the real websites. `PhoneTest` plays photos to the scanner on a connected phone, in a separate app (`dk.magicfinder.probe`); do not use `connectedAndroidTest`. `tools/make_android_assets.py data/user/*.jpg` renews the app's data and the test that compares it with the PC version. The Danish word list comes from wordfreq (CC BY-SA 4.0). The app asks the catalogues fewer, combined questions than the PC version (`Identify.kt`, `identify.py`). `RECORD=1` renews the recorded catalogue answers its photo test uses.

## Test

    .venv\Scripts\python -m pytest

`tests/make_shelf.py` draws a fake shelf image.

## Code

- `reader.py`: photo to text lines, rows and ISBNs
- `identify.py`: text to books
- `matcher.py`: book to listings, author check
- `bogbasen.py`: listing index, page reading, request pacing
- `catalogue.py`: Royal Danish Library and Open Library lookups
- `scans.py`: background jobs and the TAKE / MAYBE rule
- `server.py`, `index.html`: the web page
