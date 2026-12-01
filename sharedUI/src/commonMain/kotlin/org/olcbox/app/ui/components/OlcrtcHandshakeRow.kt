package org.olcbox.app.ui.components

import multiplatform_app.sharedui.generated.resources.Res
import multiplatform_app.sharedui.generated.resources.bond_max_rooms
import multiplatform_app.sharedui.generated.resources.bond_max_rooms_all
import multiplatform_app.sharedui.generated.resources.bond_max_rooms_note
import multiplatform_app.sharedui.generated.resources.bond_packet_mux
import multiplatform_app.sharedui.generated.resources.bond_packet_mux_note
import multiplatform_app.sharedui.generated.resources.olcrtc_chrome_dtls
import multiplatform_app.sharedui.generated.resources.olcrtc_chrome_dtls_note
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.olcbox.app.ui.components.kit.PkFilterChip
import org.olcbox.app.ui.components.kit.PkSwitch
import org.olcbox.app.ui.theme.LocalPkPalette
import kotlin.math.roundToInt

/**
 * The experimental switch for olcRTC's Chrome-shaped DTLS handshake
 * ([org.olcbox.app.data.model.RoutingSettings.olcrtcChromeDtls]), drawn as a
 * card like the connection screen's other rows. One composable for the
 * Android connection screen and the shared one desktop and iOS use.
 */
@Composable
fun OlcrtcHandshakeRow(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    ConnectionSwitchRow(
        title = stringResource(Res.string.olcrtc_chrome_dtls),
        note = stringResource(Res.string.olcrtc_chrome_dtls_note),
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange
    )
}

@Composable
fun BondPacketMuxRow(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    ConnectionSwitchRow(
        title = stringResource(Res.string.bond_packet_mux),
        note = stringResource(Res.string.bond_packet_mux_note),
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange
    )
}

@Composable
fun BondMaxRoomsRow(
    maxRooms: Int?,
    availableRooms: Int,
    enabled: Boolean,
    onMaxRoomsChanged: (Int?) -> Unit
) {
    val pk = LocalPkPalette.current
    val hasPool = availableRooms >= 2
    val sliderUpper = maxOf(if (hasPool) availableRooms else 20, maxRooms ?: 0).coerceAtLeast(2)
    var draft by remember(maxRooms) { mutableStateOf(maxRooms?.takeIf { it > 0 }) }
    var debounceTick by remember { mutableIntStateOf(0) }
    val latestDraft = rememberUpdatedState(draft)
    val latestCommitted = rememberUpdatedState(maxRooms?.takeIf { it > 0 })
    val latestOnChanged = rememberUpdatedState(onMaxRoomsChanged)

    LaunchedEffect(debounceTick) {
        if (debounceTick == 0) return@LaunchedEffect
        delay(650L)
        if (latestDraft.value != latestCommitted.value) {
            latestOnChanged.value(latestDraft.value)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (latestDraft.value != latestCommitted.value) {
                latestOnChanged.value(latestDraft.value)
            }
        }
    }

    val currentValue = (draft ?: sliderUpper).coerceIn(1, sliderUpper)
    val allLabel = stringResource(Res.string.bond_max_rooms_all)
    val badgeText = when {
        draft == null && hasPool -> "$allLabel ($availableRooms)"
        draft == null -> allLabel
        hasPool && draft!! <= availableRooms -> "${draft} / $availableRooms"
        else -> draft.toString()
    }

    fun stepTo(target: Int) {
        if (!enabled) return
        val clamped = target.coerceIn(1, sliderUpper)
        draft = if (hasPool && clamped >= availableRooms) null else clamped
        debounceTick++
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(Res.string.bond_max_rooms),
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = stringResource(Res.string.bond_max_rooms_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = pk.textDim
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (draft != null) pk.accent else MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PkFilterChip(
                    label = allLabel,
                    selected = draft == null,
                    onClick = {
                        if (enabled) {
                            draft = null
                            debounceTick = 0
                            if (latestCommitted.value != null) {
                                onMaxRoomsChanged(null)
                            }
                        }
                    }
                )
                Spacer(Modifier.weight(1f))
                BondStepButton(
                    symbol = "−",
                    enabled = enabled && currentValue > 1,
                    onClick = { stepTo(currentValue - 1) }
                )
                Text(
                    text = currentValue.toString(),
                    modifier = Modifier.widthIn(min = 28.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold
                )
                BondStepButton(
                    symbol = "+",
                    enabled = enabled && (draft != null && currentValue < sliderUpper),
                    onClick = { stepTo(currentValue + 1) }
                )
            }

            Spacer(Modifier.height(4.dp))

            Slider(
                value = currentValue.toFloat(),
                onValueChange = { raw ->
                    val next = raw.roundToInt().coerceIn(1, sliderUpper)
                    draft = if (hasPool && next >= availableRooms) null else next
                },
                onValueChangeFinished = {
                    debounceTick = 0
                    val target = draft
                    if (target != latestCommitted.value) {
                        onMaxRoomsChanged(target)
                    }
                },
                valueRange = 1f..sliderUpper.toFloat(),
                steps = (sliderUpper - 2).coerceAtLeast(0),
                enabled = enabled,
                colors = SliderDefaults.colors(
                    thumbColor = pk.accent,
                    activeTrackColor = pk.accent,
                    inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant,
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent
                )
            )
        }
    }
}

@Composable
private fun BondStepButton(
    symbol: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .defaultMinSize(minWidth = 36.dp, minHeight = 36.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = symbol,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else LocalPkPalette.current.textMuted
            )
        }
    }
}

/**
 * A switch of the connection screen: its name, under it what turning it on
 * costs or does, and the switch. The handshake row above is one; the Linux
 * desktop's kill switch is the other.
 */
@Composable
fun ConnectionSwitchRow(
    title: String,
    note: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .defaultMinSize(minHeight = 60.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalPkPalette.current.textDim
                )
            }
            Spacer(Modifier.width(12.dp))
            PkSwitch(checked = checked, enabled = enabled)
        }
    }
}
