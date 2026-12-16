package tachiyomi.domain.library.model

private const val AI_SCALE_2X = 2
private const val AI_SCALE_4X = 4

enum class GlobalPosterQualityMode(
    val scaleFactor: Int?,
    val label: String,
    val shortLabel: String,
    val description: String,
) {
    AUTO(
        scaleFactor = null,
        label = "Auto AI (Smart 2x / 4x)",
        shortLabel = "Auto AI",
        description = "Instant 2x AI on grids and low-end GPUs, full 4x Ultra AI on detail & enlarged covers",
    ),
    X2(
        scaleFactor = AI_SCALE_2X,
        label = "Fast AI (2x)",
        shortLabel = "2x AI",
        description = "Real-ESRGAN AnimeVideo v3 2x • Instant GPU upscaling with crisp lines",
    ),
    X4(
        scaleFactor = AI_SCALE_4X,
        label = "Ultra AI (4x)",
        shortLabel = "4x AI",
        description = "Real-ESRGAN AnimeVideo v3 4x • Maximum anime line & texture reconstruction",
    ),
    ;

    fun resolveScale(
        isLargeSurface: Boolean,
        isLowEndGpu: Boolean,
    ): Int {
        return when (this) {
            AUTO -> if (isLargeSurface) SCALE_4X else if (isLowEndGpu) SCALE_2X else SCALE_4X
            X2 -> SCALE_2X
            X4 -> SCALE_4X
        }
    }

    companion object {
        const val SCALE_2X = AI_SCALE_2X
        const val SCALE_4X = AI_SCALE_4X
    }
}
