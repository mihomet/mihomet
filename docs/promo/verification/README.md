# Local verification

Run from the repository root with an existing Playwright installation; these are development checks and add no page dependencies. By default, the scripts resolve installed `playwright` relative to their location and use its default Chromium. Optional `PLAYWRIGHT_PACKAGE` points to a package.json used to resolve Playwright; `CHROMIUM_EXECUTABLE` overrides the browser executable. Python link checks use the already available BeautifulSoup.

```sh
mkdir -p build/promo-2026-12-11
python3 -m http.server 8765 --bind 127.0.0.1 --directory docs
# In another terminal, sequentially:
node docs/promo/verification/browser.mjs
node docs/promo/verification/accessibility.mjs
node docs/promo/verification/keyboard-video.mjs
python3 docs/promo/verification/links.py
python3 docs/promo/verification/document-parity.py
```

To reuse tools installed outside this checkout, pass the optional overrides explicitly (replace the generic paths with your installation):

```sh
PLAYWRIGHT_PACKAGE=/path/to/tools/package.json \
CHROMIUM_EXECUTABLE=/path/to/chromium \
node docs/promo/verification/keyboard-video.mjs
```

`browser.mjs`: RU/EN home and first-connection pages at 320, 360, 390, 768 and 1440 CSS px; overflow, images, anchors, semantic main/h1, reduced motion, no autoplay, captions, keyboard focus/FAQ/checksums and language navigation. Screenshots are saved under build/.

`accessibility.mjs`: computed text contrast in expanded details and 200% text-size stress at 1280 CSS px. Decorative aria-hidden content is excluded; this is not a complete WCAG or screen-reader audit. Mobile 320 px reflow is covered by browser.mjs. Links.py checks local anchors/assets and live external status using HEAD, without downloading APK bodies. A passing response alone does not verify the content of an external page. Evidence removes temporary query strings from GitHub asset redirect URLs.

`keyboard-video.mjs` traverses the entire Tab sequence at 360 CSS px and asserts visible/in-viewport focus. It opens and starts each embedded home-page MP4, then confirms the actual duration/geometry and parsed cue counts in both caption tracks.

`document-parity.py` checks exact Markdown/HTML quick-start text, corresponding heading IDs, the published APK/digest inventory and local Markdown paths. Python Markdown is used only by this verification tool.
