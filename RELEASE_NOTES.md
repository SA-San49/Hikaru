<!-- version: 0.5.225 -->
<!--
  Hand-written release notes for v0.5.225 (PR #19).
  Everything outside this comment block is published verbatim to GitHub Releases
  and the Discord update channel.
-->

Hey everyone! **Hikaru v0.5.225** is a quick stability update that fixes a crash when opening **Extension Health** with certain third-party anime extensions installed. 🛠️

### 🐛 Bug Fixes
- **Fixed Extension Health Crash**: Opening **Extension Health** no longer crashes the app when scanning third-party extensions that use incompatible or older/newer extension components (such as Anichi).
- **Safer Extension Scanning**: Incompatible extensions are now gracefully reported as offline instead of interrupting diagnostics for your other sources.

### ✨ Stability Improvements
- **Reliable Pull-to-Refresh**: The refresh spinner in **Extension Health** now always finishes cleanly, even if a diagnostic scan is cancelled or encounters an error.
- **Accurate Offline Metrics**: Average latency now displays cleanly when no extensions are currently reachable, and sources using custom ports resolve more reliably.
