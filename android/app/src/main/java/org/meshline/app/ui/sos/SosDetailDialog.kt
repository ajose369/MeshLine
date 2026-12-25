package org.meshline.app.ui.sos

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.meshline.app.R
import org.meshline.app.db.SosAlertEntity
import org.meshline.app.db.SosAlertFormatter
import org.meshline.app.ui.components.Eyebrow
import org.meshline.app.ui.components.GhostButton
import org.meshline.app.ui.components.HairlineDivider
import org.meshline.app.ui.components.MeshButton
import org.meshline.app.ui.components.MeshIcons
import org.meshline.app.ui.components.ReadoutRow
import org.meshline.app.ui.theme.*

/**
 * Detail view for a received or locally sent SOS alert (REVIEW H14).
 *
 * Displays location, uncertainty, age, and relay metadata without inventing
 * missing coordinates or presenting unsigned hop counts as verified.
 */
@Composable
fun SosDetailDialog(
    alert: SosAlertEntity,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(ObsidianElevated)
                .border(1.dp, SignalRed.copy(alpha = 0.45f), RoundedCornerShape(22.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Eyebrow(
                if (alert.isOutgoing) {
                    stringResource(R.string.sos_detail_eyebrow_sent)
                } else {
                    stringResource(R.string.sos_detail_eyebrow_received)
                },
                SignalRed
            )

            Text(
                text = alert.text,
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary
            )

            HairlineDivider()

            ReadoutRow(
                label = stringResource(R.string.sos_detail_sender),
                value = if (alert.isOutgoing) {
                    stringResource(R.string.sos_detail_you)
                } else {
                    alert.senderId.take(12)
                },
                valueColor = if (alert.isOutgoing) NeonCyan else TextPrimary,
                mono = !alert.isOutgoing
            )

            ReadoutRow(
                label = stringResource(R.string.sos_detail_location),
                value = SosAlertFormatter.formatCoordinates(alert.latitude, alert.longitude),
                valueColor = if (alert.hasLocation) NeonCyan else SafetyAmber,
                mono = alert.hasLocation
            )

            ReadoutRow(
                label = stringResource(R.string.sos_detail_accuracy),
                value = SosAlertFormatter.formatAccuracy(alert.accuracyMeters),
                valueColor = if (alert.accuracyMeters != null && alert.accuracyMeters > 0) {
                    TextPrimary
                } else {
                    TextMuted
                }
            )

            ReadoutRow(
                label = stringResource(R.string.sos_detail_age),
                value = "${SosAlertFormatter.formatAge(alert.timestampMillis)} (${SosAlertFormatter.formatAbsoluteTime(alert.timestampMillis)})",
                valueColor = TextSecondary
            )

            if (!alert.isOutgoing) {
                ReadoutRow(
                    label = stringResource(R.string.sos_detail_hops),
                    value = SosAlertFormatter.formatHops(alert.hopsOnArrival),
                    valueColor = TextMuted
                )
            }

            if (alert.hasLocation) {
                MeshButton(
                    text = if (copied) {
                        stringResource(R.string.sos_detail_copied)
                    } else {
                        stringResource(R.string.sos_detail_copy_coords)
                    },
                    onClick = {
                        val coords = SosAlertFormatter.formatCoordinates(alert.latitude, alert.longitude)
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("SOS coordinates", coords))
                        copied = true
                    },
                    accent = NeonCyan,
                    icon = MeshIcons.Pin,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            GhostButton(
                text = stringResource(R.string.sos_detail_close),
                onClick = onDismiss,
                accent = TextSecondary,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
