<!-- version: 0.5.224 -->
<!--
  Hand-written release notes for v0.5.224 (PR #18).
  Everything outside this comment block is published verbatim to GitHub Releases
  and the Discord update channel.
-->
Hey everyone! **Hikaru v0.5.224** is live with one of our biggest content updates yet — introducing **External Storage & Services**, full **Telegram**, **Google Drive**, **Dropbox**, and **MEGA** integration, one-tap **Browse Extensions**, ultra-fast buffered streaming, and a smoother Download Queue! 🚀

### 📡 External Storage & Services + Telegram Integration
- **Unified External Storage Hub**: Connect and manage your cloud drives and Telegram inside **Settings → External storage and services** with official brand icons and live connection status.
- **Flexible Telegram Login & Public Channels**: Sign in via phone code, 2FA password, or **QR Code** (with direct **Open in Telegram**, **Copy link**, and reliable **Use a different number** session reset) — or add public channels and `t.me` video post links without signing in.
- **Zero-Bloat Media Caching**: Telegram media caching defaults to **OFF** to protect device storage, with a top-right settings toggle to customize caching anytime.

### ☁️ Cloud Storage Drives & Google Drive Sync
- **Google Drive, Dropbox & MEGA**: Sign in seamlessly via browser OAuth (Google Drive & Dropbox) or encrypted direct API login with 2FA (MEGA) — no manual Client ID or Secret setup required.
- **Clean Media-Only Browsing**: Cloud folders adopt your active app theme and filter strictly to video files, image files, and folders, complete with in-app image previews.
- **Updated Google Drive Backup Sync**: **Data and storage → Sync → Google Drive** now uses streamlined direct Drive REST sync with the unified OAuth client.

### 🧩 One-Tap Browse Extensions & Series Organization
- **Theme-Matched Extension Toggle**: Tap the glowing extension icon on any Telegram channel/chat or cloud drive (or long-press on Telegram) to add it to **Browse** — with each cloud drive registering once across your whole drive to prevent folder duplicates.
- **Smart Grouping, Merge & Unmerge**: Customize **Auto grouping**, **Use original file name at episode list**, and **Original** quality playback per extension. Long-press to **Merge** series with automatic fallback episode numbering, or **Unmerge** individual episodes anytime.
- **Automatic Posters**: Matches local cloud/Telegram cover images first with automatic AniList cover lookup and pull-to-refresh support.

### ⚡ High-Speed Streaming & Smoother Download Queue
- **Fast Progressive Chunked Playback**: Adaptive read-ahead chunk buffering pre-warms video headers and seek tables (maintaining up to 15 MB+ rolling read-ahead) for rapid startup and smooth seeking on both small and multi-gigabyte videos across Telegram and all cloud drives.
- **Reliable Video Surface & Downloads**: Fixed black-screen / audio-only playback issues, integrated Telegram and Cloud videos directly into the **Download Queue** with smooth 1.25s live speed & ETA updates, and added instant Download-to-Delete toggles.

### 🛠️ Under the Hood
- **Compact APK Downloads**: Kept compressed native packaging so release APKs stay light and fast to download.
- **Verified Policies**: Updated **Hikaru** privacy policy and terms pages for smoother Google OAuth verification.
