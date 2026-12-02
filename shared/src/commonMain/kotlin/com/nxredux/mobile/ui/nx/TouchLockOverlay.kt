package com.nxredux.mobile.ui.nx

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxredux.mobile.shared.res.Res
import com.nxredux.mobile.shared.res.menu_icon_lock
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.painterResource

/** Duration in milliseconds a user must press-and-hold the lock badge to unlock touch input. */
private const val UNLOCK_HOLD_MS = 1500L
private const val UNLOCK_TICK_MS = 16L

/**
 * Full-screen touch lock overlay shown while Touch Lock is active:
 * - Consumes all touch pointer events across the game canvas and virtual controller overlay so accidental taps, swipes,
 *   or virtual button presses are ignored.
 * - Displays an unobtrusive lock pill in the top-end corner. A single tap does nothing; pressing and holding for 1.5s
 *   fills a circular progress ring and unlocks touch input.
 * - When [promptVisible] is true (e.g. triggered via hardware Back), displays an "Unlock Touch?" confirmation dialog
 *   that can be operated with either the hardware controller or touch.
 */
@Composable
fun TouchLockOverlay(
    promptVisible: Boolean,
    promptFocus: Int,
    onUnlock: () -> Unit,
    onDismissPrompt: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentUnlock by rememberUpdatedState(onUnlock)
    var holding by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(holding) {
        if (!holding) {
            progress = 0f
            return@LaunchedEffect
        }
        val steps = (UNLOCK_HOLD_MS / UNLOCK_TICK_MS).toInt().coerceAtLeast(1)
        for (step in 1..steps) {
            delay(UNLOCK_TICK_MS)
            progress = step.toFloat() / steps.toFloat()
        }
        holding = false
        progress = 0f
        currentUnlock()
    }

    Box(modifier.fillMaxSize()) {
        // Full-screen touch blocker: consumes all pointer events over the game canvas and virtual pad.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    }
                },
        )

        // Subtle lock pill in the top-end corner: tap is ignored; press-and-hold for 1.5s unlocks.
        val shape = RoundedCornerShape(50)
        val colors = LocalNxColors.current
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(12.dp)
                .clip(shape)
                .background(LOCK_BADGE_FILL, shape)
                .border(1.dp, if (holding) colors.accent else LOCK_BADGE_RING, shape)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown().consume()
                        holding = true
                        waitForUpOrCancellation()?.consume()
                        holding = false
                    }
                }
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                if (holding || progress > 0f) {
                    val ringColor = colors.accent
                    Canvas(Modifier.fillMaxSize()) {
                        val stroke = 2.dp.toPx()
                        drawArc(
                            color = Color.White.copy(alpha = 0.25f),
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            style = Stroke(width = stroke),
                        )
                        drawArc(
                            color = ringColor,
                            startAngle = -90f,
                            sweepAngle = 360f * progress,
                            useCenter = false,
                            style = Stroke(width = stroke, cap = StrokeCap.Round),
                        )
                    }
                }
                Image(
                    painter = painterResource(Res.drawable.menu_icon_lock),
                    contentDescription = "Touch locked",
                    colorFilter = ColorFilter.tint(LOCK_BADGE_INK),
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = if (holding) "Hold to unlock" else "Touch locked",
                color = LOCK_BADGE_INK,
                fontFamily = LocalNxFont.current,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp.pinned(),
                maxLines = 1,
            )
        }

        if (promptVisible) {
            NxDialog(
                title = "Unlock Touch?",
                text = "Re-enable touchscreen and virtual controller buttons?",
                confirmLabel = "Unlock",
                cancelLabel = "Keep Locked",
                onConfirm = onUnlock,
                onCancel = onDismissPrompt,
                buttonFocus = promptFocus,
            )
        }
    }
}

private val LOCK_BADGE_FILL = Color.Black.copy(alpha = 0.55f)
private val LOCK_BADGE_RING = Color.White.copy(alpha = 0.35f)
private val LOCK_BADGE_INK = Color.White.copy(alpha = 0.9f)
