package com.music.bitchord.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicExternalOn
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Piano
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.karaoke_device_too_slow
import com.music.bitchord.sharedui.resources.karaoke_failed
import com.music.bitchord.sharedui.resources.karaoke_not_on_output
import com.music.bitchord.sharedui.resources.karaoke_preparing
import com.music.bitchord.sharedui.resources.karaoke_start
import com.music.bitchord.sharedui.resources.karaoke_stem_bass
import com.music.bitchord.sharedui.resources.karaoke_stem_drums
import com.music.bitchord.sharedui.resources.karaoke_stem_other
import com.music.bitchord.sharedui.resources.karaoke_stem_vocals
import com.music.bitchord.sharedui.resources.karaoke_stop
import com.music.bitchord.ui.haptics.HapticsSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The lyrics view's buttons, one side at a time. With Karaoke off in Settings it is the
 * layout from before Karaoke: romanization on the left, translation on the right. With it
 * on, the two that change how the words read share the left and the mic has the right.
 */
@Composable
internal fun LyricsToggles(
    translation: LyricsTranslationUi,
    lyrics: List<LyricLine>?,
    karaoke: Boolean,
    left: Boolean,
    enabled: Boolean = true,
    onKaraokeTouch: () -> Unit = {},
    inlineKaraoke: Boolean = false,
) {
    val hasLyrics = enabled && !lyrics.isNullOrEmpty()
    val translate = @Composable {
        TranslationToggleButton(
            state = translation.translationState,
            showingTranslation = translation.showingTranslation,
            enabled = hasLyrics,
            onClick = translation.toggleTranslation,
        )
    }
    when {
        left -> Row(verticalAlignment = Alignment.Top) {
            RomanizationToggleButton(
                state = translation.romanizationState,
                showingRomanization = translation.showingRomanization,
                enabled = hasLyrics,
                onClick = translation.toggleRomanization,
            )
            if (karaoke) {
                Spacer(Modifier.width(8.dp))
                translate()
            }
        }
        karaoke -> KaraokeControl(
            enabled = enabled,
            onTouch = onKaraokeTouch,
            inline = inlineKaraoke,
        )
        else -> translate()
    }
}

/**
 * Karaoke's mic. Tapping it turns Karaoke on and off; while it is on, an iOS Control Center /
 * Apple Music Sing style vertical capsule slider rises above it (4 vertical stem pills when
 * running SCNet stems, or 1 large vocal slider when running Open-Unmix vocals-only fallback).
 *
 * Uses the inline expansion/visibility motion from rtwruv.apk (`Lfy3` / `Ley3` / `Lag2`):
 *  - expansion: spring(0.72, 250) in / spring(0.78, 290) out
 *  - visibility alpha: tween(140) in / tween(240) out
 *  - Rendered inline in portrait (no separate Popup window) so it shares the parent's alpha
 *    and frame clock cleanly without abrupt window unmounts.
 */
@Composable
internal fun KaraokeControl(
    enabled: Boolean = true,
    onTouch: () -> Unit = {},
    inline: Boolean = false,
) {
    val settings = PlayerSettings
    val on by settings.karaokeEnabled.collectAsStateWithLifecycle()
    val vocalsOnly by settings.karaokeVocalsOnly.collectAsStateWithLifecycle()
    val status by settings.karaokeStatus.collectAsStateWithLifecycle()
    val statusNote by settings.karaokeNote.collectAsStateWithLifecycle()
    val unsupported by settings.karaokeUnsupported.collectAsStateWithLifecycle()
    val chrome = LocalPlayerChrome.current
    var explaining by remember { mutableStateOf(false) }
    LaunchedEffect(explaining) {
        if (explaining) {
            delay(EXPLAIN_MS)
            explaining = false
        }
    }

    val preparing = on && status == KaraokeStatus.Preparing
    val discAlpha by animateFloatAsState(
        targetValue = if (on) 0.34f else 0.18f,
        animationSpec = spring(dampingRatio = 1f, stiffness = 405f),
        label = "karaokeDisc",
    )
    val tint = when {
        !enabled || unsupported -> chromeWhite(0.42f)
        on && status != KaraokeStatus.Singing && !preparing -> chromeWhite(0.42f)
        on -> Color.White.copy(alpha = if (chrome) CHROME_FULL_ALPHA else 1f)
        else -> chromeWhite(0.78f)
    }
    val description = when {
        !on -> stringResource(Res.string.karaoke_start)
        preparing -> stringResource(Res.string.karaoke_preparing)
        else -> stringResource(Res.string.karaoke_stop)
    }
    val note = when {
        unsupported -> stringResource(Res.string.karaoke_device_too_slow).takeIf { explaining }
        !on -> null
        !statusNote.isNullOrBlank() -> statusNote
        status == KaraokeStatus.NotOnThisOutput -> stringResource(Res.string.karaoke_not_on_output)
        status == KaraokeStatus.Failed -> stringResource(Res.string.karaoke_failed)
        preparing -> stringResource(Res.string.karaoke_preparing)
        else -> null
    }
    val panelVisible = enabled && (on || note != null)
    val showSlidersNow = enabled && on && !unsupported
    // Snapshot the last visible panel contents so closing Karaoke animates the
    // slider and status note out instead of unmounting them on frame 0 and
    // leaving an empty box to fade.
    val held = remember { HeldPanelState(showSlidersNow, note) }
    if (panelVisible) {
        held.showSliders = showSlidersNow
        held.note = note
    }

    val expansion = remember { Animatable(if (panelVisible) 1f else 0f) }
    val visibility = remember { Animatable(if (panelVisible) 1f else 0f) }
    LaunchedEffect(panelVisible) {
        if (panelVisible) {
            launch {
                visibility.animateTo(1f, animationSpec = tween(durationMillis = MSS_REVEAL_MS))
            }
            launch {
                expansion.animateTo(
                    1f,
                    animationSpec = spring(dampingRatio = 0.72f, stiffness = 250f),
                )
            }
        } else {
            launch {
                visibility.animateTo(0f, animationSpec = tween(durationMillis = MSS_HIDE_MS))
            }
            launch {
                expansion.animateTo(
                    0f,
                    animationSpec = spring(dampingRatio = 0.78f, stiffness = 290f),
                )
            }
        }
    }
    val density = LocalDensity.current
    val slidePx = with(density) { MSS_SLIDE_DP.toPx() }
    val keepPanel = panelVisible || visibility.value > 0.005f || expansion.value > 0.01f
    LaunchedEffect(keepPanel) {
        if (!keepPanel) {
            held.showSliders = false
            held.note = null
        }
    }

    val panelContent: @Composable () -> Unit = {
        Box(
            modifier = Modifier.graphicsLayer {
                val p = expansion.value.coerceAtLeast(0f)
                alpha = visibility.value.coerceIn(0f, 1f)
                scaleX = 0.86f + 0.14f * p
                scaleY = 0.80f + 0.20f * p
                translationY = (1f - p) * slidePx
                // Centered above the 34dp mic disc sitting at the right edge of the 52dp capsule.
                transformOrigin = TransformOrigin(0.67f, 1f)
            },
        ) {
            KaraokeSliderPanel(
                showSliders = if (panelVisible) showSlidersNow else held.showSliders,
                vocalsOnly = true,
                note = if (panelVisible) note else held.note,
                onTouch = onTouch,
            )
        }
    }

    val micButton: @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .size(DISC)
                .clip(CircleShape)
                .additiveChrome(chrome)
                .background(Color.White.copy(alpha = discAlpha))
                .clickable(
                    enabled = enabled,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        onTouch()
                        if (unsupported) explaining = true else settings.setKaraokeEnabled(!on)
                    },
                )
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            if (preparing) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), color = tint, strokeWidth = 1.7.dp)
            } else {
                Icon(Icons.Rounded.MicExternalOn, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
            }
            if (!inline && keepPanel) {
                Popup(
                    popupPositionProvider = remember { AboveAnchor() },
                    properties = PopupProperties(focusable = false, clippingEnabled = false),
                ) {
                    panelContent()
                }
            }
        }
    }

    if (inline) {
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.Bottom,
        ) {
            if (keepPanel) {
                panelContent()
                Spacer(Modifier.height(10.dp))
            }
            micButton()
        }
    } else {
        micButton()
    }
}

@Composable
private fun KaraokeSliderPanel(
    showSliders: Boolean,
    vocalsOnly: Boolean,
    note: String?,
    onTouch: () -> Unit,
) {
    val settings = PlayerSettings
    val saved by settings.karaokeMix.collectAsStateWithLifecycle()
    val chrome = LocalPlayerChrome.current
    val noteShape = RoundedCornerShape(14.dp)
    val multiShape = RoundedCornerShape(24.dp)
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (note != null) {
            Box(
                modifier = Modifier
                    .clip(noteShape)
                    .widthIn(max = 240.dp),
            ) {
                CircleStyleGlassBackground(shape = noteShape, chrome = chrome)
                Text(
                    note,
                    color = Color.White.copy(alpha = if (chrome) CHROME_FULL_ALPHA else 0.92f),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
                Box(Modifier.matchParentSize().then(with(PlayerPlatform.host) { Modifier.liquidGlassHighlight(noteShape) }))
            }
        }
        if (showSliders) {
            if (vocalsOnly) {
                val vocalStem = KaraokeStem.Vocals
                ControlCenterPillSlider(
                    value = saved[vocalStem],
                    onValueChange = {
                        onTouch()
                        settings.setKaraokeLevel(vocalStem, it)
                    },
                    onTouch = onTouch,
                    activeIcon = Icons.Rounded.Mic,
                    mutedIcon = Icons.Rounded.MicOff,
                    contentDescription = stringResource(vocalStem.label),
                    pillWidth = SINGLE_PILL_WIDTH,
                    pillHeight = SINGLE_PILL_HEIGHT,
                    cornerRadius = SINGLE_PILL_CORNER,
                    iconSize = 24.dp,
                    iconBottomPadding = SINGLE_ICON_BOTTOM_PADDING,
                )
            } else {
                Box(modifier = Modifier.clip(multiShape)) {
                    CircleStyleGlassBackground(shape = multiShape, chrome = chrome)
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        for (stem in KaraokeStem.entries) {
                            val label = stringResource(stem.label)
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ControlCenterPillSlider(
                                    value = saved[stem],
                                    onValueChange = {
                                        onTouch()
                                        settings.setKaraokeLevel(stem, it)
                                    },
                                    onTouch = onTouch,
                                    activeIcon = stem.icon,
                                    mutedIcon = if (stem == KaraokeStem.Vocals) Icons.Rounded.MicOff else stem.icon,
                                    contentDescription = label,
                                    pillWidth = MULTI_PILL_WIDTH,
                                    pillHeight = MULTI_PILL_HEIGHT,
                                    cornerRadius = MULTI_PILL_CORNER,
                                    iconSize = 19.dp,
                                    iconBottomPadding = 12.dp,
                                )
                                Text(
                                    text = label,
                                    color = Color.White.copy(alpha = 0.82f),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Box(Modifier.matchParentSize().then(with(PlayerPlatform.host) { Modifier.liquidGlassHighlight(multiShape) }))
                }
            }
        }
    }
}

/**
 * Apple Music Sing vertical vocal capsule using the exact background rendering
 * of the language and karaoke circle buttons (`additiveChrome` + translucent white)
 * plus the app's existing lightweight Liquid Glass highlight rim when enabled.
 */
@Composable
private fun ControlCenterPillSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onTouch: () -> Unit,
    activeIcon: ImageVector,
    mutedIcon: ImageVector,
    contentDescription: String,
    pillWidth: Dp,
    pillHeight: Dp,
    cornerRadius: Dp,
    iconSize: Dp,
    iconBottomPadding: Dp,
) {
    val chrome = LocalPlayerChrome.current
    var level by remember { mutableFloatStateOf(value.coerceIn(0f, 1f)) }
    LaunchedEffect(value) { level = value.coerceIn(0f, 1f) }
    var beforeMute by remember { mutableFloatStateOf(1f) }
    var interacting by remember { mutableStateOf(false) }
    val overscroll = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val viewConfig = LocalViewConfiguration.current
    val density = LocalDensity.current
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnTouch by rememberUpdatedState(onTouch)

    var heightPx by remember { mutableFloatStateOf(with(density) { pillHeight.toPx() }) }
    val iconTapZonePx = with(density) { (iconBottomPadding + iconSize + 18.dp).toPx() }

    val pressScale by animateFloatAsState(
        targetValue = if (interacting) 1.055f else 1f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 200f),
        label = "ccPillPressScale",
    )
    val animatedLevel by animateFloatAsState(
        targetValue = level,
        animationSpec = if (interacting) {
            spring(stiffness = Spring.StiffnessHigh)
        } else {
            spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium)
        },
        label = "ccPillFillLevel",
    )
    val displayLevel = if (interacting) level else animatedLevel
    val muted = displayLevel <= 0.01f
    val shape = RoundedCornerShape(cornerRadius)
    val os = overscroll.value
    val rubberScaleY = 1f + abs(os).coerceIn(0f, 0.25f) * 0.16f
    val rubberScaleX = 1f - abs(os).coerceIn(0f, 0.25f) * 0.05f
    val rubberPivotY = if (os >= 0f) 1f else 0f

    val applyLevel = { next: Float ->
        val clamped = next.coerceIn(0f, 1f)
        if ((clamped == 0f && level > 0f) || (clamped == 1f && level < 1f)) {
            if (HapticsSettings.enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
        level = clamped
        latestOnChange(clamped)
    }

    Box(
        modifier = Modifier
            .size(pillWidth, pillHeight)
            .graphicsLayer {
                scaleX = pressScale * rubberScaleX
                scaleY = pressScale * rubberScaleY
                transformOrigin = TransformOrigin(0.5f, rubberPivotY)
            }
            .clip(shape)
            .onSizeChanged { if (it.height > 0) heightPx = it.height.toFloat() }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    latestOnTouch()
                    interacting = true
                    val startY = down.position.y
                    val startLevel = level
                    var dragged = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val dy = change.position.y - startY
                        if (!dragged && abs(dy) > viewConfig.touchSlop) {
                            dragged = true
                        }
                        if (dragged) {
                            change.consume()
                            val raw = startLevel - (dy / heightPx.coerceAtLeast(1f))
                            val bounded = raw.coerceIn(0f, 1f)
                            applyLevel(bounded)
                            val excess = when {
                                raw > 1f -> ((raw - 1f) * 0.45f).coerceAtMost(0.25f)
                                raw < 0f -> ((raw) * 0.45f).coerceAtLeast(-0.25f)
                                else -> 0f
                            }
                            scope.launch { overscroll.snapTo(excess) }
                        }
                    }
                    if (!dragged) {
                        if (HapticsSettings.enabled) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        if (startY >= heightPx - iconTapZonePx) {
                            if (level <= 0.01f) {
                                applyLevel(beforeMute.takeIf { it > 0.05f } ?: 0.2f)
                            } else {
                                beforeMute = level
                                applyLevel(0f)
                            }
                        } else {
                            val tappedFraction = (1f - startY / heightPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                            if (level > 0.01f) beforeMute = level
                            applyLevel(tappedFraction)
                        }
                    }
                    interacting = false
                    scope.launch {
                        overscroll.animateTo(
                            0f,
                            animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMedium),
                        )
                    }
                }
            }
            .semantics {
                this.contentDescription = contentDescription
                stateDescription = "${(level * 100).roundToInt()}%"
                progressBarRangeInfo = ProgressBarRangeInfo(level, 0f..1f)
                setProgress { applyLevel(it); true }
            },
    ) {
        // Exact same background rendering as the language and karaoke circle buttons.
        CircleStyleGlassBackground(shape = shape, chrome = chrome)

        // Bottom-to-top crisp white fill matching Apple Music Sing's vocal slider.
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(pillHeight * displayLevel)
                .background(Color.White.copy(alpha = 0.94f)),
        )

        // Base icon (light, visible whenever white fill drops below icon height)
        val glyph = if (muted) mutedIcon else activeIcon
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = iconBottomPadding),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Icon(
                imageVector = glyph,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.88f),
                modifier = Modifier.size(iconSize),
            )
        }

        // Dynamic contrast overlay icon (dark ink clipped strictly inside the rising white fill region)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    val fillTop = size.height * (1f - displayLevel)
                    clipRect(left = 0f, top = fillTop, right = size.width, bottom = size.height) {
                        this@drawWithContent.drawContent()
                    }
                }
                .padding(bottom = iconBottomPadding),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Icon(
                imageVector = glyph,
                contentDescription = null,
                tint = Color(0xFF141416).copy(alpha = 0.92f),
                modifier = Modifier.size(iconSize),
            )
        }

        // App's existing Liquid Glass rim (Highlight.Default when enabled; no-op otherwise).
        val rim = with(PlayerPlatform.host) { Modifier.liquidGlassHighlight(shape) }
        Box(Modifier.matchParentSize().then(rim))
    }
}

private class HeldPanelState(
    var showSliders: Boolean,
    var note: String?,
)

/** Matches [RomanizationToggleButton], [TranslationToggleButton] and the karaoke mic disc. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.CircleStyleGlassBackground(
    shape: CornerBasedShape,
    chrome: Boolean,
) {
    Box(
        Modifier
            .matchParentSize()
            .clip(shape)
            .additiveChrome(chrome)
            .background(Color.White.copy(alpha = CIRCLE_BG_ALPHA)),
    )
}

private const val CIRCLE_BG_ALPHA = 0.18f

private val KaraokeStem.label: StringResource
    get() = when (this) {
        KaraokeStem.Vocals -> Res.string.karaoke_stem_vocals
        KaraokeStem.Drums -> Res.string.karaoke_stem_drums
        KaraokeStem.Bass -> Res.string.karaoke_stem_bass
        KaraokeStem.Other -> Res.string.karaoke_stem_other
    }

private val KaraokeStem.icon: ImageVector
    get() = when (this) {
        KaraokeStem.Vocals -> Icons.Rounded.Mic
        KaraokeStem.Drums -> DrumIcon
        KaraokeStem.Bass -> BassIcon
        KaraokeStem.Other -> Icons.Rounded.Piano
    }

/** A snare drum with two sticks over it, drawn in line: Material has no drum. */
private val DrumIcon: ImageVector by lazy {
    lineIcon("KaraokeDrum") {
        moveTo(6f, 3f); lineTo(10.5f, 8.2f)
        moveTo(18f, 3f); lineTo(13.5f, 8.2f)
        moveTo(4f, 11f)
        arcTo(8f, 2.8f, 0f, isMoreThanHalf = true, isPositiveArc = true, 20f, 11f)
        arcTo(8f, 2.8f, 0f, isMoreThanHalf = true, isPositiveArc = true, 4f, 11f)
        moveTo(4f, 11f); lineTo(4f, 17f)
        arcTo(8f, 2.8f, 0f, isMoreThanHalf = false, isPositiveArc = false, 20f, 17f)
        lineTo(20f, 11f)
    }
}

/**
 * An electric bass: a small double-bump body with its two pickups cut out, a long neck and
 * a headstock with all four pegs on one side.
 */
private val BassIcon: ImageVector by lazy {
    ImageVector.Builder("KaraokeBass", 24.dp, 24.dp, 24f, 24f)
        .path(fill = SolidColor(Color.White), pathFillType = PathFillType.EvenOdd) {
            moveTo(11.29f, 16.69f)
            arcTo(4.1f, 4.1f, 0f, isMoreThanHalf = true, isPositiveArc = true, 7.51f, 12.91f)
            arcTo(2.8f, 2.8f, 0f, isMoreThanHalf = true, isPositiveArc = true, 11.29f, 16.69f)
            close()
            moveTo(6.48f, 14.89f); lineTo(9.31f, 17.72f); lineTo(9.90f, 17.13f); lineTo(7.07f, 14.30f); close()
            moveTo(4.85f, 16.24f); lineTo(7.96f, 19.35f); lineTo(8.56f, 18.75f); lineTo(5.45f, 15.64f); close()
        }
        .path(stroke = SolidColor(Color.White), strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round) {
            moveTo(10f, 14.2f); lineTo(19f, 5.2f)
        }
        .path(stroke = SolidColor(Color.White), strokeLineWidth = 2.4f, strokeLineCap = StrokeCap.Round) {
            moveTo(18.9f, 5.3f); lineTo(21.3f, 2.9f)
        }
        .path(fill = SolidColor(Color.White)) {
            circle(20.24f, 6.44f, 0.5f)
            circle(20.86f, 5.82f, 0.5f)
            circle(21.48f, 5.2f, 0.5f)
            circle(22.1f, 4.58f, 0.5f)
        }
        .build()
}

private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
    moveTo(cx - r, cy)
    arcTo(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, cx + r, cy)
    arcTo(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, cx - r, cy)
    close()
}

private fun lineIcon(name: String, draw: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
        stroke = SolidColor(Color.White),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = draw,
    ).build()

/** Right-aligned with the mic and standing on it; below it where there is no room above. */
private class AboveAnchor : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val gap = (anchorBounds.height * 0.35f).roundToInt()
        val x = (anchorBounds.right - popupContentSize.width)
            .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val above = anchorBounds.top - gap - popupContentSize.height
        return IntOffset(x, if (above >= 0) above else anchorBounds.bottom + gap)
    }
}

private val DISC = 34.dp
private val SINGLE_PILL_WIDTH = 52.dp
private val SINGLE_PILL_HEIGHT = 172.dp
private val SINGLE_PILL_CORNER = 26.dp
// Centers the 24dp mic concentric with the 26dp bottom capsule radius: 26 - 12 = 14dp.
private val SINGLE_ICON_BOTTOM_PADDING = 14.dp
private val MULTI_PILL_WIDTH = 46.dp
private val MULTI_PILL_HEIGHT = 146.dp
private val MULTI_PILL_CORNER = 18.dp
private const val EXPLAIN_MS = 4_000L
private const val MSS_REVEAL_MS = 140
private const val MSS_HIDE_MS = 240
private val MSS_SLIDE_DP = 18.dp
