package eu.kanade.presentation.more.settings.widget

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import mihon.feature.airingschedule.AiringScheduleEntry
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.airingschedule.components.BellNotifyState
import mihon.feature.airingschedule.components.ScheduleAnimeCard
import mihon.feature.airingschedule.components.SchedulePosterOptions
import mihon.feature.airingschedule.components.schedulePosterDimensionsDp
import tachiyomi.domain.library.model.PosterResolutionPreset
import java.time.Instant
import kotlin.math.roundToInt

private const val SLIDER_STEP_DIVISOR = SchedulePreferences.POSTER_CARD_SCALE_STEP_PERCENT
private const val SLIDER_STEPS =
    ((SchedulePreferences.MAX_POSTER_CARD_SCALE_PERCENT - SchedulePreferences.MIN_POSTER_CARD_SCALE_PERCENT) /
        SLIDER_STEP_DIVISOR) - 1
private const val PREVIEW_OFFSET_SECONDS = 7800L
private const val PREVIEW_EPISODE_NUMBER = 12
private const val PREVIEW_TOTAL_EPISODES = 24
private const val PREVIEW_AVERAGE_SCORE = 89
private const val PREVIEW_SCHEDULE_ID = -1
private const val PREVIEW_MEDIA_ID = -1
private const val PERCENT_ROUND_DIVISOR = 5
private const val DIALOG_WIDTH_FRACTION = 0.94f
private val DialogCorner = 24.dp
private val DialogElevation = 6.dp
private val DialogContentPadding = 20.dp
private val PreviewContainerCorner = 16.dp
private val PreviewContainerBorder = 1.dp
private val PreviewContainerVerticalPadding = 8.dp
private val BadgeCorner = 8.dp
private val BadgeHorizontalPadding = 10.dp
private val BadgeVerticalPadding = 4.dp
private val DialogSectionSpacing = 14.dp
private val SmallSpacing = 8.dp

/**
 * Preference row + interactive live-preview dialog for adjusting schedule anime card poster size
 * between 25% and 180% (default 100%).
 */
@Composable
fun SchedulePosterSizePreferenceWidget(
    scalePercent: Int,
    adaptiveResolutionEnabled: Boolean,
    resolutionPreset: PosterResolutionPreset,
    onScaleChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clampedScale = SchedulePreferences.clampPosterCardScalePercent(scalePercent)
    var showDialog by remember { mutableStateOf(false) }

    val subtitle = if (clampedScale == SchedulePreferences.DEFAULT_POSTER_CARD_SCALE_PERCENT) {
        "$clampedScale% (Default)"
    } else {
        "$clampedScale%"
    }

    TextPreferenceWidget(
        modifier = modifier,
        title = "Schedule poster size",
        subtitle = subtitle,
        onPreferenceClick = { showDialog = true },
    )

    if (showDialog) {
        SchedulePosterSizeDialog(
            initialScalePercent = clampedScale,
            adaptiveResolutionEnabled = adaptiveResolutionEnabled,
            resolutionPreset = resolutionPreset,
            onDismiss = { showDialog = false },
            onConfirm = { updated ->
                onScaleChange(updated)
                showDialog = false
            },
        )
    }
}

@Composable
private fun SchedulePosterSizeDialog(
    initialScalePercent: Int,
    adaptiveResolutionEnabled: Boolean,
    resolutionPreset: PosterResolutionPreset,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var draftScale by remember(initialScalePercent) {
        mutableIntStateOf(SchedulePreferences.clampPosterCardScalePercent(initialScalePercent))
    }
    val previewEpochNow = remember { Instant.now().epochSecond }
    val previewEntry = remember(previewEpochNow) {
        AiringScheduleEntry(
            scheduleId = PREVIEW_SCHEDULE_ID,
            airingAt = previewEpochNow + PREVIEW_OFFSET_SECONDS,
            episode = PREVIEW_EPISODE_NUMBER,
            mediaId = PREVIEW_MEDIA_ID,
            titleUserPreferred = "Frieren: Beyond Journey's End",
            titleEnglish = "Frieren: Beyond Journey's End",
            titleRomaji = "Sousou no Frieren",
            coverImageUrl = "",
            totalEpisodes = PREVIEW_TOTAL_EPISODES,
            averageScore = PREVIEW_AVERAGE_SCORE,
            format = "TV",
            isAdult = false,
        )
    }
    val (posterWidthDp, posterHeightDp) = schedulePosterDimensionsDp(draftScale)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(DIALOG_WIDTH_FRACTION),
            shape = RoundedCornerShape(DialogCorner),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = DialogElevation,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(DialogContentPadding),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Schedule poster size",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Surface(
                        shape = RoundedCornerShape(BadgeCorner),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = "$draftScale%",
                            modifier = Modifier.padding(
                                horizontal = BadgeHorizontalPadding,
                                vertical = BadgeVerticalPadding,
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(SmallSpacing))
                Text(
                    text = "Live preview • ${posterWidthDp.value.roundToInt()} × ${posterHeightDp.value.roundToInt()} dp",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(SmallSpacing))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = PreviewContainerBorder,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(PreviewContainerCorner),
                        )
                        .padding(vertical = PreviewContainerVerticalPadding),
                ) {
                    ScheduleAnimeCard(
                        entry = previewEntry,
                        titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH,
                        customDelayMinutes = null,
                        isInLibrary = true,
                        posterOptions = SchedulePosterOptions(
                            adaptiveResolution = adaptiveResolutionEnabled,
                            resolutionPreset = resolutionPreset,
                            cardScalePercent = draftScale,
                        ),
                        notifyState = BellNotifyState.SERIES,
                        onSearchClick = {},
                        onAddToLibraryClick = {},
                        onToggleNotifyOnce = {},
                        onToggleNotifySeries = {},
                        currentTimeEpochSecond = previewEpochNow,
                    )
                }

                Spacer(modifier = Modifier.height(DialogSectionSpacing))

                Slider(
                    value = draftScale.toFloat(),
                    onValueChange = { raw ->
                        val snapped = (raw / PERCENT_ROUND_DIVISOR).roundToInt() * PERCENT_ROUND_DIVISOR
                        draftScale = SchedulePreferences.clampPosterCardScalePercent(snapped)
                    },
                    valueRange = SchedulePreferences.MIN_POSTER_CARD_SCALE_PERCENT.toFloat()..
                        SchedulePreferences.MAX_POSTER_CARD_SCALE_PERCENT.toFloat(),
                    steps = SLIDER_STEPS,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${SchedulePreferences.MIN_POSTER_CARD_SCALE_PERCENT}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${SchedulePreferences.DEFAULT_POSTER_CARD_SCALE_PERCENT}% (Default)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "${SchedulePreferences.MAX_POSTER_CARD_SCALE_PERCENT}% Max",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.height(DialogSectionSpacing))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            draftScale = SchedulePreferences.DEFAULT_POSTER_CARD_SCALE_PERCENT
                        },
                    ) {
                        Text(text = "Reset")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(SmallSpacing)) {
                        TextButton(onClick = onDismiss) {
                            Text(text = "Cancel")
                        }
                        Button(onClick = { onConfirm(draftScale) }) {
                            Text(text = "Apply")
                        }
                    }
                }
            }
        }
    }
}
