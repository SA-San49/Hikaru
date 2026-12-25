package mihon.feature.announcements

import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

class AnnouncementsPreferences(private val preferenceStore: PreferenceStore) {

    fun legacyCacheBlob() = preferenceStore.getString("announcements_cache_v4", "")

    fun lastFetchedAt() = preferenceStore.getLong("announcements_last_fetched_v4", 0L)

    fun lastAutoRefreshAt() = preferenceStore.getLong("announcements_last_auto_refresh_at", 0L)

    fun lastAutoRefreshNewCount() = preferenceStore.getInt("announcements_last_auto_refresh_new_count", 0)

    fun lastAutoRefreshSucceeded() = preferenceStore.getBoolean("announcements_last_auto_refresh_succeeded", true)

    fun categoryFilter() = preferenceStore.getString("announcements_category_filter_v2", "")

    fun fetchScope() = preferenceStore.getEnum(
        "announcements_fetch_scope",
        AnnouncementFetchScope.AUTO,
    )

    fun libraryRadarOnly() = preferenceStore.getBoolean("announcements_library_radar_only", false)

    fun watchlistMediaIds() =
        preferenceStore.getStringSet("announcement_watchlist_media_ids", emptySet())

    fun notifiedReleaseDateMediaIds() =
        preferenceStore.getStringSet("announcement_notified_release_date_ids", emptySet())

    fun notifyReleaseDates() =
        preferenceStore.getBoolean("announcements_notify_release_dates", true)

    fun seenAppAnnouncementIds() =
        preferenceStore.getStringSet("app_announcement_seen_ids", emptySet())

    fun readAppAnnouncementIds() =
        preferenceStore.getStringSet("app_announcement_read_ids", emptySet())

    fun sort() = preferenceStore.getEnum(
        "announcements_sort",
        AnnouncementSort.AIRING_SOON,
    )

    fun sequelOnly() = preferenceStore.getBoolean("announcements_sequel_only", false)

    fun includeAdult() = preferenceStore.getBoolean("announcements_include_adult", false)

    fun lockBanner() = preferenceStore.getBoolean("announcements_lock_banner", false)

    fun showCatalog() = preferenceStore.getBoolean("announcements_show_catalog", true)

    fun autoRefresh() = preferenceStore.getEnum(
        "announcements_auto_refresh",
        AnnouncementAutoRefresh.ONE_DAY,
    )

    /**
     * When enabled, every loaded title (including scrolled pages beyond 300 non-18+ / 50 18+)
     * is persisted in the compressed feed cache and reused without re-fetching from AniList.
     */
    fun fullCacheLoadedTitles() =
        preferenceStore.getBoolean("announcements_full_cache_loaded_titles", false)
}
