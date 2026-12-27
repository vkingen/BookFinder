"""Draw a fake shelf so the pipeline can be tested without real photos."""
import random
import sys
from PIL import Image, ImageDraw, ImageFilter, ImageFont

BOOKS = [("Storken", "Hans Skov"), ("Den sproglige dagsorden", "Jørn Lund"), ("Danske ikoner", "Mogens Leander"),
         ("Papirprinsessen", "Erin Watt"), ("Gamle danske vejrvarsler", "Ib Askholm"), ("Jomfruen fra Norge", "Tore Skeie"),
         ("Borgere og bybefolkning", "Ole Degn"), ("Frøken Smillas fornemmelse for sne", "Peter Høeg"),
         ("Opdagende skrivning", "Klara Korsgaard"), ("Zxqv Brimlefnug", "Ukendt Person")]
FONTS = ["arialbd.ttf", "georgia.ttf", "times.ttf", "verdana.ttf", "calibrib.ttf"]


def make(path, seed=1, blur=0.6, angle=1.0):
    rnd = random.Random(seed)
    H, x = 1500, 40
    img = Image.new("RGB", (60 + 130 * len(BOOKS), H + 100), (70, 50, 35))
    for i, (title, author) in enumerate(BOOKS):
        w = rnd.randint(85, 125)
        dark = rnd.random() < 0.6
        bg = tuple(rnd.randint(10, 100) if dark else rnd.randint(180, 245) for _ in range(3))
        fg = (245, 240, 220) if dark else (20, 20, 30)
        spine = Image.new("RGB", (H, w), bg)
        d = ImageDraw.Draw(spine)
        name = FONTS[i % len(FONTS)]
        size = 60
        while d.textlength(title, ImageFont.truetype(name, size)) > 900:
            size -= 2
        d.text((60, w / 2), author, fg, ImageFont.truetype(name, 38), anchor="lm")
        d.text((520, w / 2), title, fg, ImageFont.truetype(name, size), anchor="lm")
        img.paste(spine.rotate(90 if i % 2 else -90, expand=True), (x, 50))
        x += w + 6
    img.rotate(angle, fillcolor=(70, 50, 35)).filter(ImageFilter.GaussianBlur(blur)).save(path, quality=85)


if __name__ == "__main__":
    make(sys.argv[1])
