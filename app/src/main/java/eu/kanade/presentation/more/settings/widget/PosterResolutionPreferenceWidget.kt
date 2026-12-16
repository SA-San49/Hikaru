package eu.kanade.presentation.more.settings.widget

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.components.ExpressiveSwitch
import eu.kanade.presentation.more.settings.LocalPreferenceHighlighted
import eu.kanade.presentation.more.settings.LocalPreferenceMinHeight
import eu.kanade.tachiyomi.data.coil.displayResolutionPx
import tachiyomi.domain.library.model.PosterResolutionPreset

private const val LEFT_SECTION_WEIGHT = 3f
private const val RIGHT_SECTION_WEIGHT = 1f
private val DividerHeight = 32.dp
private val DividerThickness = 1.dp
private val SubtitleTopSpacing = 2.dp
private val DialogOptionVerticalPadding = 10.dp
private val DialogOptionHorizontalSpacing = 12.dp

/**
 * Split 3/4 + 1/4 preference row:
 * - Left 3/4 opens the poster resolution selector (capped strictly at each card's physical pixels).
 * - Right 1/4 toggles poster resolution resampling ON/OFF independently.
 */
@Composable
fun PosterResolutionPreferenceWidget(
    title: String,
    shortDescription: String,
    enabled: Boolean,
    selectedPreset: PosterResolutionPreset,
    onEnabledChange: (Boolean) -> Unit,
    onPresetChange: (PosterResolutionPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val haptic = LocalHapticFeedback.current
    val highlighted = LocalPreferenceHighlighted.current
    val minHeight = LocalPreferenceMinHeight.current
    val (displayWidthPx, displayHeightPx) = remember(context, configuration) {
        context.displayResolutionPx()
    }
    val presetSummary = remember(selectedPreset, displayWidthPx, displayHeightPx) {
        selectedPreset.summaryLabel(displayWidthPx, displayHeightPx)
    }
    var showResolutionDialog by remember { mutableStateOf(false) }

    val statusSubtitle = if (enabled) {
        "$shortDescription • $presetSummary"
    } else {
        "$shortDescription • Off ($presetSummary)"
    }
    val bgModifier = if (highlighted) Modifier.highlightBackground() else Modifier

    Row(
        modifier = modifier
            .then(bgModifier)
            .fillMaxWidth()
            .sizeIn(minHeight = minHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(LEFT_SECTION_WEIGHT)
                .clickable(
                    role = Role.Button,
                    onClick = { showResolutionDialog = true },
                )
                .padding(
                    start = PrefsHorizontalPadding,
                    end = PrefsHorizontalPadding,
                    top = PrefsVerticalPadding,
                    bottom = PrefsVerticalPadding,
                ),
        ) {
            Text(
                text = title,
                overflow = TextOverflow.Ellipsis,
                maxLines = 2,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = TitleFontSize,
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = statusSubtitle,
                modifier = Modifier.padding(top = SubtitleTopSpacing),
                overflow = TextOverflow.Ellipsis,
                maxLines = 2,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        VerticalDivider(
            modifier = Modifier.height(DividerHeight),
            thickness = DividerThickness,
            color = MaterialTheme.colorScheme.outlineVariant,
        )

        Box(
            modifier = Modifier
                .weight(RIGHT_SECTION_WEIGHT)
                .sizeIn(minHeight = minHeight)
                .clickable(
                    role = Role.Switch,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onEnabledChange(!enabled)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            ExpressiveSwitch(
                checked = enabled,
                onCheckedChange = null,
            )
        }
    }

    if (showResolutionDialog) {
        PosterResolutionPickerDialog(
            title = title,
            selectedPreset = selectedPreset,
            displayWidthPx = displayWidthPx,
            displayHeightPx = displayHeightPx,
            onDismiss = { showResolutionDialog = false },
            onSelect = { chosen ->
                onPresetChange(chosen)
                showResolutionDialog = false
            },
        )
    }
}

@Composable
private fun PosterResolutionPickerDialog(
    title: String,
    selectedPreset: PosterResolutionPreset,
    displayWidthPx: Int,
    displayHeightPx: Int,
    onDismiss: () -> Unit,
    onSelect: (PosterResolutionPreset) -> Unit,
) {
    val realResolutionLabel = remember(displayWidthPx, displayHeightPx) {
        PosterResolutionPreset.formatRealResolution(displayWidthPx, displayHeightPx)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = title)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                PosterResolutionPreset.entries.forEach { preset ->
                    val isSelected = preset == selectedPreset
                    val optionLabel = if (preset == PosterResolutionPreset.AUTO) {
                        "${preset.label} ($realResolutionLabel)"
                    } else {
                        preset.label
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelect(preset) },
                            )
                            .padding(vertical = DialogOptionVerticalPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DialogOptionHorizontalSpacing),
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = null,
                        )
                        Text(
                            text = optionLabel,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = "Close")
            }
        },
    )
}
