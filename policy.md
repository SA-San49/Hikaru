# Hikaru Privacy Policy

**Effective date: December 1, 2026**

Hikaru (`app.hikaru`) is an independent, open-source Android anime and personal media client, with its official project homepage at [https://sa-san49.github.io/Hikaru/](https://sa-san49.github.io/Hikaru/) and source repository at [https://github.com/SA-San49/Hikaru](https://github.com/SA-San49/Hikaru).

This Privacy Policy explains truthfully how information is handled when you use the Hikaru Android application or visit the Hikaru website.

## 1. Core Principle: You Are in Control of Everything

**Hikaru does not operate a central user-account server, cloud proxy, or advertising network. Official Hikaru Android builds are compiled without Firebase Analytics, Firebase Crashlytics, or ad tracking SDKs (`-Pinclude-telemetry=false`).**

Everything inside Hikaru—your library, episode history, player preferences, local folders, extensions, trackers, and optional external storage or AI integrations—is **configured, initiated, and stored locally under your direct control on your device**.

When you choose to connect an external service (such as Google Drive, Dropbox, MEGA, Microsoft OneDrive, pCloud, Telegram, an anime tracker, or your own AI key), your device communicates **directly** with that service provider on your instruction.

## 2. Information Stored Locally on Your Device

To function as a local media client, Hikaru stores app data only in private app storage or directories you explicitly select on your Android device:

- **Library & Playback Data:** Titles you add to your library, watch progress, bookmarks, episode history, playback settings, and subtitle/shader preferences.
- **Downloads & Local Folders:** Media files you explicitly choose to download or local Storage Access Framework (SAF) folders you grant Hikaru permission to read.
- **Optional User-Configured Credentials & Tokens:** OAuth tokens, account labels, storage quota summaries, session data, or personal API keys only if you actively sign in to or configure an external integration.

Hikaru developers never receive, collect, harvest, or have access to the data stored on your device.

## 3. Google User Data & Google Drive Integration

Connecting Google Drive inside Hikaru (**Settings / External storage and services → Google Drive**) is **100% optional** and is never required to use the application.

### How Authorization Works

- Sign-in is initiated only when you tap **Continue with Google Drive** and authorize access in your device's default system browser using OAuth 2.0 with PKCE (`S256`) and a local-only loopback redirect (`http://127.0.0.1:53682/`).
- You may use your own Google Cloud OAuth Client ID and control access directly from your Google Account.

### Google OAuth Scopes Requested & Why

When you authorize Google Drive in Hikaru, the app requests only minimal, read-only permissions:

1. **`https://www.googleapis.com/auth/drive.readonly`** — Used strictly to let you browse your Google Drive folders (including "My Drive" and "Shared with me"), view folder/media metadata (names, file sizes, timestamps, MIME types), and stream or download media files you personally select for playback or offline viewing on your device. **Hikaru has no write permission and cannot create, modify, rename, share, or delete any file on your Google Drive.**
2. **`https://www.googleapis.com/auth/userinfo.email`** (along with Google Drive `about` user/quota fields) — Used solely to display your signed-in email address and Google Drive storage quota inside Hikaru's local interface so you can confirm which account is connected.

### How Google User Data Is Used, Stored & Protected

- **On-Device Only:** Your OAuth access token, refresh token, account email, and storage quota summary are saved locally on your device (`SharedPreferences`). Directory listings are held temporarily in memory while browsing.
- **Direct Transfer:** Video streams and downloads travel directly over HTTPS between Google's servers and your Android device (buffered locally via an internal loopback-only player proxy bound strictly to `127.0.0.1`, unreachable from outside your device).
- **Zero External Sharing or Selling:** Hikaru never transmits your Google tokens, email address, file lists, or media files to any developer server, analytics provider, data broker, or advertiser.

### Google API Services User Data Policy (Limited Use Disclosure)

Hikaru's use and transfer to any other app of information received from Google APIs strictly adheres to the [Google API Services User Data Policy](https://developers.google.com/terms/api-data-user-data-policy), including the **Limited Use** requirements:

- Google user data is used exclusively to provide or improve user-facing features directly requested by you inside Hikaru on your device.
- Google user data is **never** sold, rented, or transferred to third parties (except direct API requests sent back to Google on your command).
- Google user data is **never** used for serving advertisements, personalized ads, retargeting, creditworthiness evaluation, or training generalized AI or machine-learning models.

## 4. Other Optional Cloud, Messaging, Tracking & AI Services

Hikaru supports additional optional integrations that you control completely:

- **Dropbox, MEGA, Microsoft OneDrive & pCloud:** Optional user-initiated cloud connections (browser OAuth 2.0 + PKCE for Dropbox/OneDrive/pCloud; direct client-side encrypted session key derivation for MEGA where passwords are used locally and never saved to disk). Tokens remain locally on your device.
- **Telegram Integration:** Optional local TDLib client controlled by your own Telegram login or public handle entries; media stays under your device cache settings (`Cache Telegram media` defaults to OFF).
- **Anime Trackers:** Optional progress synchronization with services you authorize (such as MyAnimeList, AniList, Kitsu, Shikimori, Simkl, Bangumi, and Trakt).
- **Third-Party Browse Extensions:** Extensions are installed and removed solely at your discretion. Requests made through an extension go directly to the source you selected and are governed by that source's own privacy terms.
- **Bring-Your-Own-Key (BYOK) Diagnostic Assistant:** If you configure your own AI API key and trigger a diagnostic check, only the prompt/context you initiate is sent directly from your device to your chosen AI provider.

## 5. Diagnostics, Analytics & Website Hosting

- **Android App:** Official release and preview builds compile with `-Pinclude-telemetry=false`, disabling Firebase Analytics and Firebase Crashlytics. The Android manifest also explicitly disables advertising ID collection (`google_analytics_adid_collection_enabled=false`) and WebView metrics (`android.webkit.WebView.MetricsOptOut=true`).
- **Third-Party Builds:** If you install a fork or custom build compiled by someone else with telemetry enabled, inspect that build's source configuration.
- **Hikaru Website (`https://sa-san49.github.io/Hikaru/`):** This website is a static site hosted on GitHub Pages. It sets no tracking cookies, embeds no third-party ad scripts, and includes no analytics trackers or contact forms. GitHub may process standard HTTP request logs to serve and secure GitHub Pages in accordance with the GitHub Privacy Statement.

## 6. Data Retention, Deletion & Access Revocation

You remain in complete control of retention and deletion at all times:

- **Disconnect In-App:** Open Hikaru → **External storage and services** → select Google Drive (or any other provider) → tap **Disconnect**. This immediately removes saved OAuth tokens and clears in-memory session state on your device.
- **Revoke via Google Account:** You can revoke Hikaru's access to your Google account at any time from [Google Account Third-Party Access Settings](https://myaccount.google.com/permissions).
- **Full App Data Removal:** Clear Hikaru's app storage in Android Settings or uninstall the application to erase all locally stored preferences, library entries, tokens, and cached data.

## 7. Children's Privacy

Hikaru does not knowingly collect personal information from children or any user through a central service. Parents and guardians remain responsible for supervising extensions, cloud accounts, and media sources configured on a device.

## 8. Changes to This Privacy Policy

This Privacy Policy may be updated as Hikaru evolves. Any changes will be published in [`policy.md`](https://github.com/SA-San49/Hikaru/blob/main/policy.md) and reflected on [`https://sa-san49.github.io/Hikaru/privacy-policy`](https://sa-san49.github.io/Hikaru/privacy-policy) with an updated effective date.

## 9. Contact

If you have questions, privacy concerns, or requests regarding this Privacy Policy or Hikaru's data handling practices:

- **GitHub Issues:** [https://github.com/SA-San49/Hikaru/issues](https://github.com/SA-San49/Hikaru/issues)
- **GitHub Discussions:** [https://github.com/SA-San49/Hikaru/discussions](https://github.com/SA-San49/Hikaru/discussions)
- **Discord Community:** [https://discord.gg/XbYhAzsrPR](https://discord.gg/XbYhAzsrPR)
- **Terms of Service:** [https://sa-san49.github.io/Hikaru/terms](https://sa-san49.github.io/Hikaru/terms)

Please do not post private credentials, tokens, or sensitive personal information in public issue threads.
