package mihon.feature.miniagent

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import eu.kanade.domain.ai.AiPreferences
import tachiyomi.presentation.core.util.collectAsState
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure Jetpack Compose 2D character orb wearing sleek headphones.
 * Animates distinct facial expressions and LED glows for every state.
 */
@Composable
fun MiniAgentHeadphoneOrb(
    state: MiniAgentOrbState,
    accentColor: Color,
    modifier: Modifier = Modifier,
    sizeDp: Float = 64f,
    showMicBoom: Boolean = false,
) {
    val isSleepy = state == MiniAgentOrbState.SLEEPY
    val pulseDuration = when (state) {
        MiniAgentOrbState.LISTENING -> 650
        MiniAgentOrbState.SPEAKING -> 420
        MiniAgentOrbState.THINKING -> 950
        MiniAgentOrbState.PLAYFUL -> 1100
        MiniAgentOrbState.SLEEPY -> 3200
        MiniAgentOrbState.ERROR -> 1400
        else -> 2200
    }
    val transition = rememberInfiniteTransition(label = "miniOrb")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = pulseDuration, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    val breath by transition.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isSleepy) 2800 else 1600,
                easing = FastOutSlowInEasing,
            ),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breath",
    )

    val stateColor = when (state) {
        MiniAgentOrbState.LISTENING -> Color(0xFF38BDF8)
        MiniAgentOrbState.THINKING -> Color(0xFFA78BFA)
        MiniAgentOrbState.SPEAKING -> accentColor
        MiniAgentOrbState.PLAYFUL -> Color(0xFFFB7185)
        MiniAgentOrbState.EMPATHETIC -> Color(0xFF60A5FA)
        MiniAgentOrbState.SLEEPY -> Color(0xFF64748B)
        MiniAgentOrbState.ERROR -> Color(0xFFF87171)
        MiniAgentOrbState.IDLE -> accentColor
    }

    Canvas(modifier = modifier.size(sizeDp.dp)) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val bobY = breath * h * (if (isSleepy) 0.015f else 0.025f)
        val cy = h * 0.54f + bobY
        val r = w * 0.33f
        val wave = sin(phase * 2f * PI).toFloat()

        // Ambient glow halo
        val glowScale = when (state) {
            MiniAgentOrbState.LISTENING -> 1.48f + 0.14f * ((wave + 1f) * 0.5f)
            MiniAgentOrbState.SPEAKING -> 1.42f + 0.18f * ((wave + 1f) * 0.5f)
            MiniAgentOrbState.THINKING -> 1.38f + 0.08f * ((wave + 1f) * 0.5f)
            else -> 1.32f
        }
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(stateColor.copy(alpha = if (isSleepy) 0.2f else 0.42f), Color.Transparent),
                center = Offset(cx, cy),
                radius = r * glowScale,
            ),
            radius = r * glowScale,
            center = Offset(cx, cy),
        )

        // Listening sonar rings
        if (state == MiniAgentOrbState.LISTENING) {
            val ringAlpha = (1f - phase).coerceIn(0f, 1f) * 0.55f
            drawCircle(
                color = stateColor.copy(alpha = ringAlpha),
                radius = r * (1.08f + phase * 0.42f),
                center = Offset(cx, cy),
                style = Stroke(width = w * 0.028f),
            )
        }

        // Orbiting dots while thinking
        if (state == MiniAgentOrbState.THINKING) {
            for (i in 0..2) {
                val angle = (phase * 2f * PI) + (i * 2f * PI / 3f)
                val ox = cx + kotlin.math.cos(angle).toFloat() * (r * 1.24f)
                val oy = cy + kotlin.math.sin(angle).toFloat() * (r * 0.56f)
                drawCircle(
                    color = stateColor.copy(alpha = 0.85f),
                    radius = w * 0.032f,
                    center = Offset(ox, oy),
                )
            }
        }

        val headTilt = when (state) {
            MiniAgentOrbState.PLAYFUL -> -6f + wave * 2.5f
            MiniAgentOrbState.ERROR -> 5f
            MiniAgentOrbState.LISTENING -> wave * 2f
            else -> 0f
        }

        rotate(degrees = headTilt, pivot = Offset(cx, cy)) {
            // 2D Headphone arch band
            val bandRectTop = cy - r * 1.28f
            val bandStroke = w * 0.068f
            drawArc(
                color = Color(0xFF1E2430),
                startAngle = 192f,
                sweepAngle = 156f,
                useCenter = false,
                topLeft = Offset(cx - r * 1.07f, bandRectTop),
                size = Size(r * 2.14f, r * 2.02f),
                style = Stroke(width = bandStroke, cap = StrokeCap.Round),
            )
            drawArc(
                color = stateColor.copy(alpha = 0.72f),
                startAngle = 212f,
                sweepAngle = 116f,
                useCenter = false,
                topLeft = Offset(cx - r * 1.07f, bandRectTop),
                size = Size(r * 2.14f, r * 2.02f),
                style = Stroke(width = bandStroke * 0.34f, cap = StrokeCap.Round),
            )

            // Orb dark glossy body
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF2B3447), Color(0xFF111621), Color(0xFF0A0D14)),
                    center = Offset(cx - r * 0.28f, cy - r * 0.32f),
                    radius = r * 1.45f,
                ),
                radius = r,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = stateColor.copy(alpha = if (isSleepy) 0.35f else 0.75f),
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = w * 0.025f),
            )

            // Subtle glass highlight
            drawOval(
                color = Color.White.copy(alpha = 0.14f),
                topLeft = Offset(cx - r * 0.52f, cy - r * 0.74f),
                size = Size(r * 0.65f, r * 0.24f),
            )

            // Left & right headphone earcups
            val cupW = r * 0.34f
            val cupH = r * 0.78f
            val cupY = cy - cupH * 0.45f
            val leftCupX = cx - r - cupW * 0.36f
            val rightCupX = cx + r - cupW * 0.64f
            val ledHeight = when (state) {
                MiniAgentOrbState.SPEAKING -> cupH * (0.35f + 0.32f * ((wave + 1f) * 0.5f))
                MiniAgentOrbState.LISTENING -> cupH * (0.45f + 0.24f * ((wave + 1f) * 0.5f))
                else -> cupH * 0.48f
            }

            listOf(leftCupX, rightCupX).forEach { cupX ->
                drawRoundRect(
                    color = Color(0xFF1A202C),
                    topLeft = Offset(cupX, cupY),
                    size = Size(cupW, cupH),
                    cornerRadius = CornerRadius(cupW * 0.55f, cupW * 0.55f),
                )
                drawRoundRect(
                    color = stateColor.copy(alpha = 0.9f),
                    topLeft = Offset(cupX + cupW * 0.34f, cy - ledHeight * 0.45f),
                    size = Size(cupW * 0.32f, ledHeight),
                    cornerRadius = CornerRadius(cupW * 0.2f, cupW * 0.2f),
                )
            }

            // Mic boom in voice mode
            if (showMicBoom || state == MiniAgentOrbState.LISTENING || state == MiniAgentOrbState.SPEAKING) {
                val boomPath = Path().apply {
                    moveTo(leftCupX + cupW * 0.45f, cupY + cupH * 0.8f)
                    quadraticTo(cx - r * 0.7f, cy + r * 0.82f, cx - r * 0.28f, cy + r * 0.58f)
                }
                drawPath(
                    path = boomPath,
                    color = Color(0xFF283244),
                    style = Stroke(width = w * 0.032f, cap = StrokeCap.Round),
                )
                drawCircle(
                    color = if (state == MiniAgentOrbState.LISTENING) Color(0xFF38BDF8) else stateColor,
                    radius = w * 0.03f,
                    center = Offset(cx - r * 0.27f, cy + r * 0.58f),
                )
            }

            // Distinct facial expressions per state
            val eyeColor = Color(0xFFF8FAFC)
            val eyeOffsetX = r * 0.34f
            val baseEyeY = cy - r * 0.06f
            val lookX = if (state == MiniAgentOrbState.THINKING) r * 0.14f else 0f
            val lookY = if (state == MiniAgentOrbState.THINKING) -r * 0.1f else 0f
            val blink = state == MiniAgentOrbState.IDLE && phase > 0.92f

            when {
                isSleepy -> {
                    // Closed cozy arcs
                    listOf(cx - eyeOffsetX, cx + eyeOffsetX).forEach { ex ->
                        drawArc(
                            color = eyeColor.copy(alpha = 0.78f),
                            startAngle = 20f,
                            sweepAngle = 140f,
                            useCenter = false,
                            topLeft = Offset(ex - r * 0.16f, baseEyeY - r * 0.04f),
                            size = Size(r * 0.32f, r * 0.18f),
                            style = Stroke(width = w * 0.036f, cap = StrokeCap.Round),
                        )
                    }
                    // Tiny sleepy mouth
                    drawCircle(
                        color = eyeColor.copy(alpha = 0.65f),
                        radius = r * 0.05f,
                        center = Offset(cx, cy + r * 0.32f),
                    )
                }

                state == MiniAgentOrbState.PLAYFUL -> {
                    // Left eye bright circle + right eye cheeky wink
                    drawCircle(
                        color = eyeColor,
                        radius = r * 0.115f,
                        center = Offset(cx - eyeOffsetX, baseEyeY),
                    )
                    drawCircle(
                        color = stateColor,
                        radius = r * 0.042f,
                        center = Offset(cx - eyeOffsetX + r * 0.03f, baseEyeY - r * 0.03f),
                    )
                    drawArc(
                        color = eyeColor,
                        startAngle = 195f,
                        sweepAngle = 150f,
                        useCenter = false,
                        topLeft = Offset(cx + eyeOffsetX - r * 0.14f, baseEyeY - r * 0.09f),
                        size = Size(r * 0.28f, r * 0.22f),
                        style = Stroke(width = w * 0.042f, cap = StrokeCap.Round),
                    )
                    // Playful smirk
                    val smirk = Path().apply {
                        moveTo(cx - r * 0.2f, cy + r * 0.32f)
                        quadraticTo(cx + r * 0.05f, cy + r * 0.44f, cx + r * 0.28f, cy + r * 0.22f)
                    }
                    drawPath(smirk, color = eyeColor, style = Stroke(width = w * 0.038f, cap = StrokeCap.Round))
                }

                state == MiniAgentOrbState.SPEAKING -> {
                    // Happy curved eyes + animated talking mouth
                    listOf(cx - eyeOffsetX, cx + eyeOffsetX).forEach { ex ->
                        drawArc(
                            color = eyeColor,
                            startAngle = 190f,
                            sweepAngle = 160f,
                            useCenter = false,
                            topLeft = Offset(ex - r * 0.13f, baseEyeY - r * 0.1f),
                            size = Size(r * 0.26f, r * 0.24f),
                            style = Stroke(width = w * 0.04f, cap = StrokeCap.Round),
                        )
                    }
                    val mouthH = r * (0.12f + 0.18f * ((wave + 1f) * 0.5f))
                    drawRoundRect(
                        color = stateColor.copy(alpha = 0.95f),
                        topLeft = Offset(cx - r * 0.16f, cy + r * 0.26f - mouthH * 0.3f),
                        size = Size(r * 0.32f, mouthH),
                        cornerRadius = CornerRadius(r * 0.12f, r * 0.12f),
                    )
                }

                state == MiniAgentOrbState.EMPATHETIC -> {
                    // Gentle soft eyes + reassuring small smile + soft brows
                    listOf(-1f, 1f).forEach { side ->
                        val ex = cx + side * eyeOffsetX
                        drawCircle(
                            color = eyeColor,
                            radius = r * 0.1f,
                            center = Offset(ex, baseEyeY + r * 0.03f),
                        )
                        drawLine(
                            color = stateColor,
                            start = Offset(ex - side * r * 0.12f, baseEyeY - r * 0.2f),
                            end = Offset(ex + side * r * 0.1f, baseEyeY - r * 0.13f),
                            strokeWidth = w * 0.032f,
                            cap = StrokeCap.Round,
                        )
                    }
                    drawArc(
                        color = eyeColor.copy(alpha = 0.9f),
                        startAngle = 20f,
                        sweepAngle = 140f,
                        useCenter = false,
                        topLeft = Offset(cx - r * 0.18f, cy + r * 0.2f),
                        size = Size(r * 0.36f, r * 0.2f),
                        style = Stroke(width = w * 0.034f, cap = StrokeCap.Round),
                    )
                }

                state == MiniAgentOrbState.ERROR -> {
                    // Confused slant brows + flat wavering mouth
                    listOf(-1f, 1f).forEach { side ->
                        val ex = cx + side * eyeOffsetX
                        drawCircle(
                            color = eyeColor,
                            radius = r * 0.095f,
                            center = Offset(ex, baseEyeY + r * 0.02f),
                        )
                        drawLine(
                            color = stateColor,
                            start = Offset(ex - side * r * 0.12f, baseEyeY - r * 0.14f),
                            end = Offset(ex + side * r * 0.12f, baseEyeY - r * 0.24f),
                            strokeWidth = w * 0.034f,
                            cap = StrokeCap.Round,
                        )
                    }
                    drawLine(
                        color = eyeColor,
                        start = Offset(cx - r * 0.18f, cy + r * 0.34f),
                        end = Offset(cx + r * 0.18f, cy + r * 0.28f),
                        strokeWidth = w * 0.036f,
                        cap = StrokeCap.Round,
                    )
                }

                else -> {
                    // IDLE, LISTENING, THINKING
                    val eyeR = when (state) {
                        MiniAgentOrbState.LISTENING -> r * 0.135f
                        else -> r * 0.115f
                    }
                    listOf(cx - eyeOffsetX + lookX, cx + eyeOffsetX + lookX).forEach { ex ->
                        if (blink) {
                            drawLine(
                                color = eyeColor,
                                start = Offset(ex - eyeR, baseEyeY),
                                end = Offset(ex + eyeR, baseEyeY),
                                strokeWidth = w * 0.038f,
                                cap = StrokeCap.Round,
                            )
                        } else {
                            drawCircle(
                                color = eyeColor,
                                radius = eyeR,
                                center = Offset(ex, baseEyeY + lookY),
                            )
                            drawCircle(
                                color = stateColor.copy(alpha = 0.7f),
                                radius = eyeR * 0.34f,
                                center = Offset(ex + eyeR * 0.25f, baseEyeY + lookY - eyeR * 0.25f),
                            )
                        }
                    }
                    if (state == MiniAgentOrbState.LISTENING) {
                        drawCircle(
                            color = stateColor,
                            radius = r * (0.09f + 0.04f * ((wave + 1f) * 0.5f)),
                            center = Offset(cx, cy + r * 0.31f),
                        )
                    } else if (state == MiniAgentOrbState.THINKING) {
                        drawLine(
                            color = eyeColor.copy(alpha = 0.85f),
                            start = Offset(cx - r * 0.12f, cy + r * 0.33f),
                            end = Offset(cx + r * 0.16f, cy + r * 0.31f),
                            strokeWidth = w * 0.032f,
                            cap = StrokeCap.Round,
                        )
                    } else {
                        drawArc(
                            color = eyeColor.copy(alpha = 0.9f),
                            startAngle = 20f,
                            sweepAngle = 140f,
                            useCenter = false,
                            topLeft = Offset(cx - r * 0.2f, cy + r * 0.16f),
                            size = Size(r * 0.4f, r * 0.24f),
                            style = Stroke(width = w * 0.036f, cap = StrokeCap.Round),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-screen overlay hosting the draggable edge-snapping headphone orb,
 * long-press quick bar, and compact floating Text / Voice panel.
 */
@Composable
fun MiniAgentOrbOverlay(
    controller: MiniAgentController,
    aiPreferences: AiPreferences,
    modifier: Modifier = Modifier,
) {
    val enabled by aiPreferences.enableMiniAgent().collectAsState()
    val isHidden by controller.isHiddenTemporarily.collectAsState()
    if (!enabled || isHidden) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val accent = MaterialTheme.colorScheme.primary

    val orbSizeKey by aiPreferences.miniAgentOrbSize().collectAsState()
    val orbSize = remember(orbSizeKey) { MiniAgentOrbSize.fromKey(orbSizeKey) }
    val snapRight by aiPreferences.miniAgentOrbSideRight().collectAsState()
    val yFraction by aiPreferences.miniAgentOrbYFraction().collectAsState()

    val orbState by controller.orbState.collectAsState()
    val mood by controller.mood.collectAsState()
    val mode by controller.mode.collectAsState()
    val isPanelOpen by controller.isPanelOpen.collectAsState()
    val messages by controller.messages.collectAsState()
    val isThinking by controller.isThinking.collectAsState()
    val isListening by controller.voiceController.isListening.collectAsState()
    val isSpeaking by controller.voiceController.isSpeaking.collectAsState()
    val partialTranscript by controller.voiceController.partialText.collectAsState()
    val pendingAction by controller.pendingAction.collectAsState()
    val statusHint by controller.statusHint.collectAsState()
    val memories by controller.memoryStore.memories.collectAsState()

    var showQuickActions by remember { mutableStateOf(false) }
    var showMemoriesView by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            controller.startVoiceCapture()
        } else {
            controller.setMode(MiniAgentMode.TEXT)
        }
    }

    val requestVoiceCapture: () -> Unit = {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            controller.startVoiceCapture()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val orbPx = with(density) { orbSize.dpSize.dp.toPx() }
        val edgeMarginPx = with(density) { 10.dp.toPx() }
        val topSafePx = with(density) { 64.dp.toPx() }
        val bottomSafePx = with(density) { 96.dp.toPx() }

        val restingX = if (snapRight) (containerW - orbPx - edgeMarginPx) else edgeMarginPx
        val restingY = (topSafePx + (containerH - topSafePx - bottomSafePx - orbPx) * yFraction.coerceIn(0f, 1f))
            .coerceIn(topSafePx, (containerH - bottomSafePx - orbPx).coerceAtLeast(topSafePx))

        val animatedX by animateDpAsState(
            targetValue = with(density) { (if (isDragging) dragOffsetX else restingX).toDp() },
            animationSpec = if (isDragging) tween(0) else spring(dampingRatio = 0.78f, stiffness = 360f),
            label = "orbX",
        )
        val animatedY by animateDpAsState(
            targetValue = with(density) { (if (isDragging) dragOffsetY else restingY).toDp() },
            animationSpec = if (isDragging) tween(0) else spring(dampingRatio = 0.78f, stiffness = 360f),
            label = "orbY",
        )

        // Expanded floating companion panel
        AnimatedVisibility(
            visible = isPanelOpen,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.92f, animationSpec = tween(200)),
            exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.94f, animationSpec = tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 14.dp, vertical = 88.dp),
        ) {
            MiniAgentPanel(
                accent = accent,
                orbState = orbState,
                mood = mood,
                mode = mode,
                messages = messages,
                memories = memories,
                isThinking = isThinking,
                isListening = isListening,
                isSpeaking = isSpeaking,
                partialTranscript = partialTranscript,
                pendingAction = pendingAction,
                statusHint = statusHint,
                showMemoriesView = showMemoriesView,
                onToggleMemories = { showMemoriesView = !showMemoriesView },
                onDeleteMemory = { controller.memoryStore.forgetById(it) },
                onClearAllMemories = { controller.memoryStore.clearAll() },
                onSwitchMode = { newMode ->
                    controller.setMode(newMode)
                    if (newMode == MiniAgentMode.VOICE && !isListening) {
                        requestVoiceCapture()
                    }
                },
                onSend = { controller.sendMessage(it) },
                onStartVoice = requestVoiceCapture,
                onStop = { controller.stopAll() },
                onConfirmAction = { controller.confirmPendingAction() },
                onCancelAction = { controller.cancelPendingAction() },
                onClearChat = { controller.clearConversation() },
                onClose = {
                    showMemoriesView = false
                    controller.closePanel()
                },
            )
        }

        // Long-press quick actions chip strip
        AnimatedVisibility(
            visible = showQuickActions && !isPanelOpen,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(100)),
            modifier = Modifier.offset {
                val stripY = (restingY - with(density) { 46.dp.toPx() }).coerceAtLeast(topSafePx)
                val stripX = if (snapRight) (containerW - with(density) { 210.dp.toPx() }).coerceAtLeast(10f) else edgeMarginPx
                IntOffset(stripX.roundToInt(), stripY.roundToInt())
            },
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                shadowElevation = 8.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    IconButton(
                        onClick = {
                            showQuickActions = false
                            controller.setMode(if (mode == MiniAgentMode.VOICE) MiniAgentMode.TEXT else MiniAgentMode.VOICE)
                            controller.togglePanel()
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = if (mode == MiniAgentMode.VOICE) Icons.Outlined.Keyboard else Icons.Outlined.Mic,
                            contentDescription = "Switch mode",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            showQuickActions = false
                            controller.stopAll()
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = "Stop", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = {
                            showQuickActions = false
                            controller.hideTemporarily()
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(Icons.Outlined.VisibilityOff, contentDescription = "Hide until restart", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { showQuickActions = false },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Close quick bar", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // Floating draggable 2D headphone orb
        Box(
            modifier = Modifier
                .offset(x = animatedX, y = animatedY)
                .size(orbSize.dpSize.dp)
                .pointerInput(containerW, containerH, orbPx) {
                    detectTapGestures(
                        onTap = {
                            showQuickActions = false
                            controller.togglePanel()
                        },
                        onLongPress = {
                            showQuickActions = !showQuickActions
                        },
                    )
                }
                .pointerInput(containerW, containerH, orbPx, snapRight, yFraction) {
                    detectDragGestures(
                        onDragStart = {
                            showQuickActions = false
                            isDragging = true
                            dragOffsetX = restingX
                            dragOffsetY = restingY
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragOffsetX = (dragOffsetX + dragAmount.x)
                                .coerceIn(0f, (containerW - orbPx).coerceAtLeast(0f))
                            dragOffsetY = (dragOffsetY + dragAmount.y)
                                .coerceIn(topSafePx, (containerH - bottomSafePx - orbPx).coerceAtLeast(topSafePx))
                        },
                        onDragEnd = {
                            val center = dragOffsetX + orbPx / 2f
                            val newRight = center >= containerW / 2f
                            val range = (containerH - topSafePx - bottomSafePx - orbPx).coerceAtLeast(1f)
                            val newFraction = ((dragOffsetY - topSafePx) / range).coerceIn(0f, 1f)
                            aiPreferences.miniAgentOrbSideRight().set(newRight)
                            aiPreferences.miniAgentOrbYFraction().set(newFraction)
                            isDragging = false
                        },
                        onDragCancel = { isDragging = false },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            MiniAgentHeadphoneOrb(
                state = orbState,
                accentColor = accent,
                sizeDp = orbSize.dpSize,
                showMicBoom = mode == MiniAgentMode.VOICE,
            )
        }
    }
}

@Composable
private fun MiniAgentPanel(
    accent: Color,
    orbState: MiniAgentOrbState,
    mood: MiniAgentMood,
    mode: MiniAgentMode,
    messages: List<MiniAgentMessage>,
    memories: List<MiniAgentMemoryItem>,
    isThinking: Boolean,
    isListening: Boolean,
    isSpeaking: Boolean,
    partialTranscript: String,
    pendingAction: MiniAgentPendingAction?,
    statusHint: String?,
    showMemoriesView: Boolean,
    onToggleMemories: () -> Unit,
    onDeleteMemory: (String) -> Unit,
    onClearAllMemories: () -> Unit,
    onSwitchMode: (MiniAgentMode) -> Unit,
    onSend: (String) -> Unit,
    onStartVoice: () -> Unit,
    onStop: () -> Unit,
    onConfirmAction: () -> Unit,
    onCancelAction: () -> Unit,
    onClearChat: () -> Unit,
    onClose: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 8.dp,
        shadowElevation = 14.dp,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 420.dp)
            .heightIn(min = 260.dp, max = 460.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiniAgentHeadphoneOrb(
                    state = orbState,
                    accentColor = accent,
                    sizeDp = 38f,
                    showMicBoom = mode == MiniAgentMode.VOICE,
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Hikaru",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${mood.label} · ${if (isListening) "Listening" else if (isSpeaking) "Speaking" else if (isThinking) "Thinking" else mode.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onToggleMemories, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.Psychology,
                        contentDescription = "Saved memories",
                        tint = if (showMemoriesView) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(19.dp),
                    )
                }
                IconButton(
                    onClick = { onSwitchMode(if (mode == MiniAgentMode.VOICE) MiniAgentMode.TEXT else MiniAgentMode.VOICE) },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = if (mode == MiniAgentMode.VOICE) Icons.Outlined.Keyboard else Icons.Outlined.Mic,
                        contentDescription = "Switch Text/Voice",
                        tint = accent,
                        modifier = Modifier.size(19.dp),
                    )
                }
                IconButton(onClick = onClearChat, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Reset chat", modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", modifier = Modifier.size(18.dp))
                }
            }

            Spacer(Modifier.height(8.dp))

            when {
                showMemoriesView -> {
                    MemoryInspector(
                        memories = memories,
                        onDelete = onDeleteMemory,
                        onClearAll = onClearAllMemories,
                        modifier = Modifier.weight(1f),
                    )
                }

                mode == MiniAgentMode.VOICE -> {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        MiniAgentHeadphoneOrb(
                            state = orbState,
                            accentColor = accent,
                            sizeDp = 112f,
                            showMicBoom = true,
                            modifier = Modifier.clickable {
                                if (isListening || isSpeaking || isThinking) onStop() else onStartVoice()
                            },
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = when {
                                partialTranscript.isNotBlank() -> partialTranscript
                                isListening -> "Listening… tap orb to stop"
                                isThinking -> "Give me a sec…"
                                isSpeaking -> "Speaking… tap orb to interrupt"
                                else -> messages.lastOrNull { !it.isUser }?.text
                                    ?: "Tap the orb and talk to me."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                        if (statusHint != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = statusHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { if (isListening || isSpeaking) onStop() else onStartVoice() }) {
                                Icon(
                                    imageVector = if (isListening || isSpeaking) Icons.Outlined.Stop else Icons.Outlined.Mic,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (isListening) "Stop" else if (isSpeaking) "Interrupt" else "Speak")
                            }
                            OutlinedButton(onClick = { onSwitchMode(MiniAgentMode.TEXT) }) {
                                Text("Type instead")
                            }
                        }
                    }
                }

                else -> {
                    // Starter chips when conversation is empty
                    if (messages.isEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                "Unfinished anime" to "Find anime in my library I haven't finished yet.",
                                "What's airing?" to "What's airing soon from my schedule?",
                                "Quiz me" to "Give me a fun medium anime quiz question without spoilers.",
                                "Vibe check" to "Hey, how are we doing today?",
                            ).forEach { (label, prompt) ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = accent.copy(alpha = 0.14f),
                                    modifier = Modifier.clickable { onSend(prompt) },
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = accent,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (messages.isEmpty()) {
                            item {
                                Text(
                                    text = "Ask about your library, schedule, anime lore, or just hang out. Everything stays private on your device except your AI provider calls.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                                )
                            }
                        }
                        items(messages, key = { it.id }) { msg ->
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = if (msg.isUser) Alignment.End else Alignment.Start,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = when {
                                        msg.isError -> MaterialTheme.colorScheme.errorContainer
                                        msg.isUser -> accent.copy(alpha = 0.22f)
                                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    modifier = Modifier.widthIn(max = 310.dp),
                                ) {
                                    Column(modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp)) {
                                        Text(
                                            text = msg.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (msg.isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                                        )
                                        if (msg.toolBadges.isNotEmpty()) {
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                text = msg.toolBadges.joinToString(" · "),
                                                fontSize = 10.sp,
                                                color = accent,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (isThinking) {
                            item {
                                Text(
                                    text = "Thinking…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Explicit confirmation gate for settings / deletion tools
            if (pendingAction != null) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(pendingAction.title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(pendingAction.summary, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onConfirmAction) { Text("Confirm") }
                            TextButton(onClick = onCancelAction) { Text("Cancel") }
                        }
                    }
                }
            }

            // Text composer
            if (mode == MiniAgentMode.TEXT && !showMemoriesView) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text("Ask Hikaru…", style = MaterialTheme.typography.bodySmall) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(18.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (draft.isNotBlank()) {
                                    onSend(draft)
                                    draft = ""
                                }
                            },
                        ),
                    )
                    IconButton(
                        onClick = {
                            if (isThinking) {
                                onStop()
                            } else if (draft.isNotBlank()) {
                                onSend(draft)
                                draft = ""
                            } else {
                                onStartVoice()
                            }
                        },
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(accent),
                    ) {
                        Icon(
                            imageVector = when {
                                isThinking -> Icons.Outlined.Stop
                                draft.isNotBlank() -> Icons.AutoMirrored.Rounded.Send
                                else -> Icons.Outlined.Mic
                            },
                            contentDescription = "Send or speak",
                            tint = Color.White,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryInspector(
    memories: List<MiniAgentMemoryItem>,
    onDelete: (String) -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Local Memory (${memories.size})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (memories.isNotEmpty()) {
                TextButton(onClick = onClearAll) {
                    Text("Clear all")
                }
            }
        }
        if (memories.isEmpty()) {
            Text(
                text = "Nothing saved yet. Tell Hikaru something to remember, like your favorite genre.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(memories, key = { it.id }) { item ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.key, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                Text(item.value, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { onDelete(item.id) }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Forget", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
