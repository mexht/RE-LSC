package com.emi.tuyeasie

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emi.tuyeasie.data.SavedTuyaAccount
import com.emi.tuyeasie.data.TuyaManagedDevice
import com.emi.tuyeasie.ui.AccountUpgradeDialog
import com.emi.tuyeasie.ui.AppUpdateViewModel
import com.emi.tuyeasie.ui.DeviceNameDialog
import com.emi.tuyeasie.ui.DeviceScreen
import com.emi.tuyeasie.ui.DevicesScreen
import com.emi.tuyeasie.ui.InstallIntegrationsDialog
import com.emi.tuyeasie.ui.MyDevicesViewModel
import com.emi.tuyeasie.ui.OnboardingViewModel
import com.emi.tuyeasie.ui.PairScreen
import com.emi.tuyeasie.ui.SettingsScreen
import com.emi.tuyeasie.ui.UpdateDialog
import com.emi.tuyeasie.ui.nextDeviceName
import java.io.File
import com.emi.tuyeasie.ui.theme.LocalHaBar
import com.emi.tuyeasie.ui.theme.OnboardingTheme

private enum class Tab(val label: String, val icon: ImageVector) {
    PAIR("Pair", Icons.Outlined.Add),
    DEVICES("Devices", Icons.Outlined.Devices),
    SETTINGS("Settings", Icons.Outlined.Settings)
}

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<OnboardingViewModel>()
    private val myDevicesViewModel by viewModels<MyDevicesViewModel>()
    private val updateViewModel by viewModels<AppUpdateViewModel>()
    private val scanPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.onScanPermissionsResult(hasScanPermissions())
    }
    private val installPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val apk = updateViewModel.onInstallPermissionResult(packageManager.canRequestPackageInstalls())
        if (apk != null) startActivity(updateViewModel.installIntent(apk))
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        setContent {
            OnboardingTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val devicesState by myDevicesViewModel.uiState.collectAsStateWithLifecycle()
                val updateState by updateViewModel.uiState.collectAsStateWithLifecycle()
                var tab by rememberSaveable { mutableStateOf(Tab.PAIR) }
                val snackbar = remember { SnackbarHostState() }
                val uriHandler = LocalUriHandler.current
                val bar = LocalHaBar.current
                var pendingUnpair by remember { mutableStateOf(false) }
                var unpairFromHomeAssistant by remember { mutableStateOf(true) }
                LaunchedEffect(updateState.pendingInstallApk) {
                    val apk = updateState.pendingInstallApk ?: return@LaunchedEffect
                    updateViewModel.consumePendingInstall()
                    installApk(apk)
                }
                LaunchedEffect(state.permissionRequestVersion) {
                    if (state.permissionRequestVersion > 0) {
                        scanPermissions.launch(requiredScanPermissions())
                        viewModel.onPermissionRequestConsumed()
                    }
                }
                LaunchedEffect(devicesState.account?.saved?.account?.uid) {
                    viewModel.clearSessionDeviceNames()
                }
                LaunchedEffect(devicesState.refreshing) {
                    if (!devicesState.refreshing && devicesState.account?.error == null) {
                        viewModel.clearSessionDeviceNames()
                    }
                }
                LaunchedEffect(state.notice) {
                    val notice = state.notice ?: return@LaunchedEffect
                    snackbar.showSnackbar(notice)
                    viewModel.consumeNotice()
                }
                BackHandler(enabled = tab != Tab.PAIR && !state.pairingActive) {
                    viewModel.ensurePairingSession()
                    tab = Tab.PAIR
                }
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    snackbarHost = { SnackbarHost(snackbar) },
                    topBar = {
                        val host = Uri.parse(state.settings.hassUrl.trim()).host
                        val showHost = tab == Tab.PAIR && state.connectionVerified && host != null
                        TopAppBar(
                            expandedHeight = if (showHost) 76.dp else TopAppBarDefaults.TopAppBarExpandedHeight,
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = bar.container, titleContentColor = bar.content, actionIconContentColor = bar.content),
                            title = {
                                Column {
                                    Text(if (tab == Tab.PAIR) "RE-LSC" else tab.label)
                                    if (showHost) Text("Home Assistant · $host", style = MaterialTheme.typography.bodyMedium, color = bar.subtitle)
                                }
                            },
                            actions = {
                                if (tab == Tab.DEVICES) {
                                    IconButton(onClick = myDevicesViewModel::refreshManually, enabled = !devicesState.refreshing) {
                                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh devices")
                                    }
                                }
                            }
                        )
                    },
                    bottomBar = {
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                            Tab.entries.forEach { entry ->
                                NavigationBarItem(
                                    selected = tab == entry,
                                    enabled = !state.pairingActive || entry == tab,
                                    onClick = {
                                        if (entry == Tab.DEVICES && tab != Tab.DEVICES) myDevicesViewModel.refresh()
                                        if (entry == Tab.SETTINGS && tab != Tab.SETTINGS) myDevicesViewModel.reloadSavedAccount()
                                        if (entry == Tab.PAIR && tab != Tab.PAIR) viewModel.ensurePairingSession()
                                        tab = entry
                                    },
                                    icon = { Icon(entry.icon, contentDescription = null) },
                                    label = { Text(entry.label) }
                                )
                            }
                        }
                    }
                ) { padding ->
                    when (tab) {
                        Tab.PAIR -> PairScreen(
                            state = state,
                            viewModel = viewModel,
                            onOpenWifiSettings = { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
                            onAccountChanged = myDevicesViewModel::refresh,
                            padding = padding
                        )
                        Tab.DEVICES -> DevicesScreen(
                            viewModel = myDevicesViewModel,
                            configureEnabled = !state.pairingActive,
                            onConfigureDevice = { account, device ->
                                viewModel.openDeviceSetup(device.activated, device.capabilities, account.account)
                            },
                            padding = padding
                        )
                        Tab.SETTINGS -> SettingsScreen(state, viewModel, myDevicesViewModel, padding)
                    }
                }
                if (state.deviceScreenOpen) {
                    DeviceScreen(
                        state,
                        viewModel,
                        onOpenSettings = { viewModel.closeDeviceScreen(); myDevicesViewModel.reloadSavedAccount(); tab = Tab.SETTINGS },
                        onRename = { name, entityIds -> viewModel.renameDevice(name, entityIds, myDevicesViewModel::refresh) },
                        onUnpair = { unpairFromHomeAssistant = true; pendingUnpair = true }
                    )
                }
                AccountUpgradeDialog(state, viewModel, onAccountChanged = myDevicesViewModel::refresh)
                InstallIntegrationsDialog(state, viewModel)
                state.namingDevice?.let { device ->
                    // The list may already hold this device under the name Tuya gave it.
                    val taken = (devicesState.account?.devices.orEmpty().associate { it.deviceId to it.name } + state.sessionDeviceNames)
                        .filterKeys { it != device.deviceId }.values
                    DeviceNameDialog(
                        nextDeviceName(device.name, taken), taken, state.savingDeviceName, state.deviceNameError,
                        viewModel::nameNewDevice, viewModel::keepDeviceName
                    )
                }
                if (pendingUnpair) {
                    val device = checkNotNull(state.activatedDevice) { "Unpair without an open device" }
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { pendingUnpair = false },
                        title = { Text("Unpair device?") },
                        text = {
                            Column {
                                Text("${device.name} will be removed from its Tuya account. A factory reset may be needed before pairing again.")
                                com.emi.tuyeasie.ui.CheckRow("Also remove it from Home Assistant", unpairFromHomeAssistant) { unpairFromHomeAssistant = !unpairFromHomeAssistant }
                            }
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = {
                                pendingUnpair = false
                                val owner = viewModel.deviceOwner()
                                viewModel.closeDeviceScreen()
                                tab = Tab.DEVICES
                                myDevicesViewModel.requestUnpair(owner, device.deviceId, device.name)
                                if (!unpairFromHomeAssistant) myDevicesViewModel.toggleUnpairHomeAssistant()
                                myDevicesViewModel.confirm()
                            }) { Text("Unpair") }
                        },
                        dismissButton = { androidx.compose.material3.TextButton(onClick = { pendingUnpair = false }) { Text("Cancel") } }
                    )
                }
                if (!state.pairingActive) {
                    UpdateDialog(
                        state = updateState,
                        onDownload = updateViewModel::startDownload,
                        onInstall = updateViewModel::triggerInstall,
                        onDismiss = updateViewModel::dismiss
                    )
                }
            }
        }
    }

    private fun installApk(apkFile: File) {
        if (packageManager.canRequestPackageInstalls()) {
            startActivity(updateViewModel.installIntent(apkFile))
        } else {
            installPermission.launch(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
    }

    private fun hasScanPermissions(): Boolean = requiredScanPermissions().all { permission ->
        checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun requiredScanPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
}
