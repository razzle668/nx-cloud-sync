package com.nxredux.mobile.ui.nx

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.nxredux.mobile.settings.PadVibration
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle

@Composable
internal actual fun rememberPadTick(level: PadVibration): () -> Unit {
    return remember(level) {
        if (level == PadVibration.OFF) {
            {}
        } else {
            val style = when (level) {
                PadVibration.MEDIUM -> UIImpactFeedbackStyle.UIImpactFeedbackStyleMedium
                PadVibration.STRONG -> UIImpactFeedbackStyle.UIImpactFeedbackStyleHeavy
                else -> UIImpactFeedbackStyle.UIImpactFeedbackStyleLight
            }
            val generator = UIImpactFeedbackGenerator(style = style)
            generator.prepare()
            ({
                generator.impactOccurred()
                generator.prepare()
            })
        }
    }
}
