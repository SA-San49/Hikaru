# Hikaru Commentum v2 Integration & Community Management

This document describes Hikaru's independent integration with its deployed Commentum v2 Supabase backend (`hikaru-commentum` / `https://zlozrvndksllbijznuho.supabase.co/functions/v1`), replacing all Dantotsu comments dependencies and introducing role-aware in-app community management.

## 1. Architecture Overview

```text
Hikaru UI (AnimeCommentsOverlay / CommunityManagementScreen / MoreScreen)
    ↓
CommentsSessionController / CommunityManagementScreenModel
    ↓
CommentsRepository  (live role verification + 401/403 refresh + session isolation)
    ↓
CommentumApi + CommentumAuthProvider  (AniList / MyAnimeList / Simkl verified OAuth)
    ↓
Deployed Commentum v2 Edge Functions (https://zlozrvndksllbijznuho.supabase.co/functions/v1)
```

### Security Guarantees
- **Zero privileged secrets in the APK**: No Supabase service-role key, no admin bypass tokens, and no Dantotsu hardcoded app keys exist in client code or preferences.
- **Live server-side role verification**: Effective role is always resolved from `POST /users` (`action: "get_role"`) using the active verified tracker OAuth token (`anilist`, `mal`, or `simkl`). Roles are never persisted in preferences or hardcoded by username.
- **Cross-provider identity isolation**: Authorship and vote state use provider-qualified keys (`"<provider>:<userId>"`), preventing numeric ID collisions across AniList, MyAnimeList, and Simkl.
- **Automatic role hygiene**: Account switching or logout clears in-memory role state immediately; `401` clears the active session, and `403` forces a fresh backend role check.

## 2. Feature Parity (PR #23 → Commentum v2)

| Feature | Status | Implementation Notes |
| --- | --- | --- |
| Public comment reading | Enhanced | `GET /media` works even when signed out (`SIGNED_OUT_BROWSING` mode). |
| Create / Edit / Delete own comments | Preserved | `POST /comments` (`create`, `edit`, `delete`) with optimistic updates & rollback. |
| Nested replies & thread expand/collapse | Enhanced | Full nested reply subtree returned with `GET /media` (zero extra reply fetch round-trips). |
| Upvote / Downvote / Toggle remove | Preserved | `POST /votes` with optimistic UI update and server-confirmed reconciliation. |
| Sorting | Preserved | `top`, `newest`, `oldest`, `controversial` via `GET /media` (`lowest_rated` replaced by `controversial` to match backend). |
| Episode tagging & filtering | Preserved | Episode tags submitted via `tag` on `POST /comments`; episode filtering applied client-side over `comment.tags`. |
| Search, spoilers, markdown, profanity blur/warnings | Preserved | Full client-side search, spoiler blocks, profanity filter & pre-submit warnings retained. |
| GIF Studio & Image Attachments | Preserved | Klipy/multi-provider GIF picker, saved/recent GIFs, and `CommentImageUploader` with retry/preview retained. |
| AniList / MAL / Simkl OAuth | Expanded | Supports all three Commentum v2 verified OAuth providers. |
| Reporting comments | Enhanced | `POST /reports` (`create`) with all 7 Commentum v2 reasons (`spam`, `offensive`, `harassment`, `spoiler`, `nsfw`, `off_topic`, `other`) + optional notes. |
| Inline Moderation | New | Pin/Unpin, Lock/Unlock, Mod Delete, Warn, Mute, and Ban/Shadow-Ban directly in thread menu (role-gated). |
| In-App Community Management | New | Dedicated `CommunityManagementScreen` accessible from `More` and overlay header for `moderator`+ accounts only. |

## 3. Exact 6-Role Permission Matrix

Matches Commentum v2 `supabase/functions/shared/auth.ts` and `announcements/router.ts`:

| Capability | `user` | `moderator` | `admin` | `super_admin` | `app_owner` | `owner` |
| --- | :---: | :---: | :---: | :---: | :---: | :---: |
| Browse, post, edit/delete own, vote, report | Yes | Yes | Yes | Yes | Yes | Yes |
| Community Management entry visible | No | Yes | Yes | Yes | Yes | Yes |
| Reports Queue (`get_queue`, `resolve` / delete) | No | Yes | Yes | Yes | Yes | Yes |
| Pin/Unpin & Lock/Unlock threads | No | Yes | Yes | Yes | Yes | Yes |
| Mod Delete, Warn/Unwarn, Mute/Unmute | No | `user` | `user`, `mod` | `user`..`admin` | `user`..`admin` | All except `owner` |
| Ban / Shadow-Ban / Unban | No | No | `user`, `mod` | `user`..`admin` | `user`..`admin` | All except `owner` |
| Change User Role (`POST /users` `change_role`) | No | No | `user`↔`mod` | `user`..`admin` | `user`..`admin` | `user`..`app_owner` |
| Announcements CRUD + Publish/Archive/Delete + Analytics | No | No* | Yes | Yes | Yes | Yes |
| Dashboard Staff List / Create / Edit (`/announcements/staff`) | No | No | No | `mod`, `admin` | Backend gap (see §5) | All roles |
| Delete Dashboard Staff (`DELETE /announcements/staff/:id`) | No | No | No | No | No | Yes (protected owner safeguarded) |

*\*Backend allows moderators to create drafts, while publishing/archiving/deleting requires `admin`+.*

## 4. Integrated Commentum v2 Endpoints

- `GET /media` (`media_id`, `client_type`, `page`, `limit`, `sort`)
- `POST /comments` (`create`, `edit`, `delete`, `mod_delete`)
- `POST /votes` (`upvote`, `downvote`, `remove`)
- `POST /reports` (`create`, `get_queue`, `resolve`)
- `POST /moderation` (`pin_comment`, `unpin_comment`, `lock_thread`, `unlock_thread`, `unwarn_user`)
- `POST /users` (`get_role`, `get_profile`, `search_users_public`, `get_user_stats`, `list_users`, `search_users`, `get_user_history`, `warn_user`, `mute_user`, `unmute_user`, `ban_user`, `unban_user`, `change_role`)
- `GET /announcements`, `GET /announcements/:id`, `POST /announcements`, `PATCH /announcements/:id`, `POST /announcements/:id/publish`, `POST /announcements/:id/archive`, `DELETE /announcements/:id`, `GET /announcements/:id/analytics`
- `GET /announcements/staff`, `POST /announcements/staff`, `PATCH /announcements/staff/:id`, `DELETE /announcements/staff/:id`

## 5. Documented Backend Gaps (Honest Scope — Commentum v2 Unmodified)

1. **No server-side episode filtering on `GET /media`**: Episode filtering is applied client-side over `comment.tags`.
2. **No `lowest_rated` sort on `GET /media`**: Backend supports `top`, `newest`, `oldest`, `controversial`; Hikaru maps directly to those 4 sort modes.
3. **No standalone user-profile report endpoint**: `POST /reports` only supports reporting comments (`comment_id`).
4. **No resolved/dismissed report history endpoint**: `POST /reports` `get_queue` returns pending reports only.
5. **`app_owner` omitted in two backend checks**:
   - `announcements/router.ts` (`handleListStaff`, `handleCreateStaff`, `handleUpdateStaff`) explicitly checks `role !== 'owner' && role !== 'super_admin'`, so `app_owner` cannot access `/announcements/staff` until updated on the backend. Hikaru matches this server check honestly.
   - `users/index.ts` (`handleGetUserHistory`) omits `app_owner` in the list that reveals deleted comments in history.
6. **No OAuth HTTP endpoint for system-wide config (`system_enabled`, rate limits, keyword filters) or `ownership_audit_log` reads**: Those remain Discord-bot / server-only in Commentum v2 and are intentionally not mocked in Hikaru.
7. **Image hosting**: Commentum v2 stores Markdown image links in comment `content` rather than hosting binary uploads; Hikaru retains `CommentImageUploader` to preserve full image attachment support.
