# Harness conversion plan

Goal: turn the single-site Android TV client into a reusable **website ->
TV app harness** where an agent plugs in any suitable website by editing
one documented file. Everything site-specific must be removable without
touching harness code.

## Audit: where the old single-site coupling lived

All site coupling was found by grepping the source for the site's origin,
listing paths, markup selectors, host names, and brand strings:

| # | Coupling | Where it was |
|---|---|---|
| 1 | Site origin, `HOME_URL`, and URL validation (the old hardcoded origin) | `CatalogScraper`, `WatchActivity.startUrl` |
| 2 | Listing paths `/latest-updated`, `/most-viewed` | `CatalogActivity.loadCatalog` |
| 3 | Category discovery `/home`, prefix `/genre/` | `CatalogScraper.fetchGenres` |
| 4 | Item markup: `div.item`, `/watch/` links, `name`/`d-title` titles, `right`/`rated`/`ep-status sub` details regexes, `data-src` posters | `CatalogScraper` patterns |
| 5 | Poster CDN host prefix (the old hardcoded CDN origin) | `CatalogActivity.loadPoster` |
| 6 | Player markup: `#w-episodes`, `#w-player`, `#player`, `.ctrl.prev`/`.next`, `#controls .auto-play`, autoplay `localStorage` key | `WatchActivity` JS strings |
| 7 | Player chrome-hiding CSS selectors | `WatchActivity.PLAYER_PAGE_SCRIPT` |
| 8 | First-party hosts (never ad-blocked) | `AdBlocker.FIRST_PARTY` |
| 9 | Brand strings and single-site copy, the old package name, the old launcher icon, the old APK filename, and the old `KEYSTORE*` env vars | manifest, activities, `build.sh` |

The non-coupled, reusable core (kept unchanged in behaviour): native
catalogue UI and remote navigation, background fetch worker + poster
worker pool + bitmap cache, refresh/cache-busting logic, WebView player
scaffold (fullscreen custom-view handling, D-pad OSD, auto-hide), the
`AdBlocker` domain/path rules, and `assets/blocking-domains.txt`.

## Target architecture

```
                    ┌──────────────────────────┐
                    │       SiteConfig.java    │  ◄── THE ONLY FILE AN
                    │ endpoints · selectors ·  │      AGENT EDITS (see
                    │ player hooks · hosts     │      docs/AGENT_GUIDE.md)
                    └─────────────┬────────────┘
                                  │ reads
        ┌─────────────────────────┼─────────────────────────┐
        ▼                         ▼                         ▼
CatalogActivity           CatalogScraper           WatchActivity
(native TV catalogue,     (site-agnostic HTTP      (WebView player +
 remote nav, posters)      fetch + HTML regex)      native remote OSD)
        │                         │                         │
        └────────── CatalogItem / CatalogCategory ──────────┘
                                  ▲
                    AdBlocker (first-party hosts from SiteConfig)
```

Design rules:

1. **One plug-in file.** No site hostname, path, selector, CSS, or JS
   string may exist outside `SiteConfig.java`. Enforced by
   `scripts/check-site-refs.sh` (see "Verification").
2. **Placeholders, not a sample site.** `SiteConfig` ships with
   `example.com` TODO values and builds against them, so the template
   cannot accidentally endorse a real site and cannot silently "work"
   against the wrong one. Empty string/selector disables that feature.
3. **Failure is silent-but-visible.** Bad selectors degrade features
   (item skipped, picker "still loading", toast on a missing control);
   they never crash or white-screen the app.
4. **No new dependencies.** Android SDK only; regexes stay in Java.

## Phases

### Phase 0 — Audit & baseline (done)
- Cloned the single-site app into this workspace and inventoried every
  coupling point (table above). Verified the original build compiled.

### Phase 1 — Uncouple code (done)
- Renamed the package to `tv.harness`; renamed
  the item/genre records to `CatalogItem`/`CatalogCategory`, the launcher
  icon to `app_icon`, the APK to `build/harness-tv.apk`, and the signing
  env vars to `HARNESS_*`; manifest label -> `TV Harness`.
- Added `SiteConfig.java` holding every row of the audit table.
- `CatalogScraper` reads origin, paths, classes, regexes from
  `SiteConfig`; `CatalogActivity` builds its tabs dynamically from
  `SiteConfig.TABS` (per-tab item storage) and checks posters against
  `ALLOWED_IMAGE_PREFIXES`; `WatchActivity` builds episode/autoplay/
  pause JS and the chrome-hiding CSS from `SiteConfig` selector
  constants; `AdBlocker` takes first-party hosts from `SiteConfig`.
- Compile-verified with `aapt2` + `javac --release 8` (see status).

### Phase 2 — Document the plug-in surface (done)
- `docs/API.md` — website endpoints, item-extraction rules, Java API,
  WebView JS contract.
- `docs/AGENT_GUIDE.md` — the playbook an agent follows for a new site.
- `docs/REQUIREMENTS.md` — what a target website must provide and the
  harness assumptions to kill first.

### Phase 3 — Guard rails (done)
- `scripts/check-site-refs.sh` — fails if any site-looking reference
  (URL literals, `href`/`data-num` selectors, host suffix lists) exists
  outside `SiteConfig.java` in `src/`.

### Phase 4 — Remaining work (from the 67movies.st fork — first real plug-in)

The first site test (`tv-harness-67movies`, 2026-11-06) proved the
harness works end-to-end for an SPA/modal-detail site, but needed fork
code to do it. Upstream candidates (in priority order):

- **RSC/Next.js JSON catalogue mode.** 67movies renders cards
  client-side from React Server Component flight JSON in the HTML —
  the div-block scraper finds nothing. Port the fork's JSON mode as a
  first-class `ITEM_FORMAT` (html | nextjs-json) in `CatalogScraper`
  (rail key from the tab path, bracket-matched `"items":[...]` array,
  ordered 3-step unescape — see `docs/AGENT_GUIDE.md` Step 0.5).
- **Generic site-control seam.** TV season `<select>`/episode cards are
  not remote-controllable today (fork left them a limitation). A
  `CONTROL_SELECTOR` + `CONTROL_VALUE` hook would let configs drive
  `<select>` pickers without fork code.
- **Direct-embed navigation + stuck-media watchdog.** Cross-origin
  embed iframes block *all* page-JS control of the player (Play, server
  switch, mute). The fork solved it: read `iframe.src` (allowed
  cross-origin) and load that URL directly in the WebView, then poll
  video progress — while stuck, click the player's own "try another"
  control (bounded, with toasts); auto-unmute once playing. As generic
  harness code this is: `DIRECT_EMBED_HOST`/`EMBED_IFRAME_HOST`
  navigation, `EMBED_PLAY_SELECTOR`, `STALL_FALLBACK_SELECTOR` +
  `STALL_TIMEOUT_MS`/`STALL_RETRY_MS`/`STALL_MAX_CLICKS`, and
  `SOUND_CONTROL_SELECTOR`. Proven on a Fire TV (video + server
  cycling live); audio state is only probe-verifiable, not visible.
- **Tab-bar overflow fix.** Six tabs + REFRESH squeeze the brand label
  to zero width; make the tab row horizontally scrollable or shrink
  tabs with the count in `CatalogActivity`.
- **Generalise item blocks beyond `<div class=item>`** if a future
  target site uses `<li>`/`<article>`: add `ITEM_BLOCK_TAG` and switch
  the balanced-tag scanner only (mechanical).
- **Keystore sample**: ship a debug-only unsigned/assemble path so
  agents can compile-check without a personal keystore (currently
  `build.sh` requires `HARNESS_KEYSTORE*` to sign).
- **Sample site fixtures**: save listing + player HTML fixtures under
  `docs/fixtures/` so regexes can be regression-tested in a unit test
  harness (this repo has no test runner today; that would be its first
  test).

#### Site-fork policy (learned from I-9/I-14 of the 67movies fork)

- Each site test lives in its own repo, seeded as a **copy** of this
  harness `main`. GitHub forbids a same-account fork ("A single user
  account cannot own both a parent and fork"), so forks are functional
  copies, not network forks.
- Site repos never merge back. Improvements flow **one way, upstream
  only**: cherry-pick the generic fix + docs, leave site config behind.
- Agents must use **absolute paths** when writing inside a fork dir and
  re-check this repo is clean after every edit (relative paths poison
  main).

## Status

- [x] Phase 0 audit & baseline clone
- [x] Phase 1 uncouple (package/rename, `SiteConfig`, config-driven
      scraper/activity/watch/ad-blocker)
- [x] Phase 1 compile check: `aapt2` + `javac --release 8` pass
- [x] Phase 2 docs (`API.md`, `AGENT_GUIDE.md`, `REQUIREMENTS.md`,
      this plan, updated `README.md`/`ARCHITECTURE.md`/`BUILDING.md`)
- [x] Phase 3 guard rails (`scripts/check-site-refs.sh`)
- [x] First real plug-in: `tv-harness-67movies` (67movies.st) — SPA
      catalogue, modal player, Fire TV verified; see that fork's
      `docs/INVESTIGATION.md` + `docs/ISSUES.md`
- [x] Backport of generic fixes: empty-selector guards, focus watcher
      window (~4 min + scrollIntoView), episode-button hiding
- [x] Direct-embed + stuck-media watchdog upstreamed as generic code
      (`DIRECT_EMBED_*`, generation-gated `WatchActivity` watchdog,
      auto-unmute, recursive web-overlay chrome hiding, media-key OSD focus,
      API 26+ WebView focus-outline suppression)
- [x] JSON API catalogue mode, optional native `DetailActivity` (with TV
      season/episode pickers), scrollable tab bar, native Search UI, and
      hardened `AdBlocker` (`BLOCKED_URL_SUBSTRINGS`, `STRICT_MAIN_FRAME_ALLOWLIST`,
      `EXTRA_BLOCKED_DOMAINS`, `BLOCKED_TLDS`, `ALLOWED_SUBRESOURCE_HOSTS`)
- [x] Watch History (`WatchHistoryStore`), Continue Watching shelf + `RECENT`
      tab, `DetailActivity` Resume / Start Over / TV progress indicators,
      HLS-resilient auto-resume, multi-target in-flight poster fan-out
      (`ISS-008`), and Native Subtitles (`SubtitleEngine` + `CC` picker +
      1080p native caption overlay + HTML5 `textTracks` fallback)
- [x] Resilience & failover hardening: multi-origin catalog failover
      (`CATALOG_ORIGINS`) + healthy-origin persistence + stale-while-error
      disk cache, fast ~1.2s embed error failover + adaptive server health
      cooldowns + actionable TV recovery overlay, `DetailActivity` episode
      retry fallback, language-aware multi-provider subtitle merging, and
      poster CDN fallback (`POSTER_FALLBACK_TEMPLATE`)
- [x] Field-notes playbook in `AGENT_GUIDE.md` (RSC traps, direct-embed
      pattern, watchdog, sound, geo-gate checklist, fork discipline)
- [ ] Remaining Phase 4 tasks (RSC flight-data JSON mode, generic HTML
      `<select>` control seam, non-`<div>` item blocks, debug build path,
      fixture tests)
