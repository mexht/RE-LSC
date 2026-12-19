package com.emi.tuyeasie.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape

@Composable
fun PairScreen(
    state: OnboardingUiState,
    viewModel: OnboardingViewModel,
    onOpenWifiSettings: () -> Unit,
    onAccountChanged: () -> Unit,
    padding: PaddingValues
) {
    if (state.isLoading) {
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(padding)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.stage == PairStage.SETUP) SetupFlow(state, viewModel, onAccountChanged)
        else NearbyCard(state, viewModel, onOpenWifiSettings)
    }
}

@Composable
private fun SetupFlow(state: OnboardingUiState, viewModel: OnboardingViewModel, onAccountChanged: () -> Unit) {
    val stepNumber = 1
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(
                progress = { 1f },
                modifier = Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)),
                strokeCap = StrokeCap.Round,
                gapSize = 0.dp,
                drawStopIndicator = {}
            )
            Text(
                "Setup",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 12.dp)
            )
        }
    }

    when (state.setupStep) {
        SetupStep.WIFI -> {
            HaCard(title = "Connect to Home Wi-Fi") {
                WifiFields(state, viewModel)
                state.wifiError?.let { InlineError(it) }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        onClick = viewModel::continueFromWifi,
                        enabled = state.settings.homeWifiSsid.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Continue") }
                }
            }
        }
        SetupStep.HOME_ASSISTANT -> {
            val uriHandler = LocalUriHandler.current
            val hassUrl = state.settings.hassUrl.trim()
            HaCard(title = "Connect Home Assistant") {
                CardText("Optional. Add your Home Assistant URL and administrator long-lived access token to add paired devices automatically, or skip to only pair devices and get their local keys.")
                HomeAssistantFields(state, viewModel)
                state.connectionError?.let { InlineError(it) }
                if (hassUrl.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                        CardAction("Create a token", { uriHandler.openUri(hassUrl.trimEnd('/') + "/profile/security") })
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextButton(
                        onClick = viewModel::backToWifi,
                        enabled = !state.testingConnection,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    if (state.testingConnection) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    if (state.settings.homeAssistantConfigured) {
                        Button(
                            onClick = { viewModel.testConnection(fromSetup = true) },
                            enabled = !state.testingConnection,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Connect") }
                    } else {
                        OutlinedButton(
                            onClick = { viewModel.testConnection(fromSetup = true) },
                            enabled = !state.testingConnection,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Skip") }
                    }
                }
            }
        }
        SetupStep.TUYA_ACCOUNT -> {
            var showPassword by rememberSaveable { mutableStateOf(false) }
            val emailValid = state.setupTuyaEmail.trim().contains("@")
            HaCard(title = "Sign in to Tuya") {
                CardText("RE-LSC will import any devices already paired to your Tuya Smart account. Smart Life accounts use a separate database and cannot be used to sign in here.")
                CardText("If you plan to use cameras or smart locks, Tuya requires a registered account rather than a temporary one.")
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = state.setupTuyaEmail,
                        onValueChange = viewModel::updateSetupTuyaEmail,
                        label = { Text("Email") },
                        singleLine = true,
                        enabled = !state.setupTuyaSigningIn,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = state.setupTuyaPassword,
                        onValueChange = viewModel::updateSetupTuyaPassword,
                        label = { Text("Password") },
                        singleLine = true,
                        enabled = !state.setupTuyaSigningIn,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password"
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                state.setupTuyaError?.let { InlineError(it) }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextButton(
                        onClick = viewModel::backToHomeAssistant,
                        enabled = !state.setupTuyaSigningIn,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = viewModel::skipSetupTuyaAccount,
                        enabled = !state.setupTuyaSigningIn,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Skip") }
                    if (state.setupTuyaSigningIn) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Button(
                        onClick = { viewModel.signInSetupTuyaAccount(onAccountChanged) },
                        enabled = !state.setupTuyaSigningIn && emailValid && state.setupTuyaPassword.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text("Sign in") }
                }
            }
        }
    }

    if (state.showTuyaAccountPrompt && false) {
        AlertDialog(
            onDismissRequest = viewModel::dismissTuyaAccountPrompt,
            title = { Text("RE-LSC uses a free guest pairing session — no email or password is needed.") },
            text = {
                Text(
                    "If you already use the Tuya Smart app, signing in imports your existing devices (Smart Life accounts use a separate database and aren't supported). Otherwise RE-LSC will create a temporary account automatically.",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(onClick = viewModel::chooseYesTuyaAccount) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::chooseNoTuyaAccount) { Text("No") }
            }
        )
    }
}

// The 4dp inset puts the buttons' text on the same 16dp edge as the fields above them.
@Composable
fun HomeAssistantActions(state: OnboardingUiState, viewModel: OnboardingViewModel, action: String) {
    val uriHandler = LocalUriHandler.current
    val hassUrl = state.settings.hassUrl.trim()
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (hassUrl.isNotEmpty()) CardAction("Create a token", { uriHandler.openUri(hassUrl.trimEnd('/') + "/profile/security") })
        Spacer(Modifier.weight(1f))
        if (state.testingConnection) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        CardAction(action, { viewModel.testConnection(fromSetup = false) }, enabled = !state.testingConnection)
    }
}

// Searches the LAN once when no URL is set yet; a single result fills the URL, several are listed to pick from.
@Composable
private fun HomeAssistantDiscoveryRows(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    LaunchedEffect(Unit) {
        if (state.settings.hassUrl.isBlank() && state.discoveredHomeAssistants == null && !state.discoveringHomeAssistant) {
            viewModel.discoverHomeAssistant()
        }
    }
    val hassUrl = state.settings.hassUrl.trim().trimEnd('/')
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val status = when {
            state.discoveringHomeAssistant -> "Searching this network…"
            state.discoveredHomeAssistants?.isEmpty() == true -> "None found on this network. Enter the URL by hand."
            state.discoveredHomeAssistants != null -> "Found on this network"
            else -> "Find Home Assistant on this network"
        }
        Text(status, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        if (state.discoveringHomeAssistant) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else IconButton(onClick = viewModel::discoverHomeAssistant, enabled = !state.testingConnection) {
            Icon(Icons.Outlined.Refresh, contentDescription = "Search the network for Home Assistant")
        }
    }
    state.homeAssistantDiscoveryError?.let { InlineError(it) }
    state.discoveredHomeAssistants.orEmpty().forEach { found ->
        val selected = found.url == hassUrl
        EntityRow(
            icon = { EntityIcon(Icons.Outlined.Home, if (selected) RowTone.OK else RowTone.NEUTRAL) },
            title = found.name,
            state = if (selected) "${found.url} · selected" else found.url,
            enabled = !state.testingConnection,
            onClick = { viewModel.updateHassUrl(found.url) }
        )
    }
}

@Composable
fun HomeAssistantFields(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    HomeAssistantDiscoveryRows(state, viewModel)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = state.settings.hassUrl,
            onValueChange = viewModel::updateHassUrl,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Home Assistant URL") },
            placeholder = { Text("http://homeassistant.local:8123") },
            singleLine = true,
            enabled = !state.testingConnection,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
        )
        OutlinedTextField(
            value = state.settings.adminToken,
            onValueChange = viewModel::updateAdminToken,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Long-lived access token") },
            singleLine = true,
            enabled = !state.testingConnection,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
    }
}

// First run lists networks inline; once one is chosen it collapses to that network with a CHANGE picker.
@Composable
fun WifiFields(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val ssid = state.settings.homeWifiSsid
    val select = { chosen: String ->
        if (chosen != ssid) viewModel.updateHomeWifiPassword("")
        viewModel.updateHomeWifiSsid(chosen)
        picking = false
    }
    if (ssid.isBlank()) {
        CardText("Devices join this 2.4 GHz network.")
        NetworkList(state.networks, state.networksError, state.locationOff, null, require24Ghz = true, enabled = true, onRefresh = viewModel::refreshNetworks, onSelect = select)
        return
    }
    EntityRow(
        icon = { EntityIcon(Icons.Outlined.Wifi, RowTone.NEUTRAL) },
        title = ssid,
        state = "Devices join this 2.4 GHz network"
    ) { CardAction("Change", { picking = true }) }
    OutlinedTextField(
        value = state.settings.homeWifiPassword,
        onValueChange = viewModel::updateHomeWifiPassword,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        label = { Text("Password for $ssid") },
        singleLine = true,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { showPassword = !showPassword }) {
                Icon(
                    if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    contentDescription = if (showPassword) "Hide password" else "Show password"
                )
            }
        }
    )
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text("Home Wi-Fi") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NetworkList(state.networks, state.networksError, state.locationOff, ssid, require24Ghz = true, enabled = true, onRefresh = viewModel::refreshNetworks, onSelect = select)
                }
            },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun NearbyCard(state: OnboardingUiState, viewModel: OnboardingViewModel, onOpenWifiSettings: () -> Unit) {
    val canJoinHotspots = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    val connecting = state.hotspotStatus == HotspotStatus.CONNECTING
    val pairing = state.stage == PairStage.PAIRING || connecting
    val scanning = state.hotspotStatus == HotspotStatus.SCANNING
    val tappable = state.activationReady && !pairing && !state.upgradingAccount
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var pickHotspot by rememberSaveable { mutableStateOf(false) }
    HaCard(
        title = "Nearby",
        actions = {
            CardAction("Scan", viewModel::requestDeviceScan, enabled = state.activationReady && !scanning && !pairing)
            Box {
                IconButton(onClick = { menuOpen = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More pairing options") }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (canJoinHotspots) {
                        DropdownMenuItem(
                            text = { Text("Join a hotspot from Wi-Fi list") },
                            enabled = tappable,
                            onClick = { menuOpen = false; pickHotspot = true }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Start on current hotspot") },
                        enabled = tappable,
                        onClick = { menuOpen = false; viewModel.startManualActivation() }
                    )
                    DropdownMenuItem(text = { Text("Open Wi-Fi settings") }, onClick = { menuOpen = false; onOpenWifiSettings() })
                }
            }
        }
    ) {
        if (pairing) LivePairingRow(state, viewModel)
        if (!pairing) {
            state.hotspotMessage?.let {
                StatusLine(it, busy = state.hotspotStatus == HotspotStatus.PREPARING || scanning)
            }
        }
        if (state.locationOff && !pairing) LocationOffError("Location is off, so Tuya hotspots can't be found. Turn it on, then tap Scan.")
        state.hotspotError?.let { error ->
            InlineError(error)
            if (!state.activationReady && state.hotspotStatus == HotspotStatus.ERROR) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                    if (state.guestSessionExpired) {
                        CardAction("New temporary account", viewModel::resetTemporaryAccount)
                    }
                    CardAction("Retry setup", viewModel::prepareActivation)
                }
            }
        }
        state.bleDevices.filter { it.uuid != state.pairingKey || !pairing }.forEach { device ->
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.Bluetooth, RowTone.NEUTRAL) },
                title = device.productName ?: "Looking up device…",
                state = "Bluetooth · ${device.rssi} dBm",
                enabled = tappable,
                onClick = { viewModel.connectToBleDevice(device.uuid) }
            ) { CardAction("Pair", { viewModel.connectToBleDevice(device.uuid) }, enabled = tappable) }
        }
        state.hotspots.filter { it.ssid != state.pairingKey || !pairing }.forEach { hotspot ->
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.Wifi, RowTone.NEUTRAL) },
                title = hotspot.ssid,
                state = if (canJoinHotspots) "Wi-Fi hotspot · ${hotspot.signalDbm} dBm"
                else "Wi-Fi hotspot · join it in Wi-Fi settings, then Start on current hotspot",
                enabled = tappable && canJoinHotspots,
                onClick = { viewModel.connectToHotspot(hotspot.ssid) }
            ) { if (canJoinHotspots) CardAction("Pair", { viewModel.connectToHotspot(hotspot.ssid) }, enabled = tappable) }
        }
    }
    if (pickHotspot) {
        AlertDialog(
            onDismissRequest = { pickHotspot = false },
            title = { Text("Join a hotspot") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NetworkList(
                        networks = state.networks,
                        error = state.networksError,
                        locationOff = state.locationOff,
                        selectedSsid = null,
                        require24Ghz = false,
                        enabled = tappable,
                        onRefresh = viewModel::refreshNetworks,
                        onSelect = { ssid -> pickHotspot = false; viewModel.connectToHotspot(ssid) }
                    )
                }
            },
            confirmButton = { TextButton(onClick = { pickHotspot = false }) { Text("Cancel") } }
        )
    }
}

// The signature move: the tapped device's row becomes a live entity whose state line is the pairing stage.
@Composable
private fun LivePairingRow(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val name = checkNotNull(state.pairingName) { "Pairing without a target name" }
    val failed = state.activationStatus == ActivationStatus.FAILED
    val icon = when {
        state.pairingBluetooth -> Icons.Outlined.Bluetooth
        state.pairingKey == MANUAL_PAIRING_KEY -> Icons.Outlined.WifiTethering
        else -> Icons.Outlined.Wifi
    }
    val stateText = when {
        failed -> checkNotNull(state.activationError) { "Activation failed without an error" }
        state.stage == PairStage.PAIRING -> checkNotNull(state.activationProgress) { "Pairing without progress" }
        else -> checkNotNull(state.hotspotMessage) { "Connecting without a message" }
    }
    EntityRow(
        icon = { EntityIcon(icon, if (failed) RowTone.FAILED else RowTone.WORKING, busy = !failed) },
        title = name,
        state = stateText,
        tone = if (failed) RowTone.FAILED else RowTone.WORKING,
        trailing = {
            when {
                failed -> CardAction("Try again", viewModel::retryActivation)
                state.activationStatus == ActivationStatus.ACTIVATING -> CardAction("Cancel", viewModel::cancelActivation)
            }
        }
    )
}

@Composable
fun DeviceNameDialog(suggested: String, taken: Collection<String>, saving: Boolean, error: String?, onSave: (String) -> Unit, onSkip: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(suggested) }
    val duplicate = name.trim() in taken
    AlertDialog(
        // The device is already paired, so there is nothing to cancel back to.
        onDismissRequest = {},
        title = { Text("Name this device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Home Assistant will use this name too.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    enabled = !saving,
                    isError = duplicate,
                    supportingText = if (duplicate) { { Text("Another device already has this name.") } } else null,
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let { InlineError(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim()) }, enabled = !saving && name.isNotBlank() && !duplicate) {
                Text(if (saving) "Saving…" else "Save")
            }
        },
        dismissButton = { TextButton(onClick = onSkip, enabled = !saving) { Text("Skip") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountUpgradeDialog(state: OnboardingUiState, viewModel: OnboardingViewModel, onAccountChanged: () -> Unit) {
    if (!state.upgradeDialogOpen) return
    val busy = state.upgradingAccount || state.sendingUpgradeCode
    val conflict = state.crossRegionConflict
    if (conflict != null) {
        val count = conflict.guestDeviceCount
        val noun = if (count == 1) "device" else "devices"
        AlertDialog(
            onDismissRequest = { if (!busy) viewModel.dismissUpgradeDialog() },
            title = { Text("Different Tuya data center") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Your existing account is in the ${dataCenterName(conflict.targetRegion)}, while your temporary account is in the ${dataCenterName(conflict.guestRegion)}. Tuya cannot move devices between data centers, so the $count $noun under your temporary account will need to be paired again if you switch.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "Or create a new account instead to upgrade your temporary account in place and keep those $count $noun (devices from your existing account won't be imported).",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = viewModel::switchToCreateNewAccountFromConflict,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("Create new account") }
                    OutlinedButton(
                        onClick = { viewModel.confirmUpgradeAccount(onAccountChanged, forceCrossRegion = true) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("Switch anyway", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissUpgradeDialog, enabled = !busy) { Text("Cancel") }
            }
        )
        return
    }

    var showPassword by rememberSaveable { mutableStateOf(false) }
    val emailValid = state.upgradeEmail.trim().contains("@")
    val creating = state.upgradeHasGuest && state.upgradeMode == UpgradeAccountMode.NEW
    val title = when {
        state.upgradeForStrongBindDevice -> "Tuya account required"
        state.upgradeHasGuest -> "Tuya account"
        else -> "Sign in to Tuya"
    }
    val explanation = when {
        state.upgradeForStrongBindDevice ->
            "Cameras and smart locks require a registered Tuya account. Creating a new account upgrades your temporary account and keeps your devices; signing in to an existing account moves your devices over when in the same data center."
        state.upgradeHasGuest ->
            "Upgrade your temporary account to a permanent one, or sign in to an existing Tuya Smart account (Smart Life accounts are separate). Devices in the same data center move over automatically."
        else ->
            "RE-LSC will import any devices already paired to your Tuya Smart account (Smart Life accounts are separate)."
    }
    val confirmLabel = when {
        state.upgradeForStrongBindDevice -> "Continue and pair"
        creating -> "Create account"
        else -> "Sign in"
    }
    AlertDialog(
        onDismissRequest = { if (!busy) viewModel.dismissUpgradeDialog() },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(explanation, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.upgradeHasGuest) {
                    val choices = listOf(
                        UpgradeAccountMode.EXISTING to "Existing account",
                        UpgradeAccountMode.NEW to "New account"
                    )
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        choices.forEachIndexed { index, (mode, label) ->
                            SegmentedButton(
                                selected = state.upgradeMode == mode,
                                onClick = { viewModel.updateUpgradeMode(mode) },
                                enabled = !busy,
                                shape = SegmentedButtonDefaults.itemShape(index, choices.size),
                                label = { Text(label, maxLines = 1) }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = state.upgradeEmail,
                    onValueChange = viewModel::updateUpgradeEmail,
                    label = { Text("Email") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = state.upgradePassword,
                    onValueChange = viewModel::updateUpgradePassword,
                    label = { Text("Password") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (showPassword) "Hide password" else "Show password"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (creating) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = state.upgradeVerificationCode,
                            onValueChange = viewModel::updateUpgradeVerificationCode,
                            label = { Text("Email code") },
                            singleLine = true,
                            enabled = !state.upgradingAccount,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = viewModel::sendUpgradeVerificationCode,
                            enabled = !busy && emailValid
                        ) {
                            Text(
                                when {
                                    state.sendingUpgradeCode -> "Sending…"
                                    state.upgradeCodeSent -> "Resend"
                                    else -> "Send code"
                                },
                                maxLines = 1
                            )
                        }
                    }
                    if (state.upgradeCodeSent) {
                        Text(
                            "Verification code sent to ${state.upgradeEmail.trim()}.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (state.upgradingAccount) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(state.upgradeProgress ?: "Working…")
                    }
                }
                state.upgradeError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { viewModel.confirmUpgradeAccount(onAccountChanged) },
                enabled = !busy && emailValid && state.upgradePassword.isNotBlank() &&
                    (!creating || state.upgradeVerificationCode.trim().isNotEmpty())
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = viewModel::dismissUpgradeDialog, enabled = !busy) { Text("Cancel") }
        }
    )
}
