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
        label = "Auto (Smart GPU AI)",
        shortLabel = "Auto",
        description = "Fast 2x on grids and low-end GPUs, 4x on large covers and flagship GPUs",
    ),
    X2(
        scaleFactor = AI_SCALE_2X,
        label = "2x (Fast GPU AI)",
        shortLabel = "2x",
        description = "Real-ESRGAN AnimeVideo v3 2x • Fast GPU upscaling",
    ),
    X4(
        scaleFactor = AI_SCALE_4X,
        label = "4x (Ultra GPU AI)",
        shortLabel = "4x",
        description = "Real-ESRGAN AnimeVideo v3 4x • Maximum anime detail",
    ),
    ;

    fun resolveScale(
        isLargeSurface: Boolean,
        isLowEndGpu: Boolean,
    ): Int {
        return when (this) {
            AUTO -> if (isLowEndGpu && !isLargeSurface) SCALE_2X else SCALE_4X
            X2 -> SCALE_2X
            X4 -> SCALE_4X
        }
    }

    companion object {
        const val SCALE_2X = AI_SCALE_2X
        const val SCALE_4X = AI_SCALE_4X
    }
}
