package eu.kanade.tachiyomi.data.cloud

import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared contract implemented by TelegramCatalogueSource and CloudCatalogueSource so
 * Browse, Series Merge/Unmerge, Episode List original-filename mode, Poster refresh,
 * and fast MPV playback treat Telegram and all Cloud Storage extensions uniformly.
 */
interface ExternalCatalogueSource : ConfigurableAnimeSource {
    fun isAutoGroupingEnabled(): Boolean
    fun useOriginalFileNameForEpisodes(): Boolean
    fun preferredQuality(): String
    fun markKeepCacheOnRefresh()
    fun invalidateSeriesPosterCache(animeUrl: String)
    fun cachedAliasesFor(key: String): Set<String>
    fun cachedGroupKeyForMessage(messageId: Long): String?

    companion object {
        private val _preferenceRevision = MutableStateFlow(0L)
        val preferenceRevision: StateFlow<Long> = _preferenceRevision.asStateFlow()

        fun notifyPreferenceChanged() {
            _preferenceRevision.update { it + 1L }
        }
    }
}
