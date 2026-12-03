# The app icon: the notes

Two beamed notes in the family's style (SuperAwesomeMagicalHealth's heart). They sit on a night tile
(`#141a2e`) with a soft aurora glow at its top left. The notes are a pink lilac to mint gradient
(`#e3b8ff` → `#7fe3c4`), with a white four-point sparkle at the top right.

Each app has its own glow:

| Glow | Used by |
| --- | --- |
| Purple (`#a06cff`) | The family's own colour: the Standalone app, the web player, the desktop app and the F-Droid repository. |
| Pink (`#ff5fae`) | The app that signs in to the server. |
| Green (`#3fd6a8`) | Mini. |

Everything is written by `make.py` from one set of notes and one placement, so change them there
and run it again:

```bash
python3 branding/notes/make.py
```

It writes this folder's SVGs and PNGs **and the apps' own copies** (below). It also checks that the
Android foreground stays inside the 66 dp safe zone. The PNGs are drawn by Playwright's Chromium
through `node`; without it, they're left as they are.

## What it writes

| File | What it is |
| --- | --- |
| `svg/notes-icon-{purple,pink,green}.svg` | The icon: the rounded tile, the notes, the sparkle. |
| `svg/notes-icon-full.svg` | The purple icon with square corners, for masks that round it themselves. |
| `svg/notes-mark.svg` | The notes alone, in the gradient. |
| `svg/notes-monochrome.svg` | One colour (`currentColor`): the notes and the sparkle. |
| `png/notes-icon-*-512.png` | The icons as bitmaps, with transparent corners. |

And in the apps (`app/`, `connect/` and `mini/` alike):

| File | What it is |
| --- | --- |
| `res/drawable/ic_launcher_background.xml` | The night tile and its glow, over the whole 108 dp canvas. |
| `res/drawable/ic_launcher_foreground.xml` | The notes and the sparkle, placed as on the tile (the tile is the middle 72 dp). |
| `res/drawable/ic_launcher_monochrome.xml` | The themed icon's layer (Android 13+). |
| `res/mipmap-anydpi-v26/ic_launcher.xml` | The adaptive icon. |
| `web/public/icon.png` | The web player's icon: the browser tab, the sidebar, sign-in and Settings' About. |
| `desktop/data/icons/hicolor/*/apps/…png` | The desktop app's icon, 16 to 512 px. |
| `fastlane/…/icon.png`, `connect/fastlane/…/icon.png`, `mini/fastlane/…/icon.png` | Each app's icon in F-Droid. The first is also the repository's icon. |

The connect app's sign-in screen draws the adaptive icon's two layers itself
(`SignInScreen.kt`).
