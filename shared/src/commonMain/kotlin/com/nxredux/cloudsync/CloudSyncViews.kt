package com.nxredux.cloudsync

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nxredux.mobile.ui.nx.LocalNxColors
import com.nxredux.mobile.ui.nx.LocalNxFont
import com.nxredux.mobile.ui.nx.ModalKind
import com.nxredux.mobile.ui.nx.NxButton
import com.nxredux.mobile.ui.nx.NxModal
import com.nxredux.mobile.ui.nx.NxTextPrompt
import com.nxredux.mobile.ui.nx.nxModalText
import kotlin.math.roundToInt

/**
 * Renders active Cloud Sync modals over the current screen:
 * - Server URL configuration prompt
 * - Multi-connection ROM download progress modal
 */
@Composable
fun CloudSyncOverlay(controller: CloudSyncController) {
    val modal by controller.modal.collectAsState()
    when (val m = modal) {
        null -> Unit
        is CloudUiModal.ServerUrlPrompt -> {
            NxTextPrompt(
                title = "Cloud server URL",
                value = m.draft,
                onValueChange = controller::updateServerUrlDraft,
                onConfirm = { controller.onButton(NxButton.A) },
                onCancel = { controller.onButton(NxButton.B) },
                buttonFocus = m.focus,
            )
        }
        is CloudUiModal.Downloading -> {
            val p = m.progress
            val colors = LocalNxColors.current
            val font = LocalNxFont.current
            val fraction = if (p.totalBytes > 0L) {
                (p.downloadedBytes.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val pct = (fraction * 100f).roundToInt()
            val speedSuffix = if (p.speedBytesPerSec > 0L) " · ${formatCloudSize(p.speedBytesPerSec)}/s" else ""
            val statusLine = "${formatCloudSize(p.downloadedBytes)} / ${formatCloudSize(p.totalBytes)} ($pct%)$speedSuffix"

            NxModal(
                caption = "Downloading ${p.title}",
                kind = ModalKind.WAIT,
                cancelLabel = "Cancel",
                scrimDismisses = false,
                onButton = controller::onButton,
            ) {
                Text(
                    text = statusLine,
                    color = colors.hint,
                    fontFamily = font,
                    fontSize = nxModalText(),
                )
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .background(colors.hint.copy(alpha = 0.30f), RoundedCornerShape(4.dp)), // role: download progress track
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(fraction)
                            .fillMaxHeight()
                            .background(colors.listText, RoundedCornerShape(4.dp)),
                    )
                }
            }
        }
    }
}
