package eu.kanade.tachiyomi.data.coil

import android.content.Context
import androidx.compose.runtime.Immutable
import coil3.Extras
import coil3.request.ImageRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.domain.library.model.PosterResolutionPreset
import tachiyomi.domain.library.service.LibraryPreferences
import kotlin.math.min

@Immutable
data class GlobalPosterResolutionState(
    val enabled: Boolean = false,
    val preset: PosterResolutionPreset = PosterResolutionPreset.AUTO,
)

/**
 * Process-wide reactive holder for Global Poster Resolution so every poster surface (Library,
 * Extensions/Browse, Details, History, Updates, Related, Cast, Dialogs) reacts immediately
 * without registering per-item SharedPreferences listeners.
 */
object GlobalPosterResolutionHolder {

    private val _state = MutableStateFlow(GlobalPosterResolutionState())
    val state: StateFlow<GlobalPosterResolutionState> = _state.asStateFlow()

    fun init(libraryPreferences: LibraryPreferences) {
        update(
            enabled = libraryPreferences.globalPosterResolutionEnabled().get(),
            preset = libraryPreferences.globalPosterResolutionPreset().get(),
        )
    }

    fun update(enabled: Boolean, preset: PosterResolutionPreset) {
        val next = GlobalPosterResolutionState(enabled = enabled, preset = preset)
        if (_state.value != next) {
            _state.value = next
        }
    }
}

object GlobalPosterResolutionExtras {
    val ENABLED_KEY = Extras.Key(false)
    val PRESET_KEY = Extras.Key(PosterResolutionPreset.AUTO.name)
    val TARGET_WIDTH_KEY = Extras.Key(0)
    val TARGET_HEIGHT_KEY = Extras.Key(0)
}

fun ImageRequest.Builder.globalPosterResolution(
    preset: PosterResolutionPreset,
    targetWidthPx: Int,
    targetHeightPx: Int,
): ImageRequest.Builder = apply {
    extras[GlobalPosterResolutionExtras.ENABLED_KEY] = true
    extras[GlobalPosterResolutionExtras.PRESET_KEY] = preset.name
    extras[GlobalPosterResolutionExtras.TARGET_WIDTH_KEY] = targetWidthPx
    extras[GlobalPosterResolutionExtras.TARGET_HEIGHT_KEY] = targetHeightPx
}

fun Context.displayShortEdgePx(): Int {
    val metrics = resources.displayMetrics
    return min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
}
