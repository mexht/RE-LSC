package com.emi.tuyeasie.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emi.tuyeasie.data.SavedTuyaAccount
import com.emi.tuyeasie.data.TuyaAccountKind
import com.emi.tuyeasie.data.TuyaManagedDevice

@Composable
fun DevicesScreen(
    viewModel: MyDevicesViewModel,
    configureEnabled: Boolean,
    onConfigureDevice: (SavedTuyaAccount, TuyaManagedDevice) -> Unit,
    padding: PaddingValues
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java) }
    val entry = state.account
    val devices = entry?.devices.orEmpty()
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        WifiMismatchCard(state, viewModel)
        HaCard(title = "Linux control (no account)") {
            CardText("Exports device IDs, local keys, LAN addresses and data-point schemas to a JSON file. Import it with the re-lsc Linux CLI to control lights over your LAN without any Tuya account or cloud session.")
            state.linuxExportPath?.let {
                Text("Saved to $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            }
            state.linuxExportError?.let { InlineError(it) }
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.End) {
                CardAction("Export for Linux", viewModel::exportLinuxBundle, enabled = devices.isNotEmpty() && !state.refreshing)
            }
        }
        HaCard(title = null) {
            state.actionError?.let { InlineError(it) }
            if (state.refreshing) StatusLine("Loading devices…", busy = true)
            entry?.error?.let { InlineError("${entry.saved.kind.label}: $it") }
            if (entry == null) CardText("No Tuya account on this phone yet. Pair a device or sign in under Settings.")
            if (entry != null && !state.refreshing && devices.isEmpty()) CardText("No devices yet.")
            if (entry != null) {
                devices.forEach { device ->
                    var menuOpen by remember { mutableStateOf(false) }
                    val enabled = configureEnabled && state.unpairingDeviceId == null
                    val online = state.online[device.deviceId]
                    val wifiFailure = state.wifiMoveFailures[device.deviceId]
                    Box {
                        EntityRow(
                            icon = {
                                EntityIcon(
                                    categoryIcon(device.activated.category),
                                    RowTone.NEUTRAL,
                                    imageUrl = device.activated.iconUrl,
                                    busy = state.unpairingDeviceId == device.deviceId
                                )
                            },
                            title = device.name,
                            state = listOfNotNull(
                                online?.let { if (it) "Online" else "Offline" },
                                lanAddress(device.activated.ip),
                                wifiFailure?.let { "Wi-Fi not moved: $it" }
                            ).joinToString(" · "),
                            tone = when {
                                wifiFailure != null -> RowTone.FAILED
                                online == true -> RowTone.OK
                                online == false -> RowTone.FAILED
                                else -> RowTone.NEUTRAL
                            },
                            enabled = enabled,
                            onClick = { onConfigureDevice(entry.saved, device) },
                            onLongClick = { menuOpen = true }
                        )
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Open") },
                                onClick = { menuOpen = false; onConfigureDevice(entry.saved, device) }
                            )
                            DropdownMenuItem(
                                text = { Text("Copy device ID") },
                                onClick = {
                                    menuOpen = false
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Tuya device ID", device.deviceId))
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Copy local key") },
                                onClick = {
                                    menuOpen = false
                                    clipboard.setPrimaryClip(sensitiveClip("Tuya local key", device.activated.localKey))
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Unpair", color = MaterialTheme.colorScheme.error) },
                                onClick = { menuOpen = false; viewModel.requestUnpair(entry.saved, device.deviceId, device.name) }
                            )
                        }
                    }
                }
            }
        }
    }
    state.confirmation?.let { ConfirmationDialog(it, viewModel::confirm, viewModel::toggleUnpairHomeAssistant, viewModel::dismissConfirmation) }
}

/**
 * Offers one move to the home Wi-Fi in Settings for every device that reports another network and every device that
 * cannot report one.
 */
@Composable
private fun WifiMismatchCard(state: MyDevicesUiState, viewModel: MyDevicesViewModel) {
    val devices = state.wifiMismatches
    val unknown = state.wifiUnknown
    val moving = state.movingWifiDevice
    if (devices.isEmpty() && unknown.isEmpty() && moving == null) return
    var confirmOpen by remember { mutableStateOf(false) }
    HaCard(
        title = "Wi-Fi",
        actions = {
            CardAction(
                "Update Wi-Fi",
                { confirmOpen = true },
                enabled = (devices.isNotEmpty() || unknown.isNotEmpty()) && moving == null && state.unpairingDeviceId == null
            )
        }
    ) {
        if (moving != null) StatusLine("Moving $moving to ${state.homeWifiSsid}…", busy = true)
        if (devices.isNotEmpty()) CardText("Not on ${state.homeWifiSsid}, the Wi-Fi in Settings:")
        devices.forEach { device ->
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.Wifi, RowTone.NEUTRAL) },
                title = device.name,
                state = "On ${checkNotNull(state.deviceWifi[device.deviceId]) { "No Wi-Fi report for ${device.deviceId}" }.ssid}"
            )
        }
        if (unknown.isNotEmpty()) {
            CardText("Can't tell which Wi-Fi these use, so an update sends them ${state.homeWifiSsid} over the local network: ${unknown.joinToString(", ") { it.name }}")
        }
    }
    if (confirmOpen) {
        MoveWifiDialog(devices.map { it.name }, state.homeWifiSsid, viewModel::moveToHomeWifi, unknown.map { it.name }) { confirmOpen = false }
    }
}

@Composable
fun AccountsCard(viewModel: MyDevicesViewModel, onOpenAccountUpgrade: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val entry = state.account
    HaCard(
        title = "Tuya account",
        actions = {
            when (entry?.saved?.kind) {
                null -> CardAction("Sign in", onOpenAccountUpgrade)
                TuyaAccountKind.TEMPORARY -> CardAction("Upgrade", onOpenAccountUpgrade)
                TuyaAccountKind.USER -> {}
            }
        }
    ) {
        if (entry == null) {
            CardText("No account yet. A temporary account is created automatically when you pair a device, or sign in to an existing Tuya account.")
        } else {
            val linked = entry.devices.orEmpty().size
            val label = "${entry.saved.kind.label} · " +
                (entry.dataCenter?.let(::dataCenterName) ?: "+${entry.saved.account.countryCode}, not signed in yet")
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.AccountCircle, RowTone.NEUTRAL) },
                title = entry.saved.account.uid,
                state = when {
                    entry.sessionExpired -> "$label · session expired, forget to start a new temporary account"
                    linked == 0 -> label
                    else -> "$label · $linked ${if (linked == 1) "device" else "devices"}, unpair to forget"
                }
            ) {
                CardAction("Forget", { viewModel.requestForget(entry.saved) }, enabled = !entry.loading && (linked == 0 || entry.sessionExpired))
            }
        }
    }
    state.confirmation?.let { ConfirmationDialog(it, viewModel::confirm, viewModel::toggleUnpairHomeAssistant, viewModel::dismissConfirmation) }
}

// Tuya's region codes, as the SDK's ApiUrlProvider assigns them.
internal fun dataCenterName(regionCode: String) = when (regionCode) {
    "AZ" -> "America data center"
    "EU" -> "Europe data center"
    "IN" -> "India data center"
    "RU" -> "Russia data center"
    "AY" -> "China data center"
    "" -> "another data center"
    else -> "$regionCode data center"
}

@Composable
private fun ConfirmationDialog(confirmation: MyDevicesConfirmation, onConfirm: () -> Unit, onToggleHomeAssistant: () -> Unit, onDismiss: () -> Unit) {
    val (title, body, action) = when (confirmation) {
        is MyDevicesConfirmation.Unpair -> Triple(
            "Unpair device?",
            "\"${confirmation.name}\" (${confirmation.deviceId}) will be removed from " +
                "${confirmation.saved.account.uid}. A factory reset may be required to pair it again.",
            "Unpair"
        )
        is MyDevicesConfirmation.Forget -> Triple(
            "Forget account?",
            if (confirmation.sessionExpired) {
                "The temporary Tuya session for ${confirmation.saved.account.uid} expired. " +
                    "Forgetting it lets RE-LSC create a new temporary account; devices already in Home Assistant keep working."
            } else {
                "Only the credentials saved on this phone for ${confirmation.saved.account.uid} are deleted. " +
                    "Its devices stay paired, but you cannot manage them here without the password."
            },
            "Forget"
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(body)
                if (confirmation is MyDevicesConfirmation.Unpair) {
                    CheckRow("Also remove it from Home Assistant", confirmation.removeFromHomeAssistant, onToggleHomeAssistant)
                }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(action, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
