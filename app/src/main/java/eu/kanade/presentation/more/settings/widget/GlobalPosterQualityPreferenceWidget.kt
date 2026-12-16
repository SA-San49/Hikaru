package eu.kanade.presentation.more.settings.widget

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.components.ExpressiveSwitch
import eu.kanade.presentation.more.settings.LocalPreferenceHighlighted
import eu.kanade.presentation.more.settings.LocalPreferenceMinHeight
import eu.kanade.tachiyomi.data.coil.RealEsrganNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.library.model.GlobalPosterQualityMode

private const val LEFT_SECTION_WEIGHT = 3f
private const val RIGHT_SECTION_WEIGHT = 1f
private val DividerHeight = 32.dp
private val DividerThickness = 1.dp
private val SubtitleTopSpacing = 2.dp
private val DialogOptionVerticalPadding = 10.dp
private val DialogOptionHorizontalSpacing = 12.dp
private val StatusBadgeSpacing = 8.dp

/**
 * Split 3/4 + 1/4 preference row for Global Poster Quality (Real-ESRGAN NCNN Vulkan GPU):
 * - Left 3/4 opens the AI upscaling mode selector (Auto, 2x, 4x).
 * - Right 1/4 toggles Global Poster Quality ON/OFF independently.
 */
@Composable
fun GlobalPosterQualityPreferenceWidget(
    title: String,
    shortDescription: String,
    enabled: Boolean,
    selectedMode: GlobalPosterQualityMode,
    onEnabledChange: (Boolean) -> Unit,
    onModeChange: (GlobalPosterQualityMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val highlighted = LocalPreferenceHighlighted.current
    val minHeight = LocalPreferenceMinHeight.current
    var showQualityDialog by remember { mutableStateOf(false) }

    val statusSubtitle = if (enabled) {
        "$shortDescription • ${selectedMode.shortLabel}"
    } else {
        "$shortDescription • Off (${selectedMode.shortLabel})"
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
                    onClick = { showQualityDialog = true },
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

    if (showQualityDialog) {
        GlobalPosterQualityPickerDialog(
            title = title,
            selectedMode = selectedMode,
            onDismiss = { showQualityDialog = false },
            onSelect = { chosen ->
                onModeChange(chosen)
                showQualityDialog = false
            },
        )
    }
}

@Composable
private fun GlobalPosterQualityPickerDialog(
    title: String,
    selectedMode: GlobalPosterQualityMode,
    onDismiss: () -> Unit,
    onSelect: (GlobalPosterQualityMode) -> Unit,
) {
    val context = LocalContext.current
    var gpuStatusLabel by remember { mutableStateOf("Checking Vulkan GPU...") }

    LaunchedEffect(context) {
        gpuStatusLabel = withContext(Dispatchers.IO) {
            val ready = RealEsrganNative.initialize(context)
            if (ready) {
                val name = RealEsrganNative.getGpuName().ifBlank { "Vulkan GPU" }
                "Real-ESRGAN GPU: $name"
            } else {
                "Vulkan GPU unavailable — using fast CPU fallback"
            }
        }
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
                Text(
                    text = gpuStatusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(modifier = Modifier.height(StatusBadgeSpacing))
                GlobalPosterQualityMode.entries.forEach { mode ->
                    val isSelected = mode == selectedMode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelect(mode) },
                            )
                            .padding(vertical = DialogOptionVerticalPadding),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DialogOptionHorizontalSpacing),
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = null,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = mode.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
