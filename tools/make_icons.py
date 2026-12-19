"""Makes the app's launcher icons from logo.jpg, a square picture used as it is.
Usage (project root): python tools/make_icons.py
Requires: pip install pillow
"""
from pathlib import Path

from PIL import Image

RES = Path("app/src/main/res")
DENSITIES = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}

logo = Image.open("logo.jpg").convert("RGB")
size = logo.width
assert size == logo.height, "logo.jpg must be square"

# Android 8 and later: a 108 dp layer whose middle 72 dp are shown. The whole picture goes there; around it, its
# edges are stretched (only seen while a launcher animates the icon).
margin = size // 4
adaptive = Image.new("RGB", (size + 2 * margin, size + 2 * margin))
adaptive.paste(logo, (margin, margin))
full = adaptive.width
for near, far in ((margin, 0), (margin + size - 1, margin + size)):
    adaptive.paste(adaptive.crop((near, 0, near + 1, full)).resize((margin, full)), (far, 0))
for near, far in ((margin, 0), (margin + size - 1, margin + size)):
    adaptive.paste(adaptive.crop((0, near, full, near + 1)).resize((full, margin)), (0, far))

for name, scale in DENSITIES.items():
    folder = RES / f"mipmap-{name}"
    folder.mkdir(parents=True, exist_ok=True)
    n = round(48 * scale)
    logo.resize((n, n), Image.LANCZOS).save(folder / "ic_launcher.png", optimize=True)
    n = round(108 * scale)
    adaptive.resize((n, n), Image.LANCZOS).save(folder / "ic_launcher_art.png", optimize=True)
