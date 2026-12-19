package com.emi.tuyeasie.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateUtils
import android.os.Build
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextAlign
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.emi.tuyeasie.data.CameraOnvifRepository
import com.emi.tuyeasie.data.IntegrationKeys
import com.emi.tuyeasie.data.IntegrationStatus
import com.emi.tuyeasie.data.TuyaLocalProfileOption
import com.emi.tuyeasie.hass.IntegrationStore
import com.emi.tuyeasie.ui.theme.LocalHaBar

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DeviceScreen(state: OnboardingUiState, viewModel: OnboardingViewModel, onOpenSettings: () -> Unit, onRename: (String, Boolean) -> Unit, onUnpair: () -> Unit) {
    val device = checkNotNull(state.activatedDevice) { "Device screen without a device" }
    val bar = LocalHaBar.current
    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    var dataPointsOpen by rememberSaveable(device.deviceId) { mutableStateOf(false) }
    var networkOpen by rememberSaveable(device.deviceId) { mutableStateOf(false) }
    if (dataPointsOpen) {
        DataPointsScreen(state, viewModel) {
            dataPointsOpen = false
            viewModel.quickRefreshDevice()
        }
        return
    }
    if (networkOpen) {
        NetworkDetailsScreen(state, viewModel) { networkOpen = false }
        return
    }
    val scope = rememberCoroutineScope()
    val homeAssistantCard = remember { BringIntoViewRequester() }
    // Leaving never waits: discovery stops, and a running change finishes in the background.
    BackHandler(onBack = viewModel::closeDeviceScreen)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = bar.container, titleContentColor = bar.content,
                    navigationIconContentColor = bar.content, actionIconContentColor = bar.content),
                navigationIcon = {
                    IconButton(onClick = viewModel::closeDeviceScreen) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                // The name lives in the header below, beside the device's own image.
                title = {},
                actions = {
                    val idle = state.scanStatus == ScanStatus.IDLE
                    IconButton(onClick = { viewModel.rescanNetwork() }, enabled = idle) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Find the device and its services again")
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Outlined.MoreVert, contentDescription = "More for ${device.name}")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("Rename") }, enabled = state.mutation == null, onClick = { menuOpen = false; renameOpen = true })
                            DropdownMenuItem(
                                text = { Text("Unpair", color = if (state.mutation == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) },
                                enabled = state.mutation == null,
                                onClick = { menuOpen = false; onUnpair() }
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (state.scanStatus == ScanStatus.SCANNING) {
                val fraction = state.scanFraction
                if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DeviceHeader(
                    state,
                    viewModel,
                    onOpenSettings = onOpenSettings,
                    onShowHomeAssistant = { scope.launch { homeAssistantCard.bringIntoView() } },
                    onOpenNetwork = { networkOpen = true }
                )
                state.scanError?.let { InlineError(it) }
                LightControlCard(state, viewModel)
                HomeAssistantIntegrationsCard(state, viewModel, onOpenSettings, Modifier.bringIntoViewRequester(homeAssistantCard))
                DeviceDetailsCard(state, onOpenDataPoints = { dataPointsOpen = true }, onOpenNetwork = { networkOpen = true })
            }
        }
    }
    if (renameOpen) RenameDialog(device.name, state.integrationOptions.any { it.entryId != null }, onRename) { renameOpen = false }
}

/**
 * Answers "is it working?" before anything else: the device's own image, its name and address, and three status chips.
 * Each chip leads to what it summarises, so it never only repeats the rows below.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceHeader(
    state: OnboardingUiState,
    viewModel: OnboardingViewModel,
    onOpenSettings: () -> Unit,
    onShowHomeAssistant: () -> Unit,
    onOpenNetwork: () -> Unit
) {
    val device = checkNotNull(state.activatedDevice) { "Device header without a device" }
    val report = state.networkReport
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // Tuya's product images are photos on a white ground, so they sit on a white rounded tile instead of being cut
        // into a circle. Without one, or offline, the category icon takes the same tile in the theme's colors.
        var imageFailed by remember(device.iconUrl) { mutableStateOf(false) }
        val tile = Modifier.size(88.dp).clip(RoundedCornerShape(20.dp))
        if (device.iconUrl != null && !imageFailed) {
            Box(tile.background(Color.White), contentAlignment = Alignment.Center) {
                AsyncImage(
                    model = device.iconUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    onError = { imageFailed = true },
                    modifier = Modifier.fillMaxSize().padding(6.dp)
                )
            }
        } else {
            Box(tile.background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                Icon(categoryIcon(device.category), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
            }
        }
        Text(device.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp), textAlign = TextAlign.Center)
        Text(
            listOfNotNull(report?.ip ?: "No LAN address yet", report?.protocolVersion?.let { "Tuya $it" }).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            Modifier.padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            when {
                state.scanStatus == ScanStatus.SCANNING -> StatusChip("Checking…", ChipTone.NEUTRAL, onOpenNetwork)
                state.online == true -> StatusChip("Online", ChipTone.OK, onOpenNetwork)
                state.online == false -> StatusChip("Offline", ChipTone.FAILED, onOpenNetwork)
                else -> StatusChip("Not checked", ChipTone.NEUTRAL, onOpenNetwork)
            }
            val added = state.integrationOptions.count { it.status == IntegrationStatus.ADDED }
            when {
                !state.settings.homeAssistantConfigured -> StatusChip("Set up Home Assistant", ChipTone.NEUTRAL, onOpenSettings)
                added == 0 -> StatusChip("Not in Home Assistant", ChipTone.NEUTRAL, onShowHomeAssistant)
                else -> StatusChip("In Home Assistant ($added)", ChipTone.OK, onShowHomeAssistant)
            }
            if (device.localKey.isBlank()) StatusChip("No local key", ChipTone.FAILED, onOpenNetwork)
            else StatusChip("Local key", ChipTone.OK) {
                clipboard.setPrimaryClip(sensitiveClip("Tuya local key", device.localKey))
                // Android 13 and later confirm a copy on their own.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) viewModel.notify("Local key copied")
            }
        }
    }
}

private enum class ChipTone { NEUTRAL, OK, FAILED }

@Composable
private fun StatusChip(label: String, tone: ChipTone, onClick: () -> Unit) {
    val colors = when (tone) {
        ChipTone.NEUTRAL -> AssistChipDefaults.assistChipColors()
        ChipTone.OK -> AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer, labelColor = MaterialTheme.colorScheme.onTertiaryContainer
        )
        ChipTone.FAILED -> AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.errorContainer, labelColor = MaterialTheme.colorScheme.onErrorContainer
        )
    }
    AssistChip(
        onClick = onClick,
        label = { Text(label) },
        colors = colors,
        border = if (tone == ChipTone.NEUTRAL) AssistChipDefaults.assistChipBorder(enabled = true) else null
    )
}

/** Ports, identifiers and camera settings: one step below the page, for when something needs checking by hand. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NetworkDetailsScreen(state: OnboardingUiState, viewModel: OnboardingViewModel, onBack: () -> Unit) {
    val device = checkNotNull(state.activatedDevice) { "Network details without a device" }
    val bar = LocalHaBar.current
    BackHandler(onBack = onBack)
    LaunchedEffect(device.deviceId) { viewModel.refreshDeviceWifi() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = bar.container, titleContentColor = bar.content,
                    navigationIconContentColor = bar.content, actionIconContentColor = bar.content),
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back") } },
                title = {
                    Column {
                        Text("Network and advanced", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(device.name, style = MaterialTheme.typography.bodySmall, color = bar.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NetworkCard(state, viewModel)
            WifiCard(state, viewModel)
            IdentifiersCard(state, viewModel)
            CameraCard(state, viewModel)
        }
    }
}

@Composable
private fun RenameDialog(current: String, inHomeAssistant: Boolean, onRename: (String, Boolean) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(current) }
    var entityIds by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("The name changes in Tuya and on everything added to Home Assistant.", style = MaterialTheme.typography.bodyMedium)
                if (inHomeAssistant) CheckRow("Also change Home Assistant entity IDs", entityIds) { entityIds = !entityIds }
                if (entityIds) Text("Automations and dashboards that use the old IDs will need updating.", style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onRename(name.trim(), entityIds) }, enabled = name.isNotBlank() && name.trim() != current) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun HomeAssistantIntegrationsCard(state: OnboardingUiState, viewModel: OnboardingViewModel, onOpenSettings: () -> Unit, modifier: Modifier) {
    val device = checkNotNull(state.activatedDevice) { "Home Assistant card without a device" }
    val uriHandler = LocalUriHandler.current
    var removing by remember { mutableStateOf<String?>(null) }
    var pickingProfile by remember { mutableStateOf(false) }
    val tuyaLocalProfiles = state.networkReport?.tuyaLocalProfiles.orEmpty()
    val mutation = state.mutation
    // One change at a time: while any runs, every other change on this screen waits for it.
    val changeLocked = mutation != null
    HaCard(title = "Home Assistant", modifier = modifier) {
        if (!state.settings.homeAssistantConfigured) {
            EntityRow(icon = { EntityIcon(Icons.Outlined.Home, RowTone.NEUTRAL) }, title = "Not set up", state = "Add a URL and token to add this device") {
                CardAction("Settings", onOpenSettings)
            }
            return@HaCard
        }
        state.connectionError?.let { error ->
            EntityRow(icon = { EntityIcon(Icons.Outlined.Home, RowTone.FAILED) }, title = "Connection", state = error, tone = RowTone.FAILED) {
                CardAction("Settings", onOpenSettings)
            }
        }
        // A change that belongs to no row here: a rename, an ONVIF password, or a change still finishing on another device.
        if (mutation != null && (mutation.deviceId != device.deviceId || mutation.integrationKey == null)) {
            StatusLine(if (mutation.deviceId == device.deviceId) mutation.progress else "Finishing a change on another device…", busy = true)
        }
        val scanning = state.scanStatus == ScanStatus.SCANNING
        val missingTuya = state.missingTuyaIntegrations
        if (state.integrationOptions.isEmpty() && missingTuya.isEmpty()) {
            if (scanning) {
                EntityRow(
                    icon = { EntityIcon(categoryIcon(device.category), RowTone.WORKING, busy = true) },
                    title = "Looking for integrations",
                    state = "Rows appear as each service is confirmed",
                    tone = RowTone.WORKING
                )
            } else CardText("Nothing on this device can be added to Home Assistant.")
        }
        val staleHosts = state.staleHosts
        if (staleHosts.isNotEmpty()) {
            val ip = checkNotNull(state.networkReport?.ip) { "Stale hosts without a current address" }
            EntityRow(
                icon = { EntityIcon(categoryIcon(device.category), RowTone.FAILED) },
                title = "Address changed",
                state = "The device is now at $ip. Home Assistant still connects to the old address.",
                tone = RowTone.FAILED
            ) {
                CardAction("Update IP", { viewModel.updateHomeAssistantAddresses() }, enabled = !changeLocked)
            }
        }
        val recommendedKey = state.tuyaRecommendation?.key
        state.integrationOptions
            .sortedByDescending { it.status == IntegrationStatus.AVAILABLE && it.key == recommendedKey }
            .forEach { option ->
                val running = state.mutationFor(device.deviceId, option.key)
                val staleHost = staleHosts[option.key]
                val tone = when {
                    running != null -> RowTone.WORKING
                    staleHost != null -> RowTone.FAILED
                    option.status == IntegrationStatus.ADDED -> RowTone.OK
                    option.status == IntegrationStatus.FAILED -> RowTone.FAILED
                    else -> RowTone.NEUTRAL
                }
                val recommended = option.status == IntegrationStatus.AVAILABLE && option.key == recommendedKey
                EntityRow(
                    icon = { EntityIcon(categoryIcon(device.category), tone, busy = running != null) },
                    title = if (recommended) "${option.label} (Recommended)" else option.label,
                    state = when {
                        running != null -> running.progress
                        staleHost != null -> "Added · still connects to $staleHost"
                        option.status == IntegrationStatus.ADDED -> option.profile?.let { "Added · ${it.label}" } ?: "Added to Home Assistant"
                        option.status == IntegrationStatus.FAILED -> checkNotNull(option.error)
                        sharesTuyaConnection(option.key, state) != null ->
                            "Not added · ${sharesTuyaConnection(option.key, state)} already holds this device's only local connection"
                        recommended -> checkNotNull(state.tuyaRecommendation).reason
                        else -> "Not added"
                    },
                    tone = tone,
                    onLongClick = if (option.status == IntegrationStatus.ADDED && !changeLocked) { { removing = option.key } } else null
                ) {
                    if (running == null) when (option.status) {
                        IntegrationStatus.ADDED -> {
                            if (option.key == IntegrationKeys.TUYA_LOCAL && tuyaLocalProfiles.size > 1) {
                                CardAction("Profile", { pickingProfile = true }, enabled = !changeLocked)
                            }
                            CardAction("Open", { viewModel.openIntegration(option.key, uriHandler::openUri) })
                        }
                        IntegrationStatus.AVAILABLE, IntegrationStatus.FAILED -> CardAction(
                            "Add",
                            { viewModel.addIntegration(option.key) },
                            enabled = !changeLocked && canAddIntegration(option.key, state.networkReport)
                        )
                    }
                }
            }
        missingTuya
            .sortedByDescending { it == recommendedKey }
            .forEach { key ->
                val recommended = key == recommendedKey
                val label = checkNotNull(TUYA_INTEGRATION_LABELS[key]) { "No label for $key" }
                EntityRow(
                    icon = { EntityIcon(categoryIcon(device.category), RowTone.NEUTRAL) },
                    title = if (recommended) "$label (Recommended)" else label,
                    state = if (recommended) "${checkNotNull(state.tuyaRecommendation).reason} · Not installed" else "Not installed"
                ) {
                    CardAction("Install", { viewModel.offerInstall(key) }, enabled = !changeLocked && state.installProgress == null)
                }
            }
        if (state.integrationOptions.any { it.status == IntegrationStatus.ADDED }) {
            Text(
                "Hold an added integration to remove it from Home Assistant.",
                style = MaterialTheme.typography.bodySmall,
                fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
    }
    if (pickingProfile) {
        val tuyaLocal = state.integrationOptions.firstOrNull { it.key == IntegrationKeys.TUYA_LOCAL && it.status == IntegrationStatus.ADDED }
        if (tuyaLocal != null && tuyaLocalProfiles.size > 1 && !changeLocked) {
            val canSwitchToLocalTuya = state.integrationOptions.any {
                it.key == IntegrationKeys.LOCAL_TUYA && it.status == IntegrationStatus.AVAILABLE
            }
            TuyaLocalProfileDialog(
                profiles = tuyaLocalProfiles,
                currentProfile = tuyaLocal.profile,
                deviceName = device.name,
                canSwitchToLocalTuya = canSwitchToLocalTuya,
                onConfirm = { pickingProfile = false; viewModel.changeTuyaLocalProfile(it) },
                onSwitchToLocalTuya = { pickingProfile = false; viewModel.switchTuyaLocalToLocalTuya() },
                onDismiss = { pickingProfile = false }
            )
        } else {
            pickingProfile = false
        }
    }
    removing?.let { key ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove from Home Assistant?") },
            text = { Text("${state.integrationOptions.single { it.key == key }.label} will be removed from Home Assistant. The device stays paired.") },
            confirmButton = {
                TextButton(onClick = { removing = null; viewModel.removeIntegration(key) }, enabled = !changeLocked) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } }
        )
    }
}

// Tuya Local and Local Tuya each hold a TCP connection, and most Tuya devices accept only one at a time.
private fun sharesTuyaConnection(key: String, state: OnboardingUiState): String? {
    val other = when (key) {
        IntegrationKeys.TUYA_LOCAL -> IntegrationKeys.LOCAL_TUYA
        IntegrationKeys.LOCAL_TUYA -> IntegrationKeys.TUYA_LOCAL
        else -> return null
    }
    return state.integrationOptions.firstOrNull { it.key == other && it.status == IntegrationStatus.ADDED }?.label
}

/** Offers to install a missing Tuya integration through Marketplace or HACS, or explains how to install it manually. */
@Composable
fun InstallIntegrationsDialog(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val offer = state.installOffer ?: return
    val uriHandler = LocalUriHandler.current
    val name = checkNotNull(TUYA_INTEGRATION_LABELS[offer.key]) { "No label for ${offer.key}" }
    val installing = state.installProgress != null
    val store = offer.store
    AlertDialog(
        onDismissRequest = { if (!installing) viewModel.dismissInstallOffer() },
        title = { Text("Install $name?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (store) {
                    IntegrationStore.MARKETPLACE -> Text(
                        "You need to install $name from Home Assistant Marketplace before adding this device. " +
                            "RE-LSC will attempt to install it for you. If Home Assistant needs a restart to load it, it will be offline for a minute or two."
                    )
                    IntegrationStore.HACS -> Text(
                        "You need to download $name from HACS before adding this device. " +
                            "RE-LSC will attempt to download it for you. Home Assistant then restarts, which takes it offline for a minute or two."
                    )
                    null -> Text(
                        "You need to install $name from Home Assistant Marketplace (2026.11+) or HACS before adding this device, " +
                            "but neither is set up in your Home Assistant. Install it manually in Home Assistant, then rescan this device."
                    )
                }
                state.installProgress?.let { StatusLine(it, busy = true) }
                state.installError?.let { InlineError(it) }
            }
        },
        confirmButton = {
            when (store) {
                IntegrationStore.MARKETPLACE -> TextButton(onClick = viewModel::confirmInstall, enabled = !installing && state.mutation == null) {
                    Text(if (state.installError != null) "Try again" else "Install")
                }
                IntegrationStore.HACS -> TextButton(onClick = viewModel::confirmInstall, enabled = !installing && state.mutation == null) {
                    Text(if (state.installError != null) "Try again" else "Install and restart")
                }
                null -> TextButton(onClick = { uriHandler.openUri(HACS_SETUP_URL) }) { Text("HACS guide") }
            }
        },
        dismissButton = { TextButton(onClick = viewModel::dismissInstallOffer, enabled = !installing) { Text("Not now") } }
    )
}

private fun canAddIntegration(key: String, report: com.emi.tuyeasie.data.NetworkReport?): Boolean {
    if (report == null) return false
    val streams = report.onvif?.streams.orEmpty().ifEmpty { report.portScanStreams }
    return when {
        key == IntegrationKeys.TUYA_LOCAL || key == IntegrationKeys.LOCAL_TUYA -> report.ip != null
        key == IntegrationKeys.ONVIF -> report.onvif != null
        key == IntegrationKeys.GENERIC -> streams.isNotEmpty()
        key.startsWith("${IntegrationKeys.GENERIC}:") -> key.substringAfter(':').toIntOrNull()?.let { it in streams.indices } == true
        else -> false
    }
}

private const val HACS_SETUP_URL = "https://hacs.xyz/docs/use/"

@Composable
private fun TuyaLocalProfileDialog(
    profiles: List<TuyaLocalProfileOption>,
    currentProfile: TuyaLocalProfileOption?,
    deviceName: String?,
    canSwitchToLocalTuya: Boolean,
    onConfirm: (TuyaLocalProfileOption) -> Unit,
    onSwitchToLocalTuya: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedValue by remember(profiles, currentProfile) {
        mutableStateOf(currentProfile?.value ?: profiles.first().value)
    }
    var query by remember(profiles) { mutableStateOf("") }
    val filtered = remember(profiles, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) profiles
        else profiles.filter { it.label.lowercase().contains(q) || it.configType.lowercase().contains(q) }
    }
    val selectedOption = filtered.firstOrNull { it.value == selectedValue }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change Tuya Local profile") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tuya Local found ${profiles.size} matching profiles${deviceName?.let { " for $it" } ?: ""}. Changing it recreates the Tuya Local entry in Home Assistant.",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (profiles.size > 8) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Filter profiles") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (filtered.isEmpty()) {
                    Text("No profiles match \"$query\".", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(filtered, key = { it.value }) { option ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.RadioButton) { selectedValue = option.value }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                RadioButton(selected = selectedValue == option.value, onClick = null)
                                Text(option.label, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                if (canSwitchToLocalTuya) {
                    TextButton(
                        onClick = onSwitchToLocalTuya,
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("None of these, use Local Tuya") }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(checkNotNull(selectedOption)) },
                enabled = selectedOption != null && selectedOption.value != currentProfile?.value
            ) { Text("Change") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun NetworkCard(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val report = state.networkReport
    val scanning = state.scanStatus == ScanStatus.SCANNING
    HaCard(title = "Network", actions = { CardAction("Scan all ports", { viewModel.rescanNetwork(deep = true) }, enabled = !scanning) }) {
        if (scanning) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val fraction = state.scanFraction
                if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    checkNotNull(state.scanProgress) { "Scanning without progress" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        state.scanError?.let { InlineError(it) }
        if (report == null) {
            if (!scanning && state.scanError == null) CardText("Not scanned yet.")
            return@HaCard
        }
        if (!scanning && report.openPorts.isEmpty()) CardText("No open ports.")
        report.openPorts.forEach { port ->
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.Lan, RowTone.NEUTRAL) },
                title = port.description,
                state = listOfNotNull("Port ${port.port}", port.detail).joinToString(" · ")
            )
        }
    }
}

/** Shown only for a device that reports its Wi-Fi, which takes firmware that can change networks without re-pairing. */
@Composable
private fun WifiCard(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val device = checkNotNull(state.activatedDevice) { "Wi-Fi card without a device" }
    val wifi = state.deviceWifi
    val error = state.deviceWifiError
    if (wifi == null && error == null) return
    val homeSsid = state.settings.homeWifiSsid
    val movable = wifi?.differsFrom(homeSsid) == true
    var confirmOpen by remember(device.deviceId) { mutableStateOf(false) }
    HaCard(
        title = "Wi-Fi",
        actions = { if (movable) CardAction("Update Wi-Fi", { confirmOpen = true }, enabled = state.mutation == null) }
    ) {
        val mutation = state.mutation
        if (mutation != null && mutation.deviceId == device.deviceId && mutation.integrationKey == null) StatusLine(mutation.progress, busy = true)
        error?.let { InlineError(it) }
        if (wifi != null) {
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.Wifi, RowTone.NEUTRAL) },
                title = wifi.ssid?.takeIf { it.isNotBlank() } ?: "No Wi-Fi name reported",
                state = "Signal ${wifi.signal} dBm"
            )
            if (movable) CardText("Settings has $homeSsid as the home Wi-Fi.")
        }
    }
    if (confirmOpen && movable) MoveWifiDialog(listOf(device.name), homeSsid, viewModel::moveDeviceToHomeWifi) { confirmOpen = false }
}

@Composable
private fun DeviceDetailsCard(state: OnboardingUiState, onOpenDataPoints: () -> Unit, onOpenNetwork: () -> Unit) {
    val points = checkNotNull(state.capabilities) { "Device details without a device schema" }.dataPoints
    val chevron = @Composable { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    HaCard(title = null) {
        if (points.isNotEmpty()) {
            val writable = points.count { it.writable }
            EntityRow(
                icon = { EntityIcon(Icons.Outlined.Tune, RowTone.NEUTRAL) },
                title = "Data points",
                state = listOfNotNull(
                    writable.takeIf { it > 0 }?.let { "$it controls" },
                    (points.size - writable).takeIf { it > 0 }?.let { "$it read-only" }
                ).joinToString(" · "),
                onClick = onOpenDataPoints
            ) { chevron() }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        val ports = state.networkReport?.openPorts.orEmpty().size
        EntityRow(
            icon = { EntityIcon(Icons.Outlined.Lan, RowTone.NEUTRAL) },
            title = "Network and advanced",
            state = listOf(
                when (ports) { 0 -> "No open ports"; 1 -> "1 open port"; else -> "$ports open ports" },
                "local key, IDs"
            ).joinToString(" · "),
            onClick = onOpenNetwork
        ) { chevron() }
    }
}

@Composable
private fun IdentifiersCard(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val device = checkNotNull(state.activatedDevice) { "Identifiers without a device" }
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    fun copy(label: String, value: String) = clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
    HaCard(title = "Identifiers") {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CopyField("Device ID", device.deviceId) { copy("Tuya device ID", device.deviceId) }
            SecretField("Local key", device.localKey, state.showLocalKey, viewModel::toggleLocalKeyVisibility) { clipboard.setPrimaryClip(sensitiveClip("Tuya local key", device.localKey)) }
            CopyField("Product ID (cloud)", device.productId) { copy("Tuya cloud product ID", device.productId) }
            state.networkReport?.productKey?.let { CopyField("Product key (local)", it) { copy("Tuya local product key", it) } }
            state.networkReport?.uuid?.let { CopyField("UUID", it) { copy("Tuya device UUID", it) } }
            state.networkReport?.protocolVersion?.let { CopyField("Protocol version", it) { copy("Tuya protocol version", it) } }
            device.category?.let { CopyField("Category", it) { copy("Tuya category", it) } }
            // Tuya reports an empty MAC for some devices.
            state.capabilities?.mac?.takeIf { it.isNotBlank() }?.let { CopyField("MAC address", it) { copy("MAC address", it) } }
            state.networkReport?.addressSource?.let { CopyField("Address found by", it.label) { copy("Address source", it.label) } }
        }
    }
}

/** ONVIF and RTSP details, shown only for a device that has or can have them. */
@Composable
private fun CameraCard(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val device = checkNotNull(state.activatedDevice) { "Camera settings without a device" }
    val record = state.onvifRecord
    val info = state.networkReport?.onvif
    val main = record?.mainUrl ?: info?.streams?.firstOrNull()?.url ?: state.networkReport?.portScanStreams?.firstOrNull()?.url
    val sub = record?.subUrl ?: info?.streams?.getOrNull(1)?.url ?: state.networkReport?.portScanStreams?.getOrNull(1)?.url
    if (info == null && record == null && state.capabilities?.tuyaOnvif != true && main == null) return
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    fun copy(label: String, value: String) = clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
    var username by remember(device.deviceId, record?.username) { mutableStateOf(record?.username ?: CameraOnvifRepository.DEFAULT_USERNAME) }
    var password by remember(device.deviceId, record?.password) { mutableStateOf(record?.password ?: CameraOnvifRepository.DEFAULT_PASSWORD) }
    HaCard(title = "Camera") {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            info?.let { CopyField("ONVIF service URL", it.serviceUrl) { copy("ONVIF service URL", it.serviceUrl) } }
            main?.let { CopyField("Main RTSP URL", it) { copy("Main RTSP URL", it) } }
            sub?.let { CopyField("Substream RTSP URL", it) { copy("Substream RTSP URL", it) } }
            OutlinedTextField(username, { username = it }, label = { Text("ONVIF username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            PasswordInput("ONVIF password", password) { password = it }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                CardAction("Save credentials", { viewModel.saveDeviceCredentials(username, password) }, enabled = state.scanStatus == ScanStatus.IDLE)
            }
            if (state.capabilities?.tuyaOnvif == true) {
                var newPassword by remember(device.deviceId) { mutableStateOf("") }
                // The camera rejects a change to the password it already has.
                Text("Set a new ONVIF password on the camera", style = MaterialTheme.typography.bodyMedium)
                PasswordInput("New ONVIF password", newPassword) { newPassword = it }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    CardAction("Set on camera", { viewModel.changeCameraOnvifPassword(newPassword) },
                        enabled = newPassword.isNotBlank() && newPassword != record?.password && state.mutation == null)
                }
            }
        }
    }
}

@Composable
private fun PasswordInput(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
}

