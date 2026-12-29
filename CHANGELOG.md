# Changelog

All notable changes to this project will be documented in this file. Releases up to 1.2.0 are described in the [GitHub releases](https://github.com/lingohub/android-cdn-sdk/releases).

## [Unreleased]

### Changed
- **Fewer update checks after a 429.** When the CDN reports an exhausted usage budget (`429 USAGE_LIMIT_EXCEEDED`), the SDK now pauses update checks for an hour, or for longer when the CDN's `Retry-After` asks for it. The pause is stored on the device and survives app restarts. While it lasts, `LingoHub.update()` reports the 429 to `onFailure` without contacting the CDN. Previously every `update()` call checked again. The iOS SDK behaves the same way.
- **`LingoHub.update()` paces its own checks.** Within the minimum interval after a successful update check (15 minutes; no interval in debuggable builds), `update()` returns without contacting the CDN and without calling your listener. Call it whenever your app starts or comes to the foreground: the once-a-day `CacheManager` throttle the README used to suggest is no longer needed.
- Failed update checks follow one retry and pause policy, shared with the iOS SDK and documented in the README's new "Failures and retries" section (lingohub/organization#2351):
  - A `5xx` from the CDN is retried once, after the delay the response's `Retry-After` asks for, or after a random 2–5 seconds. When the retry fails as well, update checks pause for 5 minutes, doubling with each further failed update in a row up to an hour.
  - A download the storage refuses (an expired download URL, a `5xx`) gets one fresh check for a new download URL.
  - A new app version, another environment or another CDN key starts without a pause and without the minimum interval.
  - An update check that is running when the app calls `configure()` again stops at its next step without changes: no further request (not even its retry), no install, nothing recorded over what the new configuration recorded, and no report to the listeners, except for a release it has already installed. The next `update()` call checks with the new configuration.
  - The check request is sent exactly as often as this policy says: OkHttp no longer repeats it on its own after a `408` or a `503` with `Retry-After: 0`.
  - Client errors (`400`, `401`, a `404` other than `DISTRIBUTION_NOT_FOUND`) are logged once per process instead of on every check.

### Added
- `LingoHub.setMinimumCheckInterval(interval, unit)`: the minimum time between update checks.
- **`LingoHub.wrap(context)`: downloaded translations outside Activities.** Return its resources from `getResources()` in your `Application` and your `Service`s, and `applicationContext`, WorkManager workers, and the notifications a `Service` such as a `FirebaseMessagingService` builds show the downloaded release, too; a `BroadcastReceiver` wraps the context it receives. Until now, only Activities using the LingoHub delegate did. See "Strings outside Activities" in the README (lingohub/organization#2350).

### Fixed
- **A download that was cut off is no longer installed.** If the connection ended between two files of a release, the SDK installed the part it had received, and the other texts were missing until the next release. It now checks that the archive is complete and undamaged first, and keeps the previous release otherwise (lingohub/organization#3255).
- **Large releases no longer crash the app.** The SDK read every file of a release into memory as a whole, so an app with little memory crashed when it installed a large release, and again at each start. It now reads one language at a time and needs far less memory. If a release still doesn't fit, the app keeps running with the previous release, or with its packaged strings if there is none it can read, and `onFailure` reports it (lingohub/organization#3253).
- **The first screen shows the downloaded release.** After an app start, the first screen showed the strings packaged in the app, because the SDK read the stored release only after that screen was created. `LingoHub.configure()` now starts reading it right away in the background, and a string lookup that comes earlier waits for it, usually a few hundredths of a second and at most 2 seconds after `configure()` (lingohub/organization#3248).
- **Texts for regional languages are shown.** The SDK only looked for a release language named exactly like the language of the device, such as `pt`, so texts for `pt-BR`, `zh-TW` or `es-419` never reached the app. It now picks the language for each key the way Android does for packaged strings: the exact language and region, then the general language, then another region of the same language. Names such as `pt-BR`, `pt_BR` and `pt-rBR` count as the same language, and so do `iw` and `he` or `in` and `id`. Languages in different scripts are never mixed: devices set to Traditional Chinese no longer get the texts of a release that has only `zh`, which stands for Simplified Chinese (lingohub/organization#3249).
- **A broken placeholder in a translation no longer crashes the app.** When a downloaded text can't be formatted with the arguments the app passes, for example because a translator wrote `% 1$d` instead of `%1$d`, `getString(id, ...)` and `getQuantityString(id, quantity, ...)` now show the string packaged in the app and log a warning at log level `FULL`. Mistakes in the packaged string or in the arguments still throw, as Android does (lingohub/organization#3254).
- **String lookups are safe on any thread.** A lookup that runs while a new release is installed can no longer keep serving the previous release's text until the next update.
- **`getText(id, default)` serves the downloaded translation** like `getText(id)` does. It returned the string packaged in the app.
