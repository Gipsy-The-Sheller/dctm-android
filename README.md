# DCTM Android WebView app

Android WebView shell around the DCTM static site
(`Gipsy-The-Sheller/Gipsy-The-Sheller.github.io`). The web front-end (Vue 3,
D3, PDF.js, offline data layer, photo tools, curation overlay) lives in the
website repository; this repository holds only the native shell, version
metadata, release/CI workflows and the Gitee release publishing script.

- **Separate source repository** — Android source lives here; CI builds fetch
  the website repository (`main`) at build time.
- **Bundled offline baseline** — `scripts/build_android_assets.py` in the
  website repo copies the static site into `app/src/main/assets/` (ignored by
  git). Gradle's `syncWebAssets` task runs it automatically before every build.
  The files are served through `WebViewAssetLoader` at
  `https://appassets.androidplatform.net/`.
- **Local JSON + sync** — `dctm-offline.js` stores synced datasets in
  IndexedDB and syncs changed canonical files from GitHub Pages using
  `dctm-offline-manifest.json`. Sync runs on foreground, network changes and
  manually from the floating “同步” panel.
- **Web hot updates** — `WebHotUpdateManager` checks
  `https://gipsy-the-sheller.github.io/android-web-update/latest.json` on
  GitHub Pages, downloads `dctm-web.zip`, verifies its SHA-256 and size, safely
  extracts it into app-private storage and atomically switches the active
  version. `MainActivity` serves files from the active hot directory first,
  falling back to APK assets. Installing a new APK (`versionCode` change)
  automatically discards hot files created for the old APK. The “我的 → 应用更
  新” panel can check updates, show bundled/active web versions and restore the
  bundled web assets. Native Java bridge changes still require a new APK.
- **Share overlay JSON / PDF library / external links** — same as before:
  `DctmAndroid.shareJson`, local PDFs in private storage, system file picker
  and browser handoff for external links.

## Versioning

Semantic version is stored in `version.properties`:

```properties
VERSION_NAME=1.1.1
VERSION_CODE=6
```

Release tags must match `v<VERSION_NAME>` (for example `v1.1.1`).
`versionCode` must increase with every released APK.

## Build locally

Requirements: JDK 17+, Android SDK (`platforms;android-36`,
`build-tools;36.0.0`), Python 3, and a sibling checkout of the website repo
(`../Gipsy-The-Sheller.github.io`). Override with `-PdctmSiteRepo=...` or
`DCTM_SITE_REPO=...`.

```bash
./gradlew assembleDebug
# release (env-based signing):
export ANDROID_KEYSTORE_PATH=/path/to/dctm-release.jks
export ANDROID_KEYSTORE_PASSWORD=...
export ANDROID_KEY_ALIAS=dctm
export ANDROID_KEY_PASSWORD=...
./gradlew assembleRelease
```

Outputs: `app/build/outputs/apk/debug/app-debug.apk` and
`app/build/outputs/apk/release/app-release.apk`.

## CI and dual-source releases

- `.github/workflows/ci.yml` builds the debug APK on pushes / PRs / manual
  dispatch and uploads it as a workflow artifact.
- `.github/workflows/release.yml` runs on `v*` tags: builds a signed release
  APK, creates the GitHub Release with `dctm-<version>.apk` and its `.sha256`,
  then runs `scripts/publish_gitee_release.py` to create/update the release and
  upload the same assets to `ZJXMolls/dctm-android` on Gitee.

Required GitHub Actions secrets for `release.yml`:

| Secret | Purpose |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64 of the release keystore (`.jks`) |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias |
| `ANDROID_KEY_PASSWORD` | Key password |
| `GITEE_TOKEN` | Gitee personal access token, minimal scope `projects` |

The Gitee token is only sent in the `Authorization` header and never printed.
On Gitee, create a dedicated private token at
<https://gitee.com/profile/personal_access_tokens> with only the `projects`
scope (Gitee has no per-repository API token scope; use a dedicated token and
rotate it if needed).

## Hot-update publishing (website repo)

The website repository's `.github/workflows/publish-web-update.yml` builds
`android-web-update/latest.json` + `android-web-update/dctm-web.zip` on every
front-end change and commits them to `main`, so GitHub Pages serves them. The
bundle excludes canonical datasets (synced separately by the offline layer) and
`dctm/preview/`.

## Notes

- `minSdk 26`, `targetSdk 34`, `compileSdk 36`. Programmatic UI; no XML layouts.
- App origin is `https://appassets.androidplatform.net/`; IndexedDB/localStorage
  persist under that origin.
- The release keystore for this project is kept outside the repository
  (`~/.dctm/` on the maintainer machine); back it up securely.
- External images and PDF URLs require network or a locally picked file; they
  are not part of the offline JSON snapshot.
