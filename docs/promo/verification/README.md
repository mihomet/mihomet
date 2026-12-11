# Local verification

Run from the repository root with the existing Playwright/Chromium installation; these are development checks and add no page dependencies. Optional `PLAYWRIGHT_PACKAGE` points to a package.json used to resolve Playwright; `CHROMIUM_EXECUTABLE` points to an installed browser. Python link checks use the already available BeautifulSoup.

```sh
mkdir -p build/promo-2026-12-11
python3 -m http.server 8765 --bind 127.0.0.1 --directory docs
# In another terminal, sequentially:
node docs/promo/verification/browser.mjs
node docs/promo/verification/accessibility.mjs
python3 docs/promo/verification/links.py
```

`browser.mjs`: RU/EN home and first-connection pages at 320, 360, 390, 768 and 1440 CSS px; overflow, images, anchors, semantic main/h1, reduced motion, no autoplay, captions, keyboard focus/FAQ/checksums and language navigation. Screenshots are saved under build/.

`accessibility.mjs`: computed text contrast in expanded details and 200% text-size stress at 1280 CSS px. Decorative aria-hidden content is excluded; this is not a complete WCAG or screen-reader audit. Mobile 320 px reflow is covered by browser.mjs. Links.py checks local anchors/assets and live external status using HEAD, without downloading APK bodies. A passing response alone does not verify the content of an external page. Evidence removes temporary query strings from GitHub asset redirect URLs.
