# Hikaru Architecture & Review Rules

Operator reference for Mira (`read_file` target from `.github/mira/mira.yaml`).
This file replaces a root `AGENTS.md` to keep the Hikaru repo root untouched.

## Gradle Module Map (verified from `settings.gradle.kts`)

| Module | Responsibility |
| --- | --- |
| `:app` | Android app entry point, UI screens, Compose navigation, MPV player, downloaders, workers, alarms, DI wiring |
| `:domain` | Domain models, repository interfaces, interactors/use-cases (keep Android framework dependencies out) |
| `:data` | SQLDelight schemas/queries, database handlers, repository implementations |
| `:core:common` | Shared Kotlin/Android utilities, network helpers, preference wrappers, coroutine helpers |
| `:core:archive` | Archive extraction / zip / rar / tar stream helpers |
| `:core-metadata` | Metadata serialization and shared DTO models |
| `:presentation-core` | Reusable Jetpack Compose components, theming, modifiers, paging helpers |
| `:presentation-widget` | Glance / home-screen widgets |
| `:source-api` | Public extension API contract (binary compatibility critical for extensions-lib 14/16/17) |
| `:source-local` | Local filesystem / SAF media source implementation |
| `:telemetry` | Crash/telemetry integration hooks (do not hardcode tokens or leak PII) |
| `:flagkit` | Country flag assets/module (excluded from diff review) |
| `:macrobenchmark` | Baseline profile / startup benchmark module |
| `:i18n`, `:i18n-aniyomi`, `:i18n-kmk`, `:i18n-ank`, `:i18n-sy` | Weblate-managed localization modules (excluded from review) |

Note: Version catalogs live under `gradle/*.versions.toml` (`kotlinx`, `androidx`, `compose`, `sylibs`, `aniyomilibs`).

## Detekt & Contributor Boundaries (`config/detekt/detekt.yml`, `CONTRIBUTING.md`)

- Detekt enforces `maxIssues: 0`, `MaxLineLength: 140`, `WildcardImport`, `MagicNumber`, `ComplexCondition`, `LongParameterList`, `TooManyFunctions`, and naming/formatting rules in CI (`./gradlew detekt`).
  **Do not** file style/formatting/import-order/KDoc comments that Detekt or ktlint already cover.
- Translations under `i18n*/**` are managed through Weblate; **never** suggest manual edits there.
- `applicationId` and `ACRA_URI` in `app/build.gradle.kts` must only be changed in forks, never flagged as defects in upstream PRs.
- Keep `source-api` signatures backward compatible with installed extensions unless a breaking ABI bump is explicitly intended.

## Deep Defect Checklist

### 1. Coroutines & Concurrency
- Never swallow `CancellationException` inside `catch (e: Exception)` or `runCatching` on suspending paths; rethrow it.
- Guard shared mutable state (caches, maps, playback/download flags) with `Mutex`, `Atomic*`, or confined dispatchers.
- Never run blocking network, file, SAF, SQLite, or FFmpeg I/O on `Dispatchers.Main`.
- Ensure Flow emissions follow exception transparency and coroutine scopes are cancelled with their lifecycle owner.

### 2. Jetpack Compose & Lifecycle
- Avoid unstable `List`/`Map` parameters or un-memoized lambdas inside high-frequency lists/carousels/player HUDs.
- Side effects (`toast`, network calls, listeners) must live inside `LaunchedEffect`/`DisposableEffect`/`rememberCoroutineScope`.
- Do not retain `Activity` or `View` references inside `ViewModel`, singletons, or long-lived coroutine lambdas.

### 3. MPV Video Engine, Shaders & Live IPTV
- Guard every `MPVLib.*` call against destroyed/detached player state (`isExiting` / surface teardown races).
- Restore MPV options (`cookies`, `keep-open`, `force-seekable`, `demuxer-lavf-*`, `stream-lavf-o`, `hwdec`, cache) when switching from live IPTV to VOD/local playback.
- Verify PiP transitions do not prematurely cancel live-edge catch-up or leak playback speed overrides (reset `speed` to `1.0`).
- Check Anime4K shader fallback logic for infinite retry loops, audio-focus handling, and persisted SAF subtitle URI permissions.

### 4. Downloader, HLS/DASH & SAF Storage
- Write downloads to `_tmp` and rename atomically only after integrity/size verification.
- Close all `InputStream`, `OutputStream`, `ParcelFileDescriptor`, `Cursor`, and pooled buffers in `use {}`/`finally`.
- Enforce pre-flight free-space checks (e.g., >= 200 MB headroom or >= 1.5x expected size for FFmpeg remux/merge).
- Watch for byte-range off-by-one errors, AES-128 HLS IV/key handling bugs, and O(N) `DocumentFile` traversal on Android 11+.

### 5. Cache, Memory & APK Size
- Bound OkHttp/Coil/in-memory caches with size limits and TTL/eviction rules.
- Downsample large images/posters (avoid full-resolution bitmap retention on scroll or carousels).
- Flag unrequested native `.so` additions or large uncompressed assets that bloat APK size.

### 6. Background Work & Android 12-15+
- Guard exact alarms with `canScheduleExactAlarms()` on API 31+; verify Direct Boot / reboot recovery paths for schedule alarms.
- Declare and pass matching `ForegroundServiceType` on Android 14+ (API 34+).
- Verify `WorkManager` unique work policy, constraints, and exponential backoff handling.

### 7. Security & Auth
- Never hardcode API keys, tokens, keystores, webhook URLs, or passwords.
- Enforce server-side authorization checks; do not rely solely on client-side AniList/Commentum role checks.
- Sanitize filenames/paths against traversal (`..`, absolute paths, separator injection) before writing or extracting archives.
- Validate Intent/deep-link/WebView URL schemes (`http`/`https` allowlists, SSRF/redirect guards on catalog-supplied URLs).
- Parameterize all SQLDelight queries; never interpolate untrusted strings into raw SQL.

### 8. Review Output Standard
- Cite the exact file path, line range, callers/callees checked, failure trigger, runtime impact, and minimal drop-in Kotlin fix.
- If a claim cannot be confirmed against actual repository code, do not report it as a confirmed defect.
