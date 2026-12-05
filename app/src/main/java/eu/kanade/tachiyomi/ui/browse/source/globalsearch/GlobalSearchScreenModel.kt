package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.CatalogueSource

class GlobalSearchScreenModel(
    initialQuery: String = "",
    initialExtensionFilter: String? = null,
    private val preferredSourceIds: Set<String> = emptySet(),
) : SearchScreenModel(
    State(
        searchQuery = initialQuery,
    ),
) {
    private var usePreferredSources: Boolean = preferredSourceIds.isNotEmpty()

    init {
        extensionFilter = initialExtensionFilter
        if (initialQuery.isNotBlank() || !initialExtensionFilter.isNullOrBlank()) {
            if (extensionFilter != null) {
                // we're going to use custom extension filter instead
                setSourceFilter(SourceFilter.All)
            }
            search()
        }
    }

    override fun setSourceFilter(filter: SourceFilter) {
        if (usePreferredSources) {
            usePreferredSources = false
            invalidateLastSearch()
        }
        super.setSourceFilter(filter)
    }

    override fun getEnabledSources(): List<CatalogueSource> {
        val enabled = super.getEnabledSources()
        if (usePreferredSources && preferredSourceIds.isNotEmpty()) {
            val preferred = enabled.filter { "${it.id}" in preferredSourceIds }
            if (preferred.isNotEmpty()) {
                return preferred
            }
        }
        return enabled
            .filter { state.value.actualSourceFilter != SourceFilter.PinnedOnly || "${it.id}" in pinnedSources }
    }
}
