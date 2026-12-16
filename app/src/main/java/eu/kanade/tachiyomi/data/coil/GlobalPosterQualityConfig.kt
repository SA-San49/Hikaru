package eu.kanade.tachiyomi.data.coil

import android.content.Context
import androidx.compose.runtime.Immutable
import coil3.Extras
import coil3.request.ImageRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.domain.library.model.GlobalPosterQualityMode
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.math.min

@Immutable
data class GlobalPosterQualityState(
    val enabled: Boolean = false,
    val mode: GlobalPosterQualityMode = GlobalPosterQualityMode.AUTO,
)

/**
 * Process-wide reactive holder for Global Poster Quality (Real-ESRGAN NCNN Vulkan AI upscaling)
 * so every poster surface across the app reacts immediately to settings changes.
 */
object GlobalPosterQualityHolder {

    private val _state = MutableStateFlow(GlobalPosterQualityState())
    val state: StateFlow<GlobalPosterQualityState> = _state.asStateFlow()

    fun init(libraryPreferences: LibraryPreferences) {
        update(
            enabled = libraryPreferences.globalPosterQualityEnabled().get(),
            mode = libraryPreferences.globalPosterQualityMode().get(),
        )
    }

    fun update(enabled: Boolean, mode: GlobalPosterQualityMode) {
        val next = GlobalPosterQualityState(enabled = enabled, mode = mode)
        if (_state.value != next) {
            _state.value = next
        }
        if (enabled) {
            PosterResampleExecutor.shared?.warmupGpuAsync()
        }
    }

    fun resolveScale(
        mode: GlobalPosterQualityMode,
        isLargeSurface: Boolean,
    ): Int {
        val isLowResource = PosterResampleExecutor.shared?.isLowResourceDevice ?: false
        return mode.resolveScale(
            isLargeSurface = isLargeSurface,
            isLowEndGpu = isLowResource || RealEsrganNative.isLowEndGpu(),
        )
    }
}

object GlobalPosterQualityExtras {
    val ENABLED_KEY = Extras.Key(false)
    val MODE_KEY = Extras.Key(GlobalPosterQualityMode.AUTO.name)
    val SCALE_KEY = Extras.Key(GlobalPosterQualityMode.SCALE_2X)
    val TARGET_WIDTH_KEY = Extras.Key(0)
    val TARGET_HEIGHT_KEY = Extras.Key(0)
}

fun ImageRequest.Builder.globalPosterQuality(
    mode: GlobalPosterQualityMode,
    aiScale: Int,
    targetWidthPx: Int,
    targetHeightPx: Int,
): ImageRequest.Builder = apply {
    extras[GlobalPosterQualityExtras.ENABLED_KEY] = true
    extras[GlobalPosterQualityExtras.MODE_KEY] = mode.name
    extras[GlobalPosterQualityExtras.SCALE_KEY] = aiScale
    extras[GlobalPosterQualityExtras.TARGET_WIDTH_KEY] = targetWidthPx
    extras[GlobalPosterQualityExtras.TARGET_HEIGHT_KEY] = targetHeightPx
}

fun Context.displayShortEdgePx(): Int {
    val metrics = resources.displayMetrics
    return min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
}
