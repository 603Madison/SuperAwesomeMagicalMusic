#!/usr/bin/env python3
"""
The app icon: two beamed notes on the night tile, in the family's style (SuperAwesomeMagicalHealth's
heart). Writes this folder's SVGs and PNGs and the apps' own copies (see README.md). No
dependencies; the PNGs are drawn by Playwright's Chromium (node) when it's there.

    python3 branding/notes/make.py
"""
import math
import os
import shutil
import subprocess
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))

TILE = "#141a2e"
MARK_A, MARK_B = "#e3b8ff", "#7fe3c4"  # pink lilac to mint, as Health's heart
SPARKLE = "M396 82Q403.04 106.96 428 114Q403.04 121.04 396 146Q388.96 121.04 364 114Q388.96 106.96 396 82Z"

# Each app's aurora glow: the family's purple for the Standalone app, the web player, the desktop
# app and the F-Droid repo; the app that signs in to the server keeps its pink, Mini its green.
GLOWS = {"purple": "#a06cff", "pink": "#ff5fae", "green": "#3fd6a8"}


def ellipse(cx, cy, rx, ry, rot):
    """A rotated ellipse as two arcs (Android's path data has no ellipse)."""
    a = math.radians(rot)
    dx, dy = rx * math.cos(a), rx * math.sin(a)
    x1, y1, x2, y2 = cx + dx, cy + dy, cx - dx, cy - dy
    f = lambda v: f"{v:.2f}".rstrip("0").rstrip(".")
    return (f"M{f(x1)} {f(y1)}A{rx} {ry} {rot} 1 1 {f(x2)} {f(y2)}A{rx} {ry} {rot} 1 1 {f(x1)} {f(y1)}Z")


# Two eighth notes joined by a beam, on a 512 grid.
NOTES = (
    ellipse(176, 358, 58, 44, -22) + ellipse(334, 326, 58, 44, -22)
    + "M196 352V176Q196 160 212 156L370 120Q392 116 392 138V320L356 320V190L232 218V352Z"
)
# Placed on the tile: a little smaller, so the sparkle has room, and centred by eye.
PLACE = (0.9, 246, 272)  # scale, centre x, centre y (the notes' own centre is 256, 262)
PLACE_SVG = f"translate({PLACE[1]} {PLACE[2]}) scale({PLACE[0]}) translate(-256 -262)"
GRAD = (110, 110, 400, 410)  # the gradient's line, in tile coordinates


def svg_icon(glow, corners=116, sparkle=True):
    return f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512">
  <defs>
    <linearGradient id="m" gradientUnits="userSpaceOnUse" x1="{GRAD[0]}" y1="{GRAD[1]}" x2="{GRAD[2]}" y2="{GRAD[3]}">
      <stop offset="0" stop-color="{MARK_A}"/>
      <stop offset="1" stop-color="{MARK_B}"/>
    </linearGradient>
    <radialGradient id="g" cx="0.25" cy="0.05" r="0.85">
      <stop offset="0" stop-color="{glow}" stop-opacity="0.45"/>
      <stop offset="1" stop-color="{glow}" stop-opacity="0"/>
    </radialGradient>
  </defs>
  <rect width="512" height="512" rx="{corners}" fill="{TILE}"/>
  <rect width="512" height="512" rx="{corners}" fill="url(#g)"/>
  <path transform="{PLACE_SVG}" d="{NOTES}" fill="url(#m)"/>
{f'  <path d="{SPARKLE}" fill="#ffffff"/>' if sparkle else ''}
</svg>
"""


def svg_monochrome():
    return f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512">
  <path transform="{PLACE_SVG}" d="{NOTES}" fill="currentColor"/>
  <path d="{SPARKLE}" fill="currentColor"/>
</svg>
"""


def svg_mark():
    """The notes alone (no tile), in the icon's gradient: for pages that draw the logo themselves."""
    return f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="100 100 312 292">
  <defs>
    <linearGradient id="m" gradientUnits="userSpaceOnUse" x1="{GRAD[0]}" y1="{GRAD[1]}" x2="{GRAD[2]}" y2="{GRAD[3]}">
      <stop offset="0" stop-color="{MARK_A}"/>
      <stop offset="1" stop-color="{MARK_B}"/>
    </linearGradient>
  </defs>
  <path transform="{PLACE_SVG}" d="{NOTES}" fill="url(#m)"/>
</svg>
"""


# ---- Android: the tile is the middle 72 dp of the 108 dp canvas. ----
DP = 72 / 512
OFF = 18


def to_dp(v):
    return OFF + v * DP


def android_foreground():
    s, cx, cy = PLACE
    # Tile units to dp, with the notes' placement.
    scale = s * DP
    tx = to_dp(cx) - 256 * scale
    ty = to_dp(cy) - 262 * scale
    gx1, gy1, gx2, gy2 = (to_dp(v) for v in GRAD)
    # The gradient is given in the group's own coordinates (the notes' 512 grid).
    inv = lambda x, y: ((x - tx) / scale, (y - ty) / scale)
    (ax, ay), (bx, by) = inv(gx1, gy1), inv(gx2, gy2)
    return f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Written by branding/notes/make.py: change it there. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <group
        android:translateX="{tx:.4f}"
        android:translateY="{ty:.4f}"
        android:scaleX="{scale:.6f}"
        android:scaleY="{scale:.6f}">
        <path android:pathData="{NOTES}">
            <aapt:attr name="android:fillColor">
                <gradient
                    android:type="linear"
                    android:startX="{ax:.2f}"
                    android:startY="{ay:.2f}"
                    android:endX="{bx:.2f}"
                    android:endY="{by:.2f}">
                    <item android:offset="0" android:color="#FF{MARK_A[1:].upper()}" />
                    <item android:offset="1" android:color="#FF{MARK_B[1:].upper()}" />
                </gradient>
            </aapt:attr>
        </path>
    </group>
    <group
        android:translateX="{OFF}"
        android:translateY="{OFF}"
        android:scaleX="{DP:.6f}"
        android:scaleY="{DP:.6f}">
        <path android:fillColor="#FFFFFFFF" android:pathData="{SPARKLE}" />
    </group>
</vector>
"""


def android_background(glow):
    cx, cy, r = to_dp(0.25 * 512), to_dp(0.05 * 512), 0.85 * 72
    return f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Written by branding/notes/make.py: change it there. The night tile and its aurora glow. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:fillColor="#FF{TILE[1:].upper()}" android:pathData="M0 0H108V108H0Z" />
    <path android:pathData="M0 0H108V108H0Z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="radial"
                android:centerX="{cx:.2f}"
                android:centerY="{cy:.2f}"
                android:gradientRadius="{r:.2f}">
                <item android:offset="0" android:color="#73{glow[1:].upper()}" />
                <item android:offset="1" android:color="#00{glow[1:].upper()}" />
            </gradient>
        </aapt:attr>
    </path>
</vector>
"""


def android_monochrome():
    s, cx, cy = PLACE
    scale = s * DP
    tx = to_dp(cx) - 256 * scale
    ty = to_dp(cy) - 262 * scale
    return f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Written by branding/notes/make.py: change it there. The themed icon's layer (Android 13+). -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <group
        android:translateX="{tx:.4f}"
        android:translateY="{ty:.4f}"
        android:scaleX="{scale:.6f}"
        android:scaleY="{scale:.6f}">
        <path android:fillColor="#FF000000" android:pathData="{NOTES}" />
    </group>
    <group
        android:translateX="{OFF}"
        android:translateY="{OFF}"
        android:scaleX="{DP:.6f}"
        android:scaleY="{DP:.6f}">
        <path android:fillColor="#FF000000" android:pathData="{SPARKLE}" />
    </group>
</vector>
"""


ADAPTIVE = """<?xml version="1.0" encoding="utf-8"?>
<!-- Written by branding/notes/make.py: change it there. -->
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
"""

APPS = {"app": "purple", "connect": "pink", "mini": "green"}


def check_safe_zone():
    """Every point of the notes and sparkle within the 66 dp circle no launcher's mask clips."""
    s, cx, cy = PLACE
    pts = [(176, 358), (334, 326), (196, 156), (392, 116), (392, 320), (196, 352)]
    worst = 0.0
    for x, y in pts:
        X, Y = to_dp(cx + (x - 256) * s), to_dp(cy + (y - 262) * s)
        worst = max(worst, math.hypot(X - 54, Y - 54) + (58 * s * DP if (x, y) in [(176, 358), (334, 326)] else 0))
    for x, y in [(396, 82), (428, 114)]:
        worst = max(worst, math.hypot(to_dp(x) - 54, to_dp(y) - 54))
    assert worst <= 33, f"outside the safe zone: {worst:.1f} dp from the centre"
    print(f"Safe zone: furthest point {worst:.1f} dp from the centre (33 allowed)")


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)


def render(svg_path, png_path, size):
    """Draws [svg_path] at [size] px with Playwright's Chromium."""
    script = """
const { chromium } = require('playwright');
const fs = require('fs');
(async () => {
  const [svg, out, size] = process.argv.slice(1);
  const b = await chromium.launch();
  const p = await b.newPage({ viewport: { width: +size, height: +size } });
  const data = 'data:image/svg+xml;base64,' + fs.readFileSync(svg).toString('base64');
  await p.setContent(`<html><body style="margin:0;background:transparent"><img src="${data}" width="${size}" height="${size}" style="display:block"></body></html>`);
  await p.screenshot({ path: out, omitBackground: true });
  await b.close();
})();
"""
    subprocess.run(["node", "-e", script, svg_path, png_path, str(size)], check=True, cwd=tempfile.gettempdir())


def main():
    check_safe_zone()
    svg_dir, png_dir = os.path.join(HERE, "svg"), os.path.join(HERE, "png")
    for name, glow in GLOWS.items():
        write(os.path.join(svg_dir, f"notes-icon-{name}.svg"), svg_icon(glow))
    write(os.path.join(svg_dir, "notes-icon-full.svg"), svg_icon(GLOWS["purple"], corners=0))
    write(os.path.join(svg_dir, "notes-monochrome.svg"), svg_monochrome())
    write(os.path.join(svg_dir, "notes-mark.svg"), svg_mark())

    for app, glow in APPS.items():
        res = os.path.join(ROOT, app, "src/main/res")
        write(os.path.join(res, "drawable/ic_launcher_foreground.xml"), android_foreground())
        write(os.path.join(res, "drawable/ic_launcher_background.xml"), android_background(GLOWS[glow]))
        write(os.path.join(res, "drawable/ic_launcher_monochrome.xml"), android_monochrome())
        write(os.path.join(res, "mipmap-anydpi-v26/ic_launcher.xml"), ADAPTIVE)

    if shutil.which("node") is None:
        print("No node: the PNGs are left as they are.")
        return
    for name in GLOWS:
        render(os.path.join(svg_dir, f"notes-icon-{name}.svg"), os.path.join(png_dir, f"notes-icon-{name}-512.png"), 512)
    purple = os.path.join(svg_dir, "notes-icon-purple.svg")
    copies = {
        "web/public/icon.png": (purple, 512),
        "fastlane/metadata/android/en-US/images/icon.png": (purple, 512),
        "connect/fastlane/metadata/android/en-US/images/icon.png": (os.path.join(svg_dir, "notes-icon-pink.svg"), 512),
        "mini/fastlane/metadata/android/en-US/images/icon.png": (os.path.join(svg_dir, "notes-icon-green.svg"), 512),
    }
    for size in (16, 24, 32, 48, 64, 128, 256, 512):
        copies[f"desktop/data/icons/hicolor/{size}x{size}/apps/io.github._603madison.SuperAwesomeMagicalMusic.png"] = (purple, size)
    for rel, (svg, size) in copies.items():
        render(svg, os.path.join(ROOT, rel), size)
    print("Wrote the SVGs, the PNGs and the apps' copies.")


if __name__ == "__main__":
    main()
