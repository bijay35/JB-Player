#!/usr/bin/env python3
"""Generate the Android TV launcher banners (one per accent colour).

Vector drawables can't contain text, so banners are PNGs: accent gradient, play symbol and the
app name underneath. Output: app/src/main/res/drawable-xhdpi/tv_banner_accent_N.png (640x360 =
320x180dp at TV density) plus tv_banner.png (the default orange).

Re-run whenever res/values/accents.xml or the app name changes:
    python3 tools/gen_tv_banners.py
Requires Pillow and the Noto Sans Bold font (fonts-noto-core on Debian/Ubuntu).
"""
import re
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app/src/main/res"
OUT = RES / "drawable-xhdpi"
FONT = "/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf"
NAME = re.search(r'<string name="app_name">([^<]+)</string>', (RES / "values/strings.xml").read_text()).group(1)
W, H, SS = 640, 360, 4                      # final size and supersampling factor


def hex_rgb(h):
    return tuple(int(h[i:i + 2], 16) for i in (1, 3, 5))


def mix(c, other, t):
    return tuple(round(a * (1 - t) + b * t) for a, b in zip(c, other))


def luminance(c):
    def f(x):
        x /= 255
        return x / 12.92 if x <= 0.03928 else ((x + 0.055) / 1.055) ** 2.4
    r, g, b = c
    return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)


def banner(color):
    w, h = W * SS, H * SS
    end = mix(color, (255, 255, 255), 0.25)
    img = Image.new("RGB", (w, h))
    px = img.load()
    for x in range(w):                      # left-to-right gradient
        col = mix(color, end, x / (w - 1))
        for y in range(h):
            px[x, y] = col

    # Dark text/icon on very light accents (lime, amber, silver), white otherwise.
    fg = (25, 25, 25) if luminance(end) > 0.45 else (255, 255, 255)
    shadow_col = (0, 0, 0, 70) if fg[0] > 128 else (255, 255, 255, 60)

    # Play symbol in a translucent circle, upper part of the banner.
    cx, cy, r = w // 2, int(h * 0.38), int(h * 0.24)
    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    d.ellipse((cx - r, cy - r, cx + r, cy + r), fill=(0, 0, 0, 55))
    t = int(r * 0.55)
    d.polygon([(cx - t * 0.62, cy - t), (cx - t * 0.62, cy + t), (cx + t * 0.95, cy)], fill=fg + (255,))

    # App name centred below.
    font = ImageFont.truetype(FONT, int(h * 0.17))
    bbox = d.textbbox((0, 0), NAME, font=font)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    tx, ty = (w - tw) // 2 - bbox[0], int(h * 0.70) - bbox[1]
    shadow = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).text((tx, ty + SS * 2), NAME, font=font, fill=shadow_col)
    overlay = Image.alpha_composite(shadow.filter(ImageFilter.GaussianBlur(SS * 2)), overlay)
    ImageDraw.Draw(overlay).text((tx, ty), NAME, font=font, fill=fg + (255,))

    img = Image.alpha_composite(img.convert("RGBA"), overlay).convert("RGB")
    return img.resize((W, H), Image.LANCZOS)


def main():
    accents = re.findall(r'<item name="colorPrimary">(#[0-9A-Fa-f]{6})</item>', (RES / "values/accents.xml").read_text())
    OUT.mkdir(exist_ok=True)
    for i, hx in enumerate(accents):
        banner(hex_rgb(hx)).save(OUT / f"tv_banner_accent_{i}.png", optimize=True)
    banner(hex_rgb(accents[0])).save(OUT / "tv_banner.png", optimize=True)
    print(f"wrote {len(accents) + 1} banners with name {NAME!r} to {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
