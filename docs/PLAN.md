# MagicFinder: personal book scanner for the genbrugscenter

Revised 27 December 2026 for **personal use only**, with **free books**. **No AI service**: text recognition runs locally. The phone is **Android**. A web test version is built, see the [README](../README.md).

## 1. Goal

Photograph the book section, keep walking, and be told only about books that look worth **100 kr or more**. Take those home, check them properly, and list them.

Because the books are free, a wrong "take it" costs little more than carrying a book home. A strong hint is enough. Missing a good book is the worse mistake, so the app should lean towards flagging.

## 2. How it works

1. **Photo.** One photo per shelf or pile.
2. **Read.** Local text recognition finds the text and its position. Barcodes and printed ISBNs are read too.
3. **Identify.** The words are looked up in the Royal Danish Library catalogue and Open Library. A book needs its title and author in the photo, or a distinctive title with only one author. Bogbasen listings must then fit both.
4. **Price hints.** Four to eight listings per matched title are opened (section 3).
5. **Result.** The photo with outlines, plus an alert for anything over your limit.

| Result | Meaning |
|---|---|
| **TAKE** | Title and author match, asking price at or above your limit |
| **MAYBE** | Same, but the book was identified from its title alone |
| *(silent)* | Everything else, still visible in a full list |

The limit is a setting. Sellers often ask more than they get, so a 100 kr sale may need an asking price around 150 kr. That ratio is a guess until your own sales show better.

## 3. Price sources

| Source | Use | What I found |
|---|---|---|
| **Bogbasen** | Automatic, main source | Publishes a list of listing pages with titles in 10 files, two of which held 40,810 listings. One listing page I checked gave price, edition and condition. |
| **eBay** | Automatic, second source | Official API searches *active* listings, 5,000 calls a day. Sold prices are restricted. Sources disagree on how easily individuals get live access. I did not find Denmark among its supported sites, so search Germany, the UK or the US. |
| **DBA** | One-tap search | Terms prohibit scrapers without permission, for any purpose, so personal use does not change this. |
| **Antikvariat.net** | One-tap search | About 1.4 million titles from professional sellers. Good for old books. No API found. |
| **Gul & Gratis, Facebook** | One-tap search | No open price API found |
| **General web search** | Not used | Tried on 4 Danish books: no usable used price for any of them |

### Using Bogbasen considerately

- Download the listing index about once a week and match titles on our side. A match took about 0.1 s.
- Open only the few matching listing pages, 10 seconds apart as `robots.txt` asks, and cache them.
- Never call `/search`, which `robots.txt` disallows. The search button opens it in your own browser instead.
- Their terms say nothing about automated reading. A short email asking if this is fine is still sensible.

Titles alone give wrong matches ("Storken" matched "Storken Langeben"), so author must be checked too.

**No match does not mean worthless.** It may be rare, or misread. Without AI the app cannot judge whether an unknown book looks promising, so these are listed as "Could not identify" with search links.

### When eBay makes sense

International postage from Denmark eats into cheap books. Look at eBay mainly for books foreigners want: Danish design and architecture, art and photography, older illustrated works, maps, and books in English or German. My suggestion is a separate, higher limit of about 300 kr.

## 4. What to expect

- On one Bogbasen page, 11 of 30 books were priced at 100 kr or more. Those were chosen by sellers as worth listing. A recycling centre will have a much lower share.
- Some of the 11 looked ordinary from the title, such as a 2003 book on language policy at 420 kr. So every readable title is checked against Bogbasen.
- An asking price is not a sale. Some books will sit unsold.

## 5. Rules at the recycling centre

They differ by municipality, so check yours:

- Egedal forbids taking things home.
- Odsherred allows taking books straight from the book container.
- Allerød and Rudersdal allow it from a marked container, using the tongs provided, without climbing in.
- Kerteminde allows it only in the swap room.

I found no rule either way on **reselling** what you take. Ask the staff.

Books may lie jumbled in a container rather than stand on a shelf, so the app must read covers and piles as well as spines.

Regularly acquiring things to sell can make the profit taxable, even if they were free. Vinted also bans buying or sourcing items to resell for profit on normal accounts, so use Bogbasen, DBA or Facebook.

## 6. Technical design

```
Browser (PC now, Android later)
  photo → upload → results
        │
Local server (Python, FastAPI, SQLite)
  ├─ read photo      PP-OCRv5 text recognition, barcode reader
  ├─ identify books  library catalogues, then local Bogbasen index
  ├─ price hints     Bogbasen pages (eBay API later)
  └─ ISBN lookup     Royal Danish Library catalogue
```

- **Web app first.** It works in Chrome on Android without a store. A native Android app remains possible later, installed directly on your phone.
- **Server.** A cheap hosted server, or your PC through a secure tunnel if it is switched on.
- **Alert.** Shown on screen while the page is open. Background notifications can come later.
- **Poor signal.** Photos queue on the phone and upload when possible.
- **Cost.** No cost per photo.
- **Speed.** Reading should take seconds. Bogbasen page checks add 10 s each, so results fill in while you keep looking.

The Royal Danish Library catalogue found 21 of 24 test ISBNs. It is used at home to get edition, year and publisher right for the listing.

## 7. Build steps

**Step 1: web test on the PC (built).** Run about 10 real photos and check:
- how many legible titles are read correctly
- how many match Bogbasen correctly
- whether the TAKE and MAYBE books hold up when you look them up by hand
- time per photo

Go on if at least 70% of legible titles are correct and most TAKE flags hold up. These limits are my suggestion.

**Step 2: use it on the Android phone.** Reach the server from outside with a password, take photos in the page, queue them on poor signal.

**Step 3: eBay hints**, if your developer account gets access.

**Step 4: home and selling.** Log of taken books, edition check, ready-made Danish listing text, sold price. You post the listing yourself.

**Step 5: learn from sales.** Adjust the limit and the filter using what really sold.

## 8. Later

CDs, vinyl, games and LEGO fit the same flow: photo, identify, price hint, alert. Add one type at a time, once books work.

## 9. Sources

- Bogbasen: [terms](https://bogbasen.dk/terms), [robots.txt](https://bogbasen.dk/robots.txt), [listing index](https://bogbasen.dk/sitemap.xml)
- [DBA terms](https://support.dba.dk/hc/da/articles/22323469873682-Brugervilk%C3%A5r-p%C3%A5-DBA) (page refused our request; wording from a search summary)
- eBay: [call limits](https://ebayerpro.codebase.ebay.com/develop/get-started/api-call-limits), [Browse API](https://developer.ebay.com/api-docs/buy/static/api-browse.html), [supported sites](https://developer.ebay.com/api-docs/buy/static/ref-marketplace-supported.html)
- [Antikvariat.net relaunch](https://ilab.org/article/antikvariat-net-relaunches-a-new-chapter-for-scandinavias-premier-antiquarian-book-platform)
- [Vinted commercial selling](https://www.vinted.com/help/1120-commercial-selling)
- Recycling centres: [Egedal](https://egedalposten.dk/genbrugsstationer-i-egedal-kommune/), [Odsherred](https://www.odsherred.dk/da/bo-og-leve/affald-og-en-groen-hverdag/affald-og-genbrug/genbrugsstationer/), [Norfors](https://norfors.dk/direkte-genbrug-boeger), [Kerteminde](https://www.kertemindeforsyning.dk/genbrug-affald/ordensregulativ-genbrugspladser)
- [Tax on private sales](https://www.advodan.dk/da/privat/viden-til-dig/fa-svar-pa-7-sporgsmal-om-loppesalg-og-skat/)
