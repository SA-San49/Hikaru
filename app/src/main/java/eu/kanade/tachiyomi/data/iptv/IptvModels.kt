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
    val starterPresets = listOf(
        IptvQuickAddPreset("IPTV-Org Global", "https://iptv-org.github.io/iptv/index.m3u", "Worldwide public channels"),
        IptvQuickAddPreset("IPTV-Org Animation", "https://iptv-org.github.io/iptv/categories/animation.m3u", "Animation & anime channels"),
    )
}

@Serializable
enum class IptvHealthStatus { UNKNOWN, ONLINE, SLOW, OFFLINE }

@Serializable
data class IptvChannelHealth(
    val status: IptvHealthStatus = IptvHealthStatus.UNKNOWN,
    val latencyMs: Int = 0,
    val checkedAtMs: Long = 0L,
    val measuredHeight: Int = 0,
    val measuredBitrateKbps: Int = 0,
    val isPlaybackVerified: Boolean = false,
    val httpCode: Int = 0,
)

data class IptvScanProgress(
    val isScanning: Boolean = false,
    val scanned: Int = 0,
    val total: Int = 0,
    val onlineCount: Int = 0,
    val offlineCount: Int = 0,
)
