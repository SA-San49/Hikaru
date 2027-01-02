package eu.kanade.tachiyomi.data.iptv

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class IptvRepoType {
    @SerialName("m3u") M3U,
    @SerialName("json_repo") JSON_REPO,
    @SerialName("xtream") XTREAM,
}

@Serializable
data class IptvRepo(
    val id: String,
    val name: String,
    val url: String,
    val type: IptvRepoType = IptvRepoType.M3U,
    val author: String? = null,
    val website: String? = null,
    val userAgent: String? = null,
    val username: String? = null,
    val password: String? = null,
    val streamFormat: String = "m3u8",
    val isVisible: Boolean = true,
    val lastUpdatedMs: Long = 0L,
    val channelCount: Int = 0,
    val lastError: String? = null,
    val hasCustomName: Boolean = false,
)

@Serializable
data class IptvChannel(
    val id: String,
    val number: Int,
    val name: String,
    val streamUrl: String,
    val groupTitle: String = "General",
    val logoUrl: String? = null,
    val tvgId: String? = null,
    val country: String? = null,
    val language: String? = null,
    val resolution: String? = null,
    val qualityLabel: String? = null,
    val userAgent: String? = null,
    val referrer: String? = null,
    val origin: String? = null,
    val isVod: Boolean = false,
    val repoId: String = "",
    val repoName: String = "",
)

@Serializable
data class IptvUserState(
    val repos: List<IptvRepo> = emptyList(),
    val favoriteChannelIds: Set<String> = emptySet(),
    val recentChannelIds: List<String> = emptyList(),
    val defaultsSeeded: Boolean = false,
)

@Serializable
data class IptvCatalogJson(
    val name: String? = null,
    val author: String? = null,
    val website: String? = null,
    val playlists: List<IptvCatalogPlaylistJson> = emptyList(),
)

@Serializable
data class IptvCatalogPlaylistJson(
    val name: String? = null,
    val url: String? = null,
    val category: String? = null,
    val userAgent: String? = null,
)

data class IptvQuickAddPreset(val name: String, val url: String, val description: String)

object IptvPresets {
    val starterPresets: List<IptvQuickAddPreset> = emptyList()
}

object IptvDefaultRepos {
    const val WORKING_URL = "https://raw.githubusercontent.com/SA-San49/Hikaru-IPTV/main/generated/Hikaru-IPTV(Working).m3u"
    const val ALL_URL = "https://raw.githubusercontent.com/SA-San49/Hikaru-IPTV/main/generated/Hikaru-IPTV(All).m3u"
    const val INCONSISTENT_URL = "https://raw.githubusercontent.com/SA-San49/Hikaru-IPTV/main/generated/Hikaru-IPTV(Inconsistent).m3u"

    fun createDefaults(): List<IptvRepo> = listOf(
        IptvRepo(
            id = IptvRepoUrlHelper.stableId("iptv", WORKING_URL),
            name = "Hikaru IPTV (Working)",
            url = WORKING_URL,
            type = IptvRepoType.M3U,
            isVisible = true,
            hasCustomName = true,
        ),
        IptvRepo(
            id = IptvRepoUrlHelper.stableId("iptv", ALL_URL),
            name = "Hikaru IPTV (All)",
            url = ALL_URL,
            type = IptvRepoType.M3U,
            isVisible = false,
            hasCustomName = true,
        ),
        IptvRepo(
            id = IptvRepoUrlHelper.stableId("iptv", INCONSISTENT_URL),
            name = "Hikaru IPTV (Inconsistent)",
            url = INCONSISTENT_URL,
            type = IptvRepoType.M3U,
            isVisible = false,
            hasCustomName = true,
        ),
    )
}

@Serializable
data class IptvMeasuredQuality(
    val height: Int = 0,
    val bitrateKbps: Int = 0,
)
