package com.emi.tuyeasie.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.thingclips.smart.sdk.bean.DeviceBean
import com.emi.tuyeasie.data.AccountSwitchOutcome
import com.emi.tuyeasie.data.ActivatedDevice
import com.emi.tuyeasie.data.AppSettings
import com.emi.tuyeasie.data.BleDeviceRepository
import com.emi.tuyeasie.data.AddressSource
import com.emi.tuyeasie.data.CameraOnvifException
import com.emi.tuyeasie.data.CameraOnvifRepository
import com.emi.tuyeasie.data.DeviceAddress
import com.emi.tuyeasie.data.DeviceAddressException
import com.emi.tuyeasie.data.DeviceAddressResolver
import com.emi.tuyeasie.data.DetectedStream
import com.emi.tuyeasie.data.DeviceCapabilities
import com.emi.tuyeasie.data.DeviceWifi
import com.emi.tuyeasie.data.CountryCodeProvider
import com.emi.tuyeasie.data.Credentials
import com.emi.tuyeasie.data.HaIntegrationOption
import com.emi.tuyeasie.data.HaEntryAssociation
import com.emi.tuyeasie.data.IntegrationKeys
import com.emi.tuyeasie.data.IntegrationStatus

import com.emi.tuyeasie.data.DiscoveredHomeAssistant
import com.emi.tuyeasie.data.HomeAssistantDiscovery
import com.emi.tuyeasie.data.HomeAssistantDiscoveryException
import com.emi.tuyeasie.data.HotspotRepository
import com.emi.tuyeasie.data.LanDiscoveryResult
import com.emi.tuyeasie.data.NearbyNetwork
import com.emi.tuyeasie.data.NetworkReport
import com.emi.tuyeasie.data.ManualDataPoint
import com.emi.tuyeasie.data.OnvifClient
import com.emi.tuyeasie.data.OnvifDiscovery
import com.emi.tuyeasie.data.OnvifException
import com.emi.tuyeasie.data.OnvifInfo
import com.emi.tuyeasie.data.OnvifRecord
import com.emi.tuyeasie.data.OpenPort
import com.emi.tuyeasie.data.PortScanner
import com.emi.tuyeasie.data.SecureSettingsStore
import com.emi.tuyeasie.data.TuyaAccount
import com.emi.tuyeasie.data.TuyaAccountKind
import com.emi.tuyeasie.data.TuyaActivationRepository
import com.emi.tuyeasie.data.TuyaBleDevice
import com.emi.tuyeasie.data.TuyaHotspot
import com.emi.tuyeasie.data.TuyaLanScanner
import com.emi.tuyeasie.data.TuyaLocalProfileOption
import com.emi.tuyeasie.data.TuyaAccountRepository
import com.emi.tuyeasie.data.clearSessionLocally
import com.emi.tuyeasie.data.deviceCapabilities
import com.emi.tuyeasie.data.isSessionExpiredError
import com.emi.tuyeasie.data.lastSignedInTuyaUid
import com.emi.tuyeasie.data.tuyaSdkLock
import com.emi.tuyeasie.data.TuyaSdkException
import com.emi.tuyeasie.hass.HomeAssistantClient
import com.emi.tuyeasie.hass.HomeAssistantError
import com.emi.tuyeasie.hass.HomeAssistantException
import com.emi.tuyeasie.hass.HomeAssistantProtocol
import com.emi.tuyeasie.hass.IntegrationStore
import com.emi.tuyeasie.hass.TuyaLocalProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

enum class PairStage { SETUP, NEARBY, PAIRING }
enum class SetupStep { WIFI, HOME_ASSISTANT, TUYA_ACCOUNT }
enum class UpgradeAccountMode { EXISTING, NEW }
enum class HotspotStatus { IDLE, PREPARING, READY, SCANNING, CONNECTING, CONNECTED, ERROR }
enum class ActivationStatus { IDLE, ACTIVATING, IMPORTING, FAILED, COMPLETE }
enum class OnvifStatus { IDLE, CONFIGURING, FAILED, COMPLETE }
enum class ScanStatus { IDLE, SCANNING }

private const val UNVERIFIED_ONVIF_MESSAGE = "ONVIF setup has not been verified for this device."
private const val NETWORK_SCAN_SETTLE_MILLIS = 4_000L
const val MANUAL_PAIRING_KEY = "manual"

data class OnboardingUiState(
    val isLoading: Boolean = true,
    val stage: PairStage = PairStage.SETUP,
    val setupStep: SetupStep = SetupStep.WIFI,
    val wifiError: String? = null,
    val showTuyaAccountPrompt: Boolean = false,
    val setupTuyaEmail: String = "",
    val setupTuyaPassword: String = "",
    val setupTuyaSigningIn: Boolean = false,
    val setupTuyaError: String? = null,
    val pairingKey: String? = null,
    val pairingName: String? = null,
    val pairingBluetooth: Boolean = false,
    val deviceScreenOpen: Boolean = false,
    val notice: String? = null,
    // The one change to a device, its Home Assistant entries or Home Assistant itself that is running. Survives
    // leaving the device screen, so a change finishes in the background and nothing else starts until it does.
    val mutation: DeviceMutation? = null,
    // A device that just paired and waits for its name before anything is set up for it.
    val namingDevice: ActivatedDevice? = null,
    val savingDeviceName: Boolean = false,
    val deviceNameError: String? = null,
    // Names given since the last Devices refresh, keyed by deviceId so renames/re-pairs replace them.
    val sessionDeviceNames: Map<String, String> = emptyMap(),
    // Null until checked, and for a device with no open port to try.
    val online: Boolean? = null,
    val settings: AppSettings = AppSettings(),
    val testingConnection: Boolean = false,
    val connectionVerified: Boolean = false,
    val connectionError: String? = null,
    val permissionRequestVersion: Long = 0,
    val hotspots: List<TuyaHotspot> = emptyList(),
    val bleDevices: List<TuyaBleDevice> = emptyList(),
    val hotspotStatus: HotspotStatus = HotspotStatus.IDLE,
    val activationReady: Boolean = false,
    val hotspotMessage: String? = null,
    val hotspotError: String? = null,
    val guestSessionExpired: Boolean = false,
    val networks: List<NearbyNetwork> = emptyList(),
    val networksError: String? = null,
    val locationOff: Boolean = false,
    val discoveringHomeAssistant: Boolean = false,
    // Null until a discovery has finished, so "none found" is distinct from "not searched yet".
    val discoveredHomeAssistants: List<DiscoveredHomeAssistant>? = null,
    val homeAssistantDiscoveryError: String? = null,
    val activationStatus: ActivationStatus = ActivationStatus.IDLE,
    val activationProgress: String? = null,
    val activationError: String? = null,
    val activatedDevice: ActivatedDevice? = null,
    val showLocalKey: Boolean = false,
    val upgradeDialogOpen: Boolean = false,
    val upgradeHasGuest: Boolean = false,
    val upgradeForStrongBindDevice: Boolean = false,
    val upgradeMode: UpgradeAccountMode = UpgradeAccountMode.EXISTING,
    val upgradeEmail: String = "",
    val upgradePassword: String = "",
    val upgradeVerificationCode: String = "",
    val upgradeCodeSent: Boolean = false,
    val sendingUpgradeCode: Boolean = false,
    val upgradingAccount: Boolean = false,
    val upgradeProgress: String? = null,
    val upgradeError: String? = null,
    val crossRegionConflict: AccountSwitchOutcome.CrossRegionConflict? = null,
    val onvifStatus: OnvifStatus = OnvifStatus.IDLE,
    val onvifError: String? = null,
    val onvifProgress: String? = null,
    val onvifRecord: OnvifRecord? = null,
    val showOnvifPassword: Boolean = false,
    val capabilities: DeviceCapabilities? = null,
    val integrationOptions: List<HaIntegrationOption> = emptyList(),
    // The config-flow handlers Home Assistant had at the last scan; null when it was not asked.
    val homeAssistantHandlers: Set<String>? = null,
    val installOffer: InstallOffer? = null,
    val installProgress: String? = null,
    val installError: String? = null,
    val manualDataPoints: Map<String, ManualDataPoint> = emptyMap(),
    val dataPointsError: String? = null,
    // Null until the device has answered, and for one that cannot be asked: no Wi-Fi switching, or offline in the cloud.
    val deviceWifi: DeviceWifi? = null,
    val deviceWifiError: String? = null,
    val scanStatus: ScanStatus = ScanStatus.IDLE,
    val scanProgress: String? = null,
    val scanFraction: Float? = null,
    val scanError: String? = null,
    val networkReport: NetworkReport? = null,
    /** The host each added entry connects to, as read from Home Assistant, by integration key. Local Tuya is absent. */
    val homeAssistantHosts: Map<String, String> = emptyMap()
) {
    /**
     * The old host of every added entry that still connects elsewhere while the device answers at its current IP, by
     * integration key.
     */
    val staleHosts: Map<String, String>
        get() {
            val ip = networkReport?.ip ?: return emptyMap()
            if (online != true) return emptyMap()
            val added = integrationOptions.filter { it.status == IntegrationStatus.ADDED }.map { it.key }.toSet()
            return homeAssistantHosts.filter { (key, host) -> key in added && host != ip }
        }

    /** The running change's label for this row, or null when the row is not the one changing. */
    fun mutationFor(deviceId: String, integrationKey: String): DeviceMutation? =
        mutation?.takeIf { it.deviceId == deviceId && it.integrationKey == integrationKey }

    /** Derived from the saved Tuya Local profiles, so it survives leaving and reopening the device. */
    val tuyaRecommendation: TuyaRecommendation?
        get() {
            val report = networkReport ?: return null
            if (!settings.homeAssistantConfigured || report.openPorts.none { it.port == TUYA_LOCAL_PORT }) return null
            return recommendTuyaIntegration(checkNotNull(capabilities) { "A device report without capabilities" }, report.tuyaLocalProfiles)
        }

    /** Tuya integrations this device can use that are not installed in Home Assistant. */
    val missingTuyaIntegrations: List<String>
        get() {
            val report = networkReport ?: return emptyList()
            val handlers = homeAssistantHandlers ?: return emptyList()
            val caps = checkNotNull(capabilities) { "A device report without capabilities" }
            if (!settings.homeAssistantConfigured || !caps.supportsTuyaLocal || report.openPorts.none { it.port == TUYA_LOCAL_PORT }) return emptyList()
            val present = integrationOptions.mapTo(mutableSetOf()) { it.key }
            return TUYA_INTEGRATION_LABELS.keys.filter { it !in handlers && it !in present }
        }

    val pairingActive: Boolean
        get() = stage == PairStage.PAIRING || hotspotStatus == HotspotStatus.CONNECTING ||
            activationStatus == ActivationStatus.ACTIVATING || activationStatus == ActivationStatus.IMPORTING ||
            upgradingAccount || sendingUpgradeCode || namingDevice != null

    val busy: Boolean
        get() = activationStatus == ActivationStatus.ACTIVATING || testingConnection || setupTuyaSigningIn ||
            upgradingAccount || sendingUpgradeCode || onvifStatus == OnvifStatus.CONFIGURING || mutation != null
}

/**
 * A running change. [integrationKey] names the Home Assistant row it belongs to, or is null for a device-wide change
 * such as a rename. [progress] is what the change is doing right now.
 */
data class DeviceMutation(val deviceId: String, val integrationKey: String?, val progress: String)

/** A Tuya integration Home Assistant lacks, and the store available to install it (or null if none). */
data class InstallOffer(val key: String, val store: IntegrationStore?)

private fun OnboardingUiState.withoutDeviceState() = copy(
    homeAssistantHandlers = null,
    integrationOptions = emptyList(),
    online = null,
    manualDataPoints = emptyMap(),
    dataPointsError = null,
    deviceWifi = null,
    deviceWifiError = null,
    onvifProgress = null,
    onvifStatus = OnvifStatus.IDLE,
    onvifError = null,
    onvifRecord = null,
    showOnvifPassword = false,
    networkReport = null,
    homeAssistantHosts = emptyMap(),
    scanStatus = ScanStatus.IDLE,
    scanProgress = null,
    scanFraction = null,
    scanError = null
)

class OnboardingViewModel(application: Application) : AndroidViewModel(application) {
    private val store by lazy { SecureSettingsStore(application) }
    private val homeAssistantClient by lazy { HomeAssistantClient(store) }
    private val activationRepository by lazy { TuyaActivationRepository(application, store) }
    private val hotspotRepository = HotspotRepository(application)
    private val bleRepository = BleDeviceRepository()
    private val onvifRepository = CameraOnvifRepository(application)
    private val accountRepository by lazy { TuyaAccountRepository(application, store) }
    private val addressResolver = DeviceAddressResolver(application)
    private val sdkLock = tuyaSdkLock
    // Prevents scan-time probeTuyaLocal and user-initiated addTuyaLocal from opening two HA flows for the same device.
    private val tuyaLocalFlowLock = kotlinx.coroutines.sync.Mutex()
    // Integration rows are read, changed and written back from several coroutines; each read-write pair holds this.
    private val optionsLock = kotlinx.coroutines.sync.Mutex()
    private var prepareJob: Job? = null
    private var scanJob: Job? = null
    private var pairingAccount: TuyaAccount? = null
    // Pairing re-prepares with the generated account as soon as a device is imported, while that device stays open.
    private var deviceAccount: TuyaAccount? = null
    private val _uiState = kotlinx.coroutines.flow.MutableStateFlow(OnboardingUiState())
    private val importGeneration = AtomicLong(0)
    private val scanGeneration = AtomicLong(0)
    private var pendingUpgradeDevice: TuyaBleDevice? = null
    private var pendingAfterReady: ((TuyaAccount) -> Unit)? = null
    private var pendingLookupUuid: String? = null
    private var wifiScanPending = false
    private var bleScanPending = false
    private var bluetoothOffDuringScan = false
    private var wifiScanError: String? = null
    val uiState: kotlinx.coroutines.flow.StateFlow<OnboardingUiState> = _uiState

    init {
        activationRepository.listener = object : TuyaActivationRepository.Listener {
            override fun onProgress(message: String) {
                update {
                    copy(
                        activationProgress = message,
                        hotspotMessage = if (stage == PairStage.NEARBY) message else hotspotMessage
                    )
                }
            }

            override fun onReady(account: TuyaAccount) {
                pairingAccount = account
                accountRepository.recordDataCenter(account)
                val action = pendingAfterReady
                if (action != null) {
                    pendingAfterReady = null
                    action(account)
                    return
                }
                update {
                    copy(
                        hotspotStatus = HotspotStatus.READY,
                        activationReady = true,
                        hotspotMessage = "Activation is ready. Select your device hotspot.",
                        hotspotError = null,
                        guestSessionExpired = false,
                        activationError = null
                    )
                }
                requestDeviceScan()
            }

            override fun onActivationStep(step: String) {
                update { copy(activationProgress = "Activating with Tuya AP mode: $step") }
            }

            override fun onActivated(device: DeviceBean) {
                hotspotRepository.disconnect()
                update { copy(activationReady = false) }
                val deviceId = checkNotNull(device.devId) { "Activated Tuya device has no devId" }
                val localKey = checkNotNull(device.localKey) { "Activated Tuya device $deviceId has no localKey" }
                val activated = ActivatedDevice(
                    deviceId = deviceId,
                    localKey = localKey,
                    name = device.name.orEmpty(),
                    productId = device.productId.orEmpty(),
                    // DeviceBean leaves `category` empty for cameras; `deviceCategory` carries the code (e.g. "sp").
                    category = device.deviceCategory,
                    ip = device.ip,
                    iconUrl = device.iconUrl
                )
                store.saveCapabilities(device.devId, deviceCapabilities(device))
                deviceAccount = pairingAccount
                update { copy(namingDevice = activated, deviceNameError = null, activationProgress = "Paired. Waiting for a name…") }
            }

            override fun onFailure(stage: String, code: String, message: String) {
                pendingUpgradeDevice = null
                pendingAfterReady = null
                val sanitized = sanitizeError(message, current.settings, current.activatedDevice, *accountSecrets())
                val detail = if (sanitized.contains("timeout", ignoreCase = true) ||
                    sanitized.contains("timed out", ignoreCase = true) ||
                    code.contains("timeout", ignoreCase = true)
                ) {
                    "Activation timed out. Keep the device in AP mode and try again."
                } else {
                    "$stage failed ($code): $sanitized"
                }
                if (current.stage == PairStage.PAIRING) {
                    hotspotRepository.disconnect()
                    update {
                        copy(
                            upgradingAccount = false,
                            activationStatus = ActivationStatus.FAILED,
                            activationError = detail,
                            activationProgress = null
                        )
                    }
                } else {
                    val guestExpired = store.loadTuyaAccount()?.kind == TuyaAccountKind.TEMPORARY && isSessionExpiredError(code)
                    update {
                        copy(
                            upgradingAccount = false,
                            hotspotStatus = HotspotStatus.ERROR,
                            activationReady = false,
                            hotspotError = if (guestExpired) {
                                "Temporary Tuya session expired ($code). Start a new temporary account to pair devices."
                            } else {
                                detail
                            },
                            guestSessionExpired = guestExpired,
                            hotspotMessage = null
                        )
                    }
                }
            }
        }
        hotspotRepository.listener = object : HotspotRepository.Listener {
            override fun onScanResults(hotspots: List<TuyaHotspot>) {
                wifiScanPending = false
                update { copy(hotspots = hotspots) }
                finishScanIfDone()
            }

            override fun onScanFailed(message: String) {
                wifiScanPending = false
                wifiScanError = message
                finishScanIfDone()
            }

            override fun onConnected(ssid: String) {
                update {
                    copy(
                        stage = PairStage.PAIRING,
                        hotspotStatus = HotspotStatus.CONNECTED,
                        hotspotMessage = "Connected to $ssid",
                        activationStatus = ActivationStatus.ACTIVATING,
                        activationError = null
                    )
                }
                activationRepository.startActivation(current.settings)
                hotspotRepository.onActivationStarted()
            }

            override fun onConnectionFailed(message: String) {
                activationRepository.stopActivation()
                if (current.stage == PairStage.PAIRING) {
                    update {
                        copy(
                            activationStatus = ActivationStatus.FAILED,
                            activationError = message,
                            activationProgress = null
                        )
                    }
                } else {
                    update {
                        copy(
                            pairingKey = null,
                            pairingName = null,
                            hotspotStatus = HotspotStatus.ERROR,
                            hotspotError = message,
                            hotspotMessage = null
                        )
                    }
                }
            }
        }
        bleRepository.listener = object : BleDeviceRepository.Listener {
            override fun onDeviceFound(device: TuyaBleDevice) {
                update {
                    val known = bleDevices.any { it.uuid == device.uuid }
                    copy(
                        bleDevices = if (known) bleDevices.map {
                            if (it.uuid == device.uuid) it.copy(rssi = device.rssi) else it
                        } else bleDevices + device
                    )
                }
            }

            override fun onProductInfo(uuid: String, name: String, bindLevel: Int) {
                update {
                    copy(bleDevices = bleDevices.map {
                        if (it.uuid == uuid) it.copy(productName = name, bindLevel = bindLevel) else it
                    })
                }
                val lookup = pendingLookupUuid == uuid
                if (lookup) pendingLookupUuid = null
                if (lookup && current.stage == PairStage.NEARBY) {
                    routeBleDevice(current.bleDevices.single { it.uuid == uuid })
                }
            }

            override fun onProductInfoFailed(uuid: String, code: String, message: String) {
                if (pendingLookupUuid == uuid) {
                    pendingLookupUuid = null
                    update {
                        copy(
                            pairingKey = null,
                            pairingName = null,
                            hotspotStatus = HotspotStatus.ERROR,
                            hotspotMessage = null
                        )
                    }
                }
                update { copy(hotspotError = "Device lookup failed for $uuid ($code): $message") }
            }

            override fun onScanFinished() {
                bleScanPending = false
                finishScanIfDone()
            }
        }
        viewModelScope.launch {
            val settings = withContext(Dispatchers.IO) { store.loadSettings() }
            val setupDone = withContext(Dispatchers.IO) { store.isSetupCompleted() }
            update { copy(isLoading = false, settings = settings) }
            // A completed setup goes straight to pairing, once Home Assistant answers when one is set.
            if (setupDone && validateSettings(settings) == null) testConnection(fromSetup = false)
        }
    }

    fun discoverHomeAssistant() {
        check(!current.discoveringHomeAssistant) { "Home Assistant discovery is already running" }
        update { copy(discoveringHomeAssistant = true, discoveredHomeAssistants = null, homeAssistantDiscoveryError = null) }
        viewModelScope.launch {
            try {
                val found = HomeAssistantDiscovery.discover(getApplication<Application>())
                update { copy(discoveredHomeAssistants = found) }
                if (found.size == 1 && current.settings.hassUrl.isBlank()) updateHassUrl(found.single().url)
            } catch (e: HomeAssistantDiscoveryException) {
                update { copy(homeAssistantDiscoveryError = e.message) }
            } finally {
                update { copy(discoveringHomeAssistant = false) }
            }
        }
    }

    fun updateHassUrl(value: String) = update {
        copy(
            settings = settings.copy(hassUrl = value),
            connectionVerified = false,
            connectionError = null
        )
    }

    fun updateAdminToken(value: String) = update {
        copy(
            settings = settings.copy(adminToken = value),
            connectionVerified = false,
            connectionError = null
        )
    }

    fun updateHomeWifiSsid(value: String) = update {
        copy(settings = settings.copy(homeWifiSsid = value), wifiError = null, connectionError = null)
    }

    fun updateHomeWifiPassword(value: String) = update {
        copy(settings = settings.copy(homeWifiPassword = value), connectionError = null)
    }

    fun saveWifi() {
        val settings = current.settings
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.saveSettings(settings) }
            update { copy(notice = "Home Wi-Fi saved.") }
        }
    }

    fun refreshNetworks(userInitiated: Boolean = false) {
        if (!hasScanPermissions()) {
            // After a denial the message stays until the user taps refresh, which asks again.
            if (userInitiated || current.networksError == null) {
                update { copy(networksError = null, permissionRequestVersion = permissionRequestVersion + 1) }
            }
            return
        }
        if (!hotspotRepository.isLocationEnabled()) {
            update { copy(networks = emptyList(), networksError = null, locationOff = true) }
            return
        }
        update { copy(networksError = null, locationOff = false) }
        hotspotRepository.requestNearbyScan()
        viewModelScope.launch {
            // Give the scan a moment to land; the cached list is shown immediately either way.
            update { copy(networks = hotspotRepository.readNearbyNetworks()) }
            delay(NETWORK_SCAN_SETTLE_MILLIS)
            update { copy(networks = hotspotRepository.readNearbyNetworks()) }
        }
    }

    fun toggleLocalKeyVisibility() = update { copy(showLocalKey = !showLocalKey) }

    fun clearSessionDeviceNames() = update { copy(sessionDeviceNames = emptyMap()) }

    /** Picks up the settings and accounts an import just wrote to storage. */
    fun reloadSettings() {
        check(!current.busy) { "Settings cannot be reloaded while the app is busy" }
        viewModelScope.launch {
            val settings = withContext(Dispatchers.IO) { store.loadSettings() }
            update { copy(settings = settings, showTuyaAccountPrompt = false, sessionDeviceNames = emptyMap()) }
            if (current.stage == PairStage.NEARBY) {
                enterNearby()
            } else if (store.isSetupCompleted() && validateSettings(settings) == null) {
                testConnection(fromSetup = false)
            }
        }
    }

    fun continueFromWifi() {
        val settings = normalizedSettings()
        if (settings.homeWifiSsid.isBlank()) {
            update { copy(wifiError = "Choose the 2.4 GHz Wi-Fi network your devices should join.") }
            return
        }
        // RE-LSC: no email, Tuya account, or Home Assistant is required. Save the Wi-Fi and start guest pairing.
        update {
            copy(
                settings = settings,
                wifiError = null,
                connectionError = null,
                showTuyaAccountPrompt = false,
                connectionVerified = false
            )
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                store.saveSettings(settings)
                store.markSetupCompleted()
            }
            enterNearby()
        }
    }

    fun backToWifi() = update { copy(setupStep = SetupStep.WIFI, connectionError = null) }

    fun backToHomeAssistant() = update { copy(setupStep = SetupStep.HOME_ASSISTANT, setupTuyaError = null) }

    fun dismissTuyaAccountPrompt() = update { copy(showTuyaAccountPrompt = false) }

    fun chooseNoTuyaAccount() {
        update { copy(showTuyaAccountPrompt = false) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.markSetupCompleted() }
            enterNearby()
        }
    }

    fun chooseYesTuyaAccount() = update {
        copy(
            showTuyaAccountPrompt = false,
            setupStep = SetupStep.TUYA_ACCOUNT,
            setupTuyaEmail = "",
            setupTuyaPassword = "",
            setupTuyaError = null
        )
    }

    fun updateSetupTuyaEmail(value: String) = update { copy(setupTuyaEmail = value, setupTuyaError = null) }

    fun updateSetupTuyaPassword(value: String) = update { copy(setupTuyaPassword = value, setupTuyaError = null) }

    fun skipSetupTuyaAccount() {
        if (current.setupTuyaSigningIn) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.markSetupCompleted() }
            enterNearby()
        }
    }

    fun signInSetupTuyaAccount(onSignedIn: () -> Unit) {
        if (current.setupTuyaSigningIn) return
        val email = current.setupTuyaEmail.trim()
        val password = current.setupTuyaPassword
        if (!email.contains("@") || password.isBlank()) {
            update { copy(setupTuyaError = "Enter an email address and password.") }
            return
        }
        update { copy(setupTuyaSigningIn = true, setupTuyaError = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    sdkLock.withLock { accountRepository.signInInitialAccount(email, password) }
                    store.markSetupCompleted()
                }
            } catch (e: TuyaSdkException) {
                update {
                    copy(
                        setupTuyaSigningIn = false,
                        setupTuyaError = sanitizeError(checkNotNull(e.message), settings, activatedDevice, password, *accountSecrets())
                    )
                }
                return@launch
            }
            update { copy(setupTuyaSigningIn = false, setupTuyaEmail = "", setupTuyaPassword = "") }
            onSignedIn()
            enterNearby()
        }
    }

    fun testConnection(fromSetup: Boolean = current.stage == PairStage.SETUP) {
        val settings = normalizedSettings()
        val validationError = validateSettings(settings)
        if (validationError != null) {
            update { copy(connectionError = validationError) }
            return
        }
        if (!settings.homeAssistantConfigured) {
            update { copy(settings = settings, connectionVerified = false, connectionError = null) }
            viewModelScope.launch {
                withContext(Dispatchers.IO) { store.saveSettings(settings) }
                if (current.stage == PairStage.SETUP) {
                    if (fromSetup) update { copy(showTuyaAccountPrompt = true) } else enterNearby()
                }
            }
            return
        }
        update {
            copy(
                settings = settings,
                testingConnection = true,
                connectionVerified = false,
                connectionError = null
            )
        }
        viewModelScope.launch {
            try {
                val connected = withContext(Dispatchers.IO) {
                    store.saveSettings(settings)
                    homeAssistantClient.testConnection()
                }
                if (!connected) {
                    throw HomeAssistantException(
                        HomeAssistantError.CONNECTION_FAILED,
                        "Home Assistant could not verify the connection."
                    )
                }
                update {
                    copy(
                        connectionVerified = true,
                        connectionError = null
                    )
                }
                if (current.stage == PairStage.SETUP) {
                    if (fromSetup) update { copy(showTuyaAccountPrompt = true) } else enterNearby()
                }
            } catch (exception: HomeAssistantException) {
                update {
                    copy(
                        connectionVerified = false,
                        connectionError = homeAssistantMessage(exception, settings)
                    )
                }
            } finally {
                update { copy(testingConnection = false) }
            }
        }
    }

    private fun enterNearby() {
        update {
            copy(
                stage = PairStage.NEARBY,
                activationReady = false,
                hotspotStatus = HotspotStatus.PREPARING,
                hotspotMessage = "Preparing secure Tuya activation…",
                hotspotError = null
            )
        }
        prepareActivation()
    }

    fun prepareActivation() {
        pendingUpgradeDevice = null
        pendingAfterReady = null
        pendingLookupUuid = null
        bleRepository.stop()
        update {
            copy(
                upgradingAccount = false,
                hotspots = emptyList(),
                bleDevices = emptyList(),
                hotspotStatus = HotspotStatus.PREPARING,
                activationReady = false,
                hotspotMessage = "Preparing secure Tuya activation…",
                hotspotError = null,
                guestSessionExpired = false
            )
        }
        pairingAccount = null
        runPrepare()
    }

    /** Deletes an expired guest temporary account and creates a fresh one. */
    fun resetTemporaryAccount() {
        if (!current.guestSessionExpired) return
        update {
            copy(
                guestSessionExpired = false,
                sessionDeviceNames = emptyMap(),
                hotspotStatus = HotspotStatus.PREPARING,
                activationReady = false,
                hotspotMessage = "Creating a new temporary Tuya account…",
                hotspotError = null
            )
        }
        viewModelScope.launch {
            sdkLock.withLock {
                clearSessionLocally()
                withContext(Dispatchers.IO) { store.deleteTuyaAccount() }
            }
            prepareActivation()
        }
    }

    /** Restores the pairing account's SDK session when returning to Pair after another tab signed into a different account. */
    fun ensurePairingSession() {
        val account = pairingAccount ?: return
        if (current.stage != PairStage.NEARBY || current.pairingActive || !current.activationReady) return
        val savedUid = store.loadTuyaAccount()?.account?.uid
        if (lastSignedInTuyaUid == account.uid && savedUid == account.uid) return
        prepareActivation()
    }

    private fun runPrepare() {
        prepareJob?.cancel()
        prepareJob = viewModelScope.launch {
            sdkLock.withLock { activationRepository.prepareSuspended() }
        }
    }

    fun requestDeviceScan() {
        if (!hasScanPermissions()) {
            update { copy(permissionRequestVersion = permissionRequestVersion + 1) }
            return
        }
        scanDevices()
    }

    fun onPermissionRequestConsumed() = update { copy(permissionRequestVersion = 0) }

    fun onScanPermissionsResult(granted: Boolean) {
        if (granted) {
            refreshNetworks()
            if (current.stage == PairStage.NEARBY && current.activationReady) scanDevices()
        } else if (current.stage != PairStage.NEARBY) {
            update {
                copy(networksError = "Permission denied. Allow Location and Nearby devices to list nearby Wi-Fi networks, then tap refresh.")
            }
        } else {
            val message = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "Permission denied. Allow Location and Nearby devices to discover the Tuya device."
            } else {
                "Permission denied. Allow Location access to discover the Tuya device."
            }
            update {
                copy(
                    hotspotStatus = HotspotStatus.ERROR,
                    hotspotError = message,
                    hotspotMessage = null
                )
            }
        }
    }

    fun connectToBleDevice(uuid: String) {
        // A tap while a lookup or account dialog is in flight is a double-tap, not an error.
        if (pendingLookupUuid != null || current.upgradeDialogOpen || current.upgradingAccount) return
        check(current.activationReady) { "Activation is not ready" }
        val device = current.bleDevices.single { it.uuid == uuid }
        if (device.productName == null) {
            pendingLookupUuid = uuid
            update {
                copy(
                    pairingKey = uuid,
                    pairingName = "Bluetooth device",
                    pairingBluetooth = true,
                    hotspotStatus = HotspotStatus.CONNECTING,
                    hotspotMessage = "Looking up device information…",
                    hotspotError = null
                )
            }
            return
        }
        routeBleDevice(device)
    }

    private fun routeBleDevice(device: TuyaBleDevice) {
        bleRepository.stop()
        bleScanPending = false
        val saved = store.loadTuyaAccount()
        if (device.requiresRegisteredAccount && saved?.kind != TuyaAccountKind.USER) {
            pendingUpgradeDevice = device
            update {
                copy(
                    pairingKey = null,
                    pairingName = null,
                    hotspotStatus = HotspotStatus.READY,
                    upgradeDialogOpen = true,
                    upgradeHasGuest = saved?.kind == TuyaAccountKind.TEMPORARY,
                    upgradeForStrongBindDevice = true,
                    upgradeMode = UpgradeAccountMode.EXISTING,
                    upgradeEmail = "",
                    upgradePassword = "",
                    upgradeVerificationCode = "",
                    upgradeCodeSent = false,
                    sendingUpgradeCode = false,
                    upgradingAccount = false,
                    upgradeProgress = null,
                    upgradeError = null,
                    crossRegionConflict = null
                )
            }
            return
        }
        startBleActivation(device)
    }

    /** Opens the account upgrade/sign-in dialog from Settings. */
    fun openAccountUpgradeDialog() {
        val saved = store.loadTuyaAccount()
        check(saved?.kind != TuyaAccountKind.USER) { "A registered user account is already saved" }
        pendingUpgradeDevice = null
        update {
            copy(
                upgradeDialogOpen = true,
                upgradeHasGuest = saved?.kind == TuyaAccountKind.TEMPORARY,
                upgradeForStrongBindDevice = false,
                upgradeMode = UpgradeAccountMode.EXISTING,
                upgradeEmail = "",
                upgradePassword = "",
                upgradeVerificationCode = "",
                upgradeCodeSent = false,
                sendingUpgradeCode = false,
                upgradingAccount = false,
                upgradeProgress = null,
                upgradeError = null,
                crossRegionConflict = null
            )
        }
    }

    fun updateUpgradeEmail(value: String) = update {
        copy(upgradeEmail = value, upgradeCodeSent = false, upgradeError = null, crossRegionConflict = null)
    }

    fun updateUpgradeMode(value: UpgradeAccountMode) = update {
        copy(upgradeMode = value, upgradeError = null, crossRegionConflict = null)
    }

    fun updateUpgradePassword(value: String) = update {
        copy(upgradePassword = value, upgradeError = null, crossRegionConflict = null)
    }

    fun updateUpgradeVerificationCode(value: String) = update {
        copy(upgradeVerificationCode = value, upgradeError = null)
    }

    fun sendUpgradeVerificationCode() {
        if (current.upgradingAccount || current.sendingUpgradeCode) return
        val email = current.upgradeEmail.trim()
        if (!email.contains("@")) {
            update { copy(upgradeError = "Enter an email address first.") }
            return
        }
        update { copy(sendingUpgradeCode = true, upgradeError = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    sdkLock.withLock { accountRepository.sendGuestUpgradeCode(email) }
                }
            } catch (e: TuyaSdkException) {
                update {
                    copy(
                        sendingUpgradeCode = false,
                        upgradeError = sanitizeError(checkNotNull(e.message), settings, activatedDevice, *accountSecrets())
                    )
                }
                return@launch
            }
            update { copy(sendingUpgradeCode = false, upgradeCodeSent = true) }
        }
    }

    fun switchToCreateNewAccountFromConflict() = update {
        copy(
            crossRegionConflict = null,
            upgradeMode = UpgradeAccountMode.NEW,
            upgradeCodeSent = false,
            upgradeVerificationCode = "",
            upgradeError = null
        )
    }

    fun dismissUpgradeDialog() {
        if (current.upgradingAccount || current.sendingUpgradeCode) return
        pendingUpgradeDevice = null
        update {
            copy(
                upgradeDialogOpen = false,
                upgradeEmail = "",
                upgradePassword = "",
                upgradeVerificationCode = "",
                upgradeCodeSent = false,
                upgradeProgress = null,
                upgradeError = null,
                crossRegionConflict = null
            )
        }
        if (current.stage == PairStage.NEARBY && (!current.activationReady || (pairingAccount != null && lastSignedInTuyaUid != pairingAccount?.uid))) {
            prepareActivation()
        }
    }

    fun confirmUpgradeAccount(onAccountChanged: () -> Unit, forceCrossRegion: Boolean = false) {
        if (current.upgradingAccount || current.sendingUpgradeCode) return
        val email = current.upgradeEmail.trim()
        val password = current.upgradePassword
        if (!email.contains("@") || password.isBlank()) {
            update { copy(upgradeError = "Enter an email address and password.") }
            return
        }
        if (current.upgradeMode == UpgradeAccountMode.NEW) {
            val code = current.upgradeVerificationCode.trim()
            if (code.isEmpty()) {
                update { copy(upgradeError = "Send and enter the verification code from your email.") }
                return
            }
            update { copy(upgradingAccount = true, upgradeProgress = "Upgrading your temporary account…", upgradeError = null) }
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        sdkLock.withLock { accountRepository.upgradeGuestToEmail(email, password, code) }
                    }
                } catch (e: TuyaSdkException) {
                    update {
                        copy(
                            upgradingAccount = false,
                            upgradeProgress = null,
                            upgradeError = sanitizeError(checkNotNull(e.message), settings, activatedDevice, password, *accountSecrets())
                        )
                    }
                    return@launch
                }
                finishAccountSwitch(onAccountChanged)
            }
            return
        }

        val progressText = if (forceCrossRegion) {
            "Switching to your existing account…"
        } else if (current.upgradeHasGuest) {
            "Signing in and checking devices to move…"
        } else {
            "Signing in…"
        }
        update { copy(upgradingAccount = true, upgradeProgress = progressText, upgradeError = null, crossRegionConflict = null) }
        viewModelScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    sdkLock.withLock { accountRepository.switchToExistingAccount(email, password, forceCrossRegion) }
                }
            } catch (e: TuyaSdkException) {
                update {
                    copy(
                        upgradingAccount = false,
                        upgradeProgress = null,
                        upgradeError = sanitizeError(checkNotNull(e.message), settings, activatedDevice, password, *accountSecrets())
                    )
                }
                return@launch
            }
            when (outcome) {
                is AccountSwitchOutcome.CrossRegionConflict -> update {
                    copy(upgradingAccount = false, upgradeProgress = null, crossRegionConflict = outcome)
                }
                is AccountSwitchOutcome.Switched -> finishAccountSwitch(onAccountChanged)
            }
        }
    }

    private fun finishAccountSwitch(onAccountChanged: () -> Unit) {
        val device = pendingUpgradeDevice
        pendingUpgradeDevice = null
        update {
            copy(
                upgradeDialogOpen = false,
                upgradeEmail = "",
                upgradePassword = "",
                upgradeVerificationCode = "",
                upgradeCodeSent = false,
                sendingUpgradeCode = false,
                upgradingAccount = false,
                upgradeProgress = null,
                upgradeError = null,
                crossRegionConflict = null,
                sessionDeviceNames = emptyMap()
            )
        }
        onAccountChanged()
        if (device != null && current.stage == PairStage.NEARBY) {
            pendingAfterReady = {
                update { copy(hotspotStatus = HotspotStatus.READY, activationReady = true) }
                startBleActivation(device)
            }
            update {
                copy(
                    activationReady = false,
                    hotspotStatus = HotspotStatus.PREPARING,
                    hotspotMessage = "Preparing pairing on your account…",
                    hotspotError = null
                )
            }
            runPrepare()
        } else if (current.stage == PairStage.NEARBY) {
            prepareActivation()
        }
    }

    private fun startBleActivation(device: TuyaBleDevice) {
        hotspotRepository.disconnect()
        update {
            copy(
                stage = PairStage.PAIRING,
                pairingKey = device.uuid,
                pairingName = checkNotNull(device.productName) { "Bluetooth device ${device.uuid} has no product name" },
                pairingBluetooth = true,
                activationStatus = ActivationStatus.ACTIVATING,
                activationError = null,
                activationProgress = "Activating over Bluetooth…"
            )
        }
        activationRepository.startBleActivation(current.settings, device)
    }

    fun connectToHotspot(ssid: String) {
        if (current.upgradingAccount) return
        check(current.activationReady) { "Activation is not ready" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Automatic hotspot connection requires Android 10"
        }
        require(ssid.isNotBlank()) { "Hotspot SSID is required" }
        update {
            copy(
                pairingKey = ssid,
                pairingName = ssid,
                pairingBluetooth = false,
                hotspotStatus = HotspotStatus.CONNECTING,
                hotspotMessage = "Connecting to $ssid. Android may ask you to confirm the connection.",
                hotspotError = null
            )
        }
        bleRepository.stop()
        hotspotRepository.connect(ssid)
    }

    fun startManualActivation() {
        if (current.upgradingAccount) return
        check(current.activationReady) { "Activation is not ready" }
        update {
            copy(
                stage = PairStage.PAIRING,
                pairingKey = MANUAL_PAIRING_KEY,
                pairingName = "Current Wi-Fi hotspot",
                pairingBluetooth = false,
                activationStatus = ActivationStatus.ACTIVATING,
                activationError = null,
                activationProgress = "Starting activation on the currently connected hotspot…"
            )
        }
        activationRepository.startActivation(current.settings)
    }

    fun retryActivation() {
        hotspotRepository.disconnect()
        update {
            copy(
                stage = PairStage.NEARBY,
                pairingKey = null,
                pairingName = null,
                hotspotStatus = HotspotStatus.PREPARING,
                activationReady = false,
                hotspotMessage = "Requesting a fresh activation token…",
                hotspotError = null,
                activationStatus = ActivationStatus.IDLE,
                activationError = null
            )
        }
        prepareActivation()
    }

    fun cancelActivation() {
        val failed = current.activationStatus == ActivationStatus.FAILED
        activationRepository.stopActivation()
        hotspotRepository.disconnect()
        update {
            copy(
                stage = PairStage.NEARBY,
                pairingKey = null,
                pairingName = null,
                hotspotStatus = HotspotStatus.READY,
                hotspotMessage = if (failed) "Activation failed. Tap your device to try again."
                else "Activation cancelled. Reconnect or try again.",
                activationStatus = ActivationStatus.IDLE,
                activationProgress = null,
                activationError = null
            )
        }
    }

    fun openDeviceSetup(device: ActivatedDevice, capabilities: DeviceCapabilities, account: TuyaAccount? = null) {
        deviceAccount = account

        store.saveCapabilities(device.deviceId, capabilities)
        val existing = store.loadOnvifRecord(device.deviceId)
        val options = store.loadIntegrationOptions(device.deviceId)
        update {
            copy(
                deviceScreenOpen = true,
                activatedDevice = device,
                capabilities = capabilities,
                integrationOptions = options,
                networkReport = store.loadNetworkReport(device.deviceId),
                homeAssistantHosts = emptyMap(),
                manualDataPoints = capabilities.dataPoints.associate { it.id to ManualDataPoint(it.id, null) },
                dataPointsError = null,
                deviceWifi = null,
                deviceWifiError = null,
                onvifRecord = existing,
                onvifStatus = if (existing?.verified == true) OnvifStatus.COMPLETE else OnvifStatus.IDLE,
                onvifError = if (existing != null && !existing.verified) UNVERIFIED_ONVIF_MESSAGE else null,
                scanStatus = ScanStatus.IDLE,
                scanProgress = null,
                scanFraction = null,
                scanError = null
            )
        }
        viewModelScope.launch {
            // A scan ends with the same check against Home Assistant.
            val savedReport = current.networkReport
            if (savedReport == null) {
                rescanNetwork()
                return@launch
            }
            val generation = scanGeneration.incrementAndGet()
            recheckKnownPorts(device.deviceId, capabilities, savedReport, generation)
        }
    }

    /** Quietly re-checks known + common ports and HA state without running a 65k sweep. */
    fun quickRefreshDevice() {
        val device = current.activatedDevice ?: return
        val capabilities = current.capabilities ?: return
        val savedReport = current.networkReport ?: return
        if (current.scanStatus == ScanStatus.SCANNING) return
        val generation = scanGeneration.incrementAndGet()
        viewModelScope.launch {
            recheckKnownPorts(device.deviceId, capabilities, savedReport, generation)
        }
    }

    private suspend fun recheckKnownPorts(
        deviceId: String,
        capabilities: DeviceCapabilities,
        base: NetworkReport,
        generation: Long
    ) {
        fun isCurrent() = current.activatedDevice?.deviceId == deviceId && scanGeneration.get() == generation
        val portsToCheck = (base.openPorts.map { it.port } + PortScanner.QUICK_CHECK_PORTS).distinct()
        var report = base
        var openPorts = base.ip?.let { PortScanner.scanPorts(it, portsToCheck) } ?: emptyList()
        if (!isCurrent()) return
        // Open ports at an address another device was also saved with may be that device's.
        val savedIp = base.ip
        val shared = savedIp != null && withContext(Dispatchers.IO) { store.addressShared(savedIp, deviceId) }
        // If nothing answered at the saved IP, it is shared, or LAN metadata is missing, ask Tuya UDP discovery for a fresh address.
        if (openPorts.isEmpty() || shared || report.protocolVersion == null || report.productKey == null) {
            val found = withContext(Dispatchers.IO) { TuyaLanScanner.findDevice(deviceId, timeoutMillis = 3_000) }
            if (!isCurrent()) return
            if (found != null) {
                withContext(Dispatchers.IO) { store.releaseAddress(found.ip, deviceId) }
                val ipChanged = found.ip != report.ip
                report = report.copy(
                    ip = found.ip,
                    addressSource = AddressSource.TUYA_LAN,
                    protocolVersion = found.protocolVersion ?: report.protocolVersion,
                    productKey = found.productKey ?: report.productKey,
                    uuid = found.uuid ?: report.uuid
                )
                if (ipChanged || openPorts.isEmpty()) {
                    openPorts = PortScanner.scanPorts(found.ip, portsToCheck)
                    if (!isCurrent()) return
                }
            }
        }
        val currentIp = report.ip
        val preferred = withContext(Dispatchers.IO) { preferredCredentials(deviceId) }
        val candidates = Credentials.candidates(preferred)
        var onvif: OnvifInfo? = null
        var onvifError: String? = null
        var matchedCredentials: Credentials? = null
        val onvifPorts = openPorts.filter { it.service == PortScanner.SERVICE_ONVIF }
        if (currentIp != null && onvifPorts.isNotEmpty()) {
            val existing = report.onvif
            val existingUri = existing?.let { java.net.URI(it.serviceUrl) }
            val existingPort = existingUri?.let { if (it.port == -1) 80 else it.port }
            if (existing != null && existingUri?.host == currentIp && onvifPorts.any { it.port == existingPort }) {
                onvif = existing
            } else {
                for (port in onvifPorts) {
                    val outcome = withContext(Dispatchers.IO) {
                        try {
                            OnvifClient().probe("http://$currentIp:${port.port}/onvif/device_service", candidates) to null
                        } catch (exception: OnvifException) {
                            null to exception.message
                        } catch (exception: IOException) {
                            null to "${exception.javaClass.simpleName}: ${exception.message}"
                        } catch (exception: IllegalStateException) {
                            null to exception.message
                        }
                    }
                    if (!isCurrent()) return
                    if (outcome.first != null) {
                        onvif = outcome.first
                        onvifError = null
                        matchedCredentials = outcome.first?.credentials
                        break
                    } else if (outcome.second != null) {
                        onvifError = sanitizeError(outcome.second!!, current.settings, null, preferred?.password)
                    }
                }
            }
        }
        val rtspPorts = openPorts.filter { it.service == PortScanner.SERVICE_RTSP }.map { it.port }
        val portScanStreams = when {
            currentIp == null || onvif?.streams?.isNotEmpty() == true || rtspPorts.isEmpty() -> emptyList()
            report.portScanStreams.isNotEmpty() && report.portScanStreams.all { stream ->
                val uri = java.net.URI(stream.url)
                uri.host == currentIp && (if (uri.port == -1) 554 else uri.port) in rtspPorts
            } -> report.portScanStreams
            else -> {
                val (streams, creds) = withContext(Dispatchers.IO) {
                    PortScanner.guessRtspStreams(currentIp, rtspPorts, candidates)
                }
                if (!isCurrent()) return
                if (matchedCredentials == null && creds != null) matchedCredentials = creds
                streams
            }
        }
        val updated = report.copy(
            scannedAt = System.currentTimeMillis(),
            openPorts = openPorts,
            onvif = onvif,
            onvifError = onvifError,
            portScanStreams = portScanStreams
        )
        withContext(Dispatchers.IO) { store.saveNetworkReport(deviceId, updated) }
        val online = openPorts.isNotEmpty()
        val adopted = if (current.onvifRecord == null && matchedCredentials != null && currentIp != null) {
            val addr = DeviceAddress(currentIp, updated.addressSource ?: AddressSource.TUYA_LAN, updated.protocolVersion, updated.productKey, updated.uuid)
            withContext(Dispatchers.IO) { adoptScannedStreams(deviceId, addr, updated, matchedCredentials) }
        } else null
        update {
            if (!isCurrent()) this else copy(
                networkReport = updated,
                online = online,
                onvifRecord = adopted ?: onvifRecord,
                onvifStatus = if (adopted != null && onvifStatus != OnvifStatus.CONFIGURING) OnvifStatus.COMPLETE else onvifStatus
            )
        }
        if (!current.settings.homeAssistantConfigured) return
        val handlers = try {
            withContext(Dispatchers.IO) { homeAssistantClient.availableFlowHandlers() }.also { syncIntegrations(deviceId) }
        } catch (e: HomeAssistantException) {
            update { if (!isCurrent()) this else copy(connectionVerified = false, connectionError = homeAssistantMessage(e, settings)) }
            return
        }
        if (!isCurrent()) return
        optionsLock.withLock {
            withContext(Dispatchers.IO) {
                val saved = store.loadIntegrationOptions(deviceId)
                store.saveIntegrationOptions(deviceId, buildIntegrationCatalog(capabilities, updated, handlers, saved))
            }
        }
        val liveOptions = buildIntegrationCatalog(capabilities, updated, handlers, current.integrationOptions)
        update {
            if (!isCurrent()) this else copy(
                integrationOptions = liveOptions,
                homeAssistantHandlers = handlers
            )
        }
    }

    // Entries deleted in Home Assistant by hand go back to "not added"; the rest get their current device link.
    private suspend fun syncIntegrations(deviceId: String) = optionsLock.withLock {
        val saved = withContext(Dispatchers.IO) { store.loadIntegrationOptions(deviceId) }
        val added = saved.filter { it.status == IntegrationStatus.ADDED }
        if (added.isEmpty()) return@withLock
        val live = withContext(Dispatchers.IO) {
            homeAssistantClient.entryAssociations(
                deviceId,
                added.associate { checkNotNull(it.entryId) { "Added ${it.key} has no entry ID" } to checkNotNull(it.handler) { "Added ${it.key} has no handler" } }
            )
        }
        val synced = saved.map { option ->
            if (option.status != IntegrationStatus.ADDED) return@map option
            val association = live[option.entryId] ?: return@map option.removed()
            option.copy(deviceRegistryId = association.deviceRegistryId, openUrl = association.openUrl)
        }
        // Local Tuya follows a device's broadcasts to a new IP by itself, and editing its host means resubmitting every entity.
        val hosts = withContext(Dispatchers.IO) {
            synced.filter { it.status == IntegrationStatus.ADDED && it.key != IntegrationKeys.LOCAL_TUYA }.associate { option ->
                val entryId = checkNotNull(option.entryId) { "Added ${option.key} has no entry ID" }
                option.key to when (val handler = checkNotNull(option.handler) { "Added ${option.key} has no handler" }) {
                    IntegrationKeys.TUYA_LOCAL -> homeAssistantClient.tuyaLocalHost(entryId)
                    IntegrationKeys.ONVIF -> homeAssistantClient.onvifAddress(entryId).first
                    IntegrationKeys.GENERIC -> homeAssistantClient.genericCameraHost(entryId)
                    else -> error("No host reader for $handler")
                }
            }
        }
        update { if (activatedDevice?.deviceId == deviceId) copy(homeAssistantHosts = hosts) else this }
        if (synced == saved) return@withLock
        withContext(Dispatchers.IO) { store.saveIntegrationOptions(deviceId, synced) }
        update { if (activatedDevice?.deviceId == deviceId) copy(integrationOptions = synced) else this }
    }

    /** Leaving stops discovery, which only reads; a running change keeps going and reports when it is done. */
    fun closeDeviceScreen() {
        scanGeneration.incrementAndGet()
        scanJob?.cancel()
        update { copy(deviceScreenOpen = false, activatedDevice = null, showLocalKey = false).withoutDeviceState() }
    }

    private fun resetPairing() {
        importGeneration.incrementAndGet()
        activationRepository.reset()
        hotspotRepository.disconnect()
        update {
            copy(
                stage = PairStage.NEARBY,
                pairingKey = null,
                pairingName = null,
                activationStatus = ActivationStatus.IDLE,
                activationProgress = null,
                activationError = null
            )
        }
        prepareActivation()
    }

    private fun scanDevices() {
        pendingLookupUuid = null
        val bluetoothOn = bleRepository.isBluetoothOn()
        val locationOn = hotspotRepository.isLocationEnabled()
        wifiScanPending = locationOn
        bleScanPending = bluetoothOn
        bluetoothOffDuringScan = !bluetoothOn
        wifiScanError = null
        update {
            copy(
                hotspotStatus = HotspotStatus.SCANNING,
                hotspotMessage = if (bluetoothOn) "Scanning for Tuya hotspots and Bluetooth devices…"
                else "Scanning for Tuya hotspots. Bluetooth is off, so Bluetooth devices will not be found.",
                hotspotError = null,
                locationOff = !locationOn,
                hotspots = emptyList(),
                bleDevices = emptyList()
            )
        }
        if (locationOn) hotspotRepository.scan()
        if (bluetoothOn) bleRepository.scan()
        if (!locationOn) finishScanIfDone()
    }

    private fun finishScanIfDone() {
        if (wifiScanPending || bleScanPending) return
        val found = current.hotspots.isNotEmpty() || current.bleDevices.isNotEmpty()
        // Finding nothing is an expected outcome; only a failed Wi-Fi scan is an error.
        val notFound = buildString {
            append("No device found. Reset it until its light blinks fast, keep it close, then tap Scan.")
            if (bluetoothOffDuringScan) append(" Bluetooth is off, so Bluetooth devices can't be found.")
        }
        update {
            copy(
                hotspotStatus = HotspotStatus.READY,
                hotspotMessage = if (found) "Tap your device to pair it." else notFound,
                hotspotError = wifiScanError?.let { "Wi-Fi scan failed: $it" }
            )
        }
    }

    /** Names the device that just paired, in Tuya, before anything is created for it in Home Assistant. */
    fun nameNewDevice(name: String) {
        val device = checkNotNull(current.namingDevice) { "No paired device is waiting for a name" }
        check(name.isNotBlank()) { "Device name is empty" }
        check(!current.savingDeviceName) { "The device name is already being saved" }
        update { copy(savingDeviceName = true, deviceNameError = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    sdkLock.withLock {
                        accountRepository.renameDevice(
                            checkNotNull(deviceAccount) { "No Tuya account owns this device session" }, device.deviceId, name
                        )
                    }
                }
            } catch (e: TuyaSdkException) {
                update { copy(savingDeviceName = false, deviceNameError = e.message) }
                return@launch
            }
            update {
                copy(
                    namingDevice = null,
                    savingDeviceName = false,
                    sessionDeviceNames = sessionDeviceNames + (device.deviceId to name)
                )
            }
            importDevice(device.copy(name = name))
        }
    }

    /** Continues setup under the name Tuya gave the device. */
    fun keepDeviceName() {
        val device = checkNotNull(current.namingDevice) { "No paired device is waiting for a name" }
        check(!current.savingDeviceName) { "The device name is being saved" }
        update {
            copy(
                namingDevice = null,
                deviceNameError = null,
                sessionDeviceNames = sessionDeviceNames + (device.deviceId to device.name)
            )
        }
        importDevice(device)
    }

    private fun importDevice(device: ActivatedDevice) {
        if (current.activationStatus == ActivationStatus.IMPORTING) return
        val generation = importGeneration.incrementAndGet()
        val capabilities = checkNotNull(store.loadCapabilities(device.deviceId)) { "No capabilities saved for ${device.deviceId}" }
        update {
            withoutDeviceState().copy(
                activatedDevice = device,
                capabilities = capabilities,
                activationStatus = ActivationStatus.IMPORTING,
                activationProgress = if (capabilities.tuyaOnvif) "Enabling ONVIF before scanning…" else "Finding device on the local network…",
                activationError = null
            )
        }
        viewModelScope.launch {
            if (generation != importGeneration.get()) return@launch
            var onvif = withContext(Dispatchers.IO) { store.loadOnvifRecord(device.deviceId)?.takeIf { it.verified } }
            var onvifError: String? = null
            if (capabilities.tuyaOnvif && onvif == null) {
                try {
                    signInToCamera(device.deviceId)
                    val configured = onvifRepository.configure(
                        device, knownOnvifPassword(device.deviceId), targetPassword = null,
                        onProgress = { text -> if (generation == importGeneration.get()) update { copy(activationProgress = text) } }
                    ) { password -> withContext(Dispatchers.IO) { store.savePendingOnvifPassword(device.deviceId, password) } }
                    onvif = withContext(Dispatchers.IO) { keepEntryIds(configured).also(store::saveOnvifRecord) }
                } catch (e: CameraOnvifException) {
                    onvifError = sanitizeError(checkNotNull(e.message), current.settings, device, *accountSecrets())
                }
            }
            var switchError: String? = null
            var switchedOnvifOn = false
            val onvifSwitch = capabilities.onvifSwitch
            if (onvifSwitch != null && !capabilities.tuyaOnvif) {
                update { copy(activationProgress = "Turning ONVIF on before scanning…") }
                try {
                    withContext(Dispatchers.IO) { publishDataPoint(device, onvifSwitch.id, true) }
                    switchedOnvifOn = true
                } catch (e: TuyaSdkException) {
                    switchError = e.message
                }
            }
            if (generation != importGeneration.get()) return@launch
            update { copy(activationProgress = "Resolving address and scanning ports…") }
            val address = try {
                withContext(Dispatchers.IO) { locate(device.deviceId, capabilities) }
            } catch (e: DeviceAddressException) {
                update { copy(scanError = e.message) }
                null
            }
            val resolved = device.copy(ip = address?.ip ?: device.ip)
            if (generation != importGeneration.get()) return@launch
            update {
                copy(activatedDevice = resolved, capabilities = capabilities, onvifRecord = onvif,
                    onvifStatus = when { onvifError != null -> OnvifStatus.FAILED; onvif != null -> OnvifStatus.COMPLETE; else -> OnvifStatus.IDLE },
                    onvifError = onvifError, activationStatus = ActivationStatus.COMPLETE, activationProgress = null,
                    deviceScreenOpen = true, manualDataPoints = capabilities.dataPoints.associate { it.id to ManualDataPoint(it.id, null) })
            }
            resetPairing()
            if (address == null) {
                val options = withContext(Dispatchers.IO) { store.loadIntegrationOptions(device.deviceId) }
                update { copy(integrationOptions = options, scanError = "No local address was found, so nothing can be added to Home Assistant yet.") }
            } else if (switchError != null) {
                val options = withContext(Dispatchers.IO) { store.loadIntegrationOptions(device.deviceId) }
                update { copy(integrationOptions = options, scanError = "ONVIF could not be turned on, so ports were not scanned: $switchError") }
            } else {
                launchNetworkScan(device.deviceId, capabilities, address, waitForOnvif = switchedOnvifOn)
            }
        }
    }

    // Blocking.
    private fun locate(
        deviceId: String,
        capabilities: DeviceCapabilities,
        savedRecord: OnvifRecord? = store.loadOnvifRecord(deviceId)
    ): DeviceAddress {
        val credentials = Credentials.candidates(preferredCredentials(deviceId))
        val address = addressResolver.resolve(deviceId, capabilities, savedRecord, credentials)
        // A camera's saved ONVIF address is trusted as it is. Once another device was saved with it, look for the camera again.
        if (address.source != AddressSource.ONVIF_DATA_POINT || !store.addressShared(address.ip, deviceId)) return address
        return addressResolver.resolve(deviceId, capabilities, null, credentials)
    }

    private fun preferredCredentials(deviceId: String): Credentials? {
        val record = store.loadOnvifRecord(deviceId)
        if (record != null) return Credentials(record.username, record.password)
        val user = store.loadPendingOnvifUsername(deviceId)
        val pass = store.loadPendingOnvifPassword(deviceId)
        if (user != null || pass != null) {
            return Credentials(
                user ?: CameraOnvifRepository.DEFAULT_USERNAME,
                pass ?: CameraOnvifRepository.DEFAULT_PASSWORD
            )
        }
        return null
    }


    private fun launchNetworkScan(
        deviceId: String,
        capabilities: DeviceCapabilities,
        address: DeviceAddress,
        waitForOnvif: Boolean = false,
        deep: Boolean = false
    ) {
        val generation = scanGeneration.incrementAndGet()
        fun isCurrent() = current.activatedDevice?.deviceId == deviceId && scanGeneration.get() == generation
        fun updateIfCurrent(transform: OnboardingUiState.() -> OnboardingUiState) =
            update { if (activatedDevice?.deviceId == deviceId && scanGeneration.get() == generation) transform() else this }
        updateIfCurrent {
            copy(
                scanStatus = ScanStatus.SCANNING,
                scanProgress = if (deep) "Scanning all ports…" else "Finding services on ${address.ip}…",
                scanFraction = if (deep) 0f else null,
                scanError = null
            )
        }
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            val preferred = withContext(Dispatchers.IO) { preferredCredentials(deviceId) }
            val candidates = Credentials.candidates(preferred)
            val previousProfiles = withContext(Dispatchers.IO) {
                // Tuya discovery and ONVIF MAC matching found this device itself, so no other device is at its address.
                if (address.source != AddressSource.ONVIF_DATA_POINT) store.releaseAddress(address.ip, deviceId)
                store.loadNetworkReport(deviceId)?.tuyaLocalProfiles
            }
            if (!isCurrent()) return@launch

            // Every mutation of these variables happens on the Main dispatcher inside viewModelScope.
            var liveReport = NetworkReport(
                ip = address.ip,
                addressSource = address.source,
                protocolVersion = address.protocolVersion,
                productKey = address.productKey,
                uuid = address.uuid,
                scannedAt = System.currentTimeMillis(),
                openPorts = emptyList(),
                onvif = null,
                onvifError = null,
                portScanStreams = emptyList(),
                tuyaLocalProfiles = previousProfiles
            )
            var handlers: Set<String>? = null
            var matchedCredentials: Credentials? = null
            val probedOnvifUrls = mutableSetOf<String>()
            val probedRtspPorts = mutableSetOf<Int>()
            var tuyaProbeJob: Job? = null
            val serviceJobs = mutableListOf<Job>()

            fun publishLive() {
                if (!isCurrent()) return
                val currentHandlers = handlers
                val liveOptions = if (currentHandlers == null) current.integrationOptions
                else buildIntegrationCatalog(capabilities, liveReport, currentHandlers, current.integrationOptions)
                updateIfCurrent {
                    copy(
                        networkReport = liveReport,
                        online = if (liveReport.openPorts.isEmpty()) online else true,
                        integrationOptions = liveOptions,
                        homeAssistantHandlers = currentHandlers
                    )
                }
            }

            fun probeOnvifUrl(url: String) {
                if (liveReport.onvif != null || !probedOnvifUrls.add(url)) return
                serviceJobs += launch {
                    val outcome = withContext(Dispatchers.IO) {
                        try {
                            OnvifClient().probe(url, candidates) to null
                        } catch (exception: OnvifException) {
                            null to exception.message
                        } catch (exception: IOException) {
                            null to "${exception.javaClass.simpleName}: ${exception.message}"
                        } catch (exception: IllegalStateException) {
                            null to exception.message
                        }
                    }
                    if (!isCurrent()) return@launch
                    val (info, error) = outcome
                    if (info != null && liveReport.onvif == null) {
                        liveReport = liveReport.copy(onvif = info, onvifError = null)
                        if (matchedCredentials == null && info.credentials != null) matchedCredentials = info.credentials
                        publishLive()
                    } else if (error != null && liveReport.onvif == null) {
                        liveReport = liveReport.copy(onvifError = sanitizeError(error, current.settings, null, preferred?.password))
                    }
                }
            }

            fun probeRtspPort(port: Int) {
                if (!probedRtspPorts.add(port)) return
                serviceJobs += launch {
                    val (streams, creds) = withContext(Dispatchers.IO) {
                        PortScanner.guessRtspStreams(address.ip, listOf(port), candidates)
                    }
                    if (!isCurrent() || streams.isEmpty()) return@launch
                    val existing = liveReport.portScanStreams.map { it.url }.toSet()
                    val added = streams.filter { it.url !in existing }
                    if (added.isNotEmpty()) {
                        liveReport = liveReport.copy(portScanStreams = liveReport.portScanStreams + added)
                        if (matchedCredentials == null && creds != null) matchedCredentials = creds
                        publishLive()
                    }
                }
            }

            fun maybeStartTuyaProbe() {
                if (tuyaProbeJob != null) return
                val currentHandlers = handlers ?: return
                if (IntegrationKeys.TUYA_LOCAL !in currentHandlers || !capabilities.supportsTuyaLocal) return
                if (liveReport.openPorts.none { it.port == TUYA_LOCAL_PORT }) return
                tuyaProbeJob = launch {
                    val device = current.activatedDevice ?: return@launch
                    var protocolVersion = liveReport.protocolVersion
                    var productKey = liveReport.productKey
                    var uuid = liveReport.uuid
                    try {
                        tuyaLocalFlowLock.withLock {
                            if (!isCurrent()) return@withLock
                            val alreadyAdded = current.integrationOptions.any {
                                it.key == IntegrationKeys.TUYA_LOCAL && it.status == IntegrationStatus.ADDED
                            }
                            if (alreadyAdded) return@withLock
                            if (protocolVersion == null) {
                                discoverLanInfo(deviceId) {}?.let { found ->
                                    protocolVersion = found.protocolVersion
                                    productKey = found.productKey ?: productKey
                                    uuid = found.uuid ?: uuid
                                }
                            }
                            val announced = protocolVersion
                            val result = withContext(Dispatchers.IO) {
                                homeAssistantClient.probeTuyaLocal(device, address.ip, announced) {}
                            }
                            if (!isCurrent()) return@withLock
                            if (announced == null) protocolVersion = result.protocolVersion
                            liveReport = liveReport.copy(
                                protocolVersion = protocolVersion,
                                productKey = productKey,
                                uuid = uuid,
                                // An unreachable device, or one Tuya Local already holds, tells nothing about profiles.
                                tuyaLocalProfiles = if (result.probe == TuyaLocalProbe.NO_MATCH || result.profiles.isNotEmpty()) result.profiles
                                    else liveReport.tuyaLocalProfiles
                            )
                            publishLive()
                        }
                    } catch (e: HomeAssistantException) {
                        updateIfCurrent { copy(scanError = "Could not ask Tuya Local about a profile: ${homeAssistantMessage(e, settings)}") }
                    }
                }
            }

            fun onOpenPort(port: OpenPort) {
                if (!isCurrent()) return
                val updatedPorts = (liveReport.openPorts.filterNot { it.port == port.port } + port).sortedBy { it.port }
                liveReport = liveReport.copy(openPorts = updatedPorts)
                publishLive()
                if (port.service == PortScanner.SERVICE_ONVIF) probeOnvifUrl("http://${address.ip}:${port.port}/onvif/device_service")
                if (port.service == PortScanner.SERVICE_RTSP) probeRtspPort(port.port)
                if (port.port == TUYA_LOCAL_PORT) maybeStartTuyaProbe()
            }

            publishLive()

            val handlersJob = launch {
                if (!current.settings.homeAssistantConfigured) return@launch
                val loaded = try {
                    withContext(Dispatchers.IO) { homeAssistantClient.availableFlowHandlers() }.also { syncIntegrations(deviceId) }
                } catch (e: HomeAssistantException) {
                    updateIfCurrent { copy(connectionVerified = false, connectionError = homeAssistantMessage(e, settings)) }
                    null
                }
                if (!isCurrent() || loaded == null) return@launch
                handlers = loaded
                val savedOptions = withContext(Dispatchers.IO) { store.loadIntegrationOptions(deviceId) }
                val catalog = buildIntegrationCatalog(capabilities, liveReport, loaded, savedOptions)
                updateIfCurrent { copy(integrationOptions = catalog, homeAssistantHandlers = loaded) }
                publishLive()
                maybeStartTuyaProbe()
            }

            // ONVIF discovery listens for three seconds alongside the port sweep. When ONVIF was just turned on via
            // its Tuya switch, the camera can take several seconds to spin up the ONVIF daemon, so re-check while
            // the sweep is still running.
            val discoveryJob = launch {
                suspend fun discoverOnvifOnce() {
                    val discovered = withContext(Dispatchers.IO) { OnvifDiscovery.discover(getApplication()) }
                    if (!isCurrent()) return
                    discovered.filter { it.ip == address.ip }.flatMap { it.serviceUrls }.forEach(::probeOnvifUrl)
                }
                discoverOnvifOnce()
                if (waitForOnvif) {
                    for (delayMs in listOf(4_000L, 5_000L)) {
                        if (liveReport.onvif != null || !isCurrent()) break
                        delay(delayMs)
                        if (liveReport.onvif != null || !isCurrent()) break
                        PortScanner.scanPorts(address.ip, PortScanner.ONVIF_CANDIDATE_PORTS).forEach(::onOpenPort)
                        discoverOnvifOnce()
                    }
                }
            }

            PortScanner.scan(
                address.ip,
                deep = deep,
                onProgress = { done, total ->
                    viewModelScope.launch {
                        updateIfCurrent {
                            copy(
                                scanProgress = "Scanning all ports (${"%,d".format(done)} / ${"%,d".format(total)})",
                                scanFraction = done.toFloat() / total
                            )
                        }
                    }
                },
                onPortFound = { port -> viewModelScope.launch { onOpenPort(port) } }
            )
            if (!isCurrent()) return@launch
            updateIfCurrent { copy(scanProgress = "Finishing service checks…", scanFraction = null) }
            handlersJob.join()
            discoveryJob.join()
            // Wait for any service probes spawned by discovery or late ports.
            while (serviceJobs.any { it.isActive }) serviceJobs.toList().joinAll()
            tuyaProbeJob?.join()
            if (!isCurrent()) return@launch

            val finalReport = liveReport.copy(
                scannedAt = System.currentTimeMillis(),
                portScanStreams = if (liveReport.onvif?.streams?.isNotEmpty() == true) emptyList() else liveReport.portScanStreams
            )
            val finalHandlers = handlers
            val finalOptions = optionsLock.withLock {
                withContext(Dispatchers.IO) {
                    store.saveNetworkReport(deviceId, finalReport)
                    val previous = store.loadIntegrationOptions(deviceId)
                    if (finalHandlers == null) previous
                    else buildIntegrationCatalog(capabilities, finalReport, finalHandlers, previous).also { store.saveIntegrationOptions(deviceId, it) }
                }
            }
            val liveFinalOptions = if (finalHandlers == null) finalOptions
            else buildIntegrationCatalog(capabilities, finalReport, finalHandlers, current.integrationOptions)
            val adopted = if (current.onvifRecord == null && matchedCredentials != null) {
                withContext(Dispatchers.IO) { adoptScannedStreams(deviceId, address, finalReport, matchedCredentials!!) }
            } else null
            updateIfCurrent {
                copy(
                    networkReport = finalReport,
                    online = if (finalReport.openPorts.isEmpty()) null else true,
                    integrationOptions = liveFinalOptions,
                    homeAssistantHandlers = finalHandlers,
                    scanStatus = ScanStatus.IDLE,
                    scanProgress = null,
                    scanFraction = null,
                    onvifRecord = adopted ?: onvifRecord,
                    onvifStatus = if (adopted != null && onvifStatus != OnvifStatus.CONFIGURING) OnvifStatus.COMPLETE else onvifStatus
                )
            }
        }
    }

    private fun adoptScannedStreams(
        deviceId: String,
        address: DeviceAddress,
        report: NetworkReport,
        credentials: Credentials
    ): OnvifRecord? {
        val streams = report.onvif?.streams.orEmpty().ifEmpty { report.portScanStreams }
        if (streams.isEmpty()) return null
        val main = streams.first()
        val sub = streams.getOrNull(1)
        val previous = store.loadOnvifRecord(deviceId)
        val unchanged = previous != null && previous.mainUrl == main.url && previous.subUrl == sub?.url &&
            previous.username == credentials.username && previous.password == credentials.password
        return OnvifRecord(
            deviceId = deviceId,
            address = address.ip,
            username = credentials.username,
            password = credentials.password,
            mainUrl = main.url,
            subUrl = sub?.url,
            entryIds = previous?.entryIds.orEmpty(),
            mainCodec = main.codec,
            mainResolution = main.resolution,
            subCodec = sub?.codec,
            subResolution = sub?.resolution,
            verified = report.onvif != null
        ).also(store::saveOnvifRecord)
    }

    /** Finds the device, then its services: the known device ports by default, or all 65,535 ports when [deep]. */
    fun rescanNetwork(deep: Boolean = false) {
        val device = checkNotNull(current.activatedDevice) { "No device to scan" }
        val capabilities = checkNotNull(current.capabilities) { "No capabilities for ${device.deviceId}" }
        check(current.scanStatus == ScanStatus.IDLE) { "A scan is already running" }
        val generation = scanGeneration.incrementAndGet()
        update { copy(scanStatus = ScanStatus.SCANNING, scanProgress = "Finding the device on the local network…", scanFraction = null, scanError = null) }
        viewModelScope.launch {
            val address = try {
                withContext(Dispatchers.IO) { locate(device.deviceId, capabilities) }
            } catch (exception: DeviceAddressException) {
                update {
                    if (activatedDevice?.deviceId != device.deviceId || scanGeneration.get() != generation) this
                    else copy(scanStatus = ScanStatus.IDLE, scanProgress = null, scanError = "Local address unknown: ${exception.message}")
                }
                return@launch
            }
            if (scanGeneration.get() != generation) return@launch
            launchNetworkScan(device.deviceId, capabilities, address, deep = deep)
        }
    }

    // DP commands are rejected with PERMISSION_DENIED or 11002 unless the signed-in user owns and has loaded the camera.
    private suspend fun signInToCamera(deviceId: String) {
        val account = store.loadTuyaAccount()?.account
            ?: throw CameraOnvifException("Tuya account", "No Tuya account is saved, so the camera's settings can't be changed.")
        try {
            sdkLock.withLock { accountRepository.ensureDeviceLoaded(account, deviceId) }
        } catch (e: TuyaSdkException) {
            throw CameraOnvifException("Tuya account", checkNotNull(e.message))
        }
    }

    // A fresh setup result knows nothing about Home Assistant; the entries made for the earlier record still exist.
    private fun keepEntryIds(record: OnvifRecord): OnvifRecord =
        record.copy(entryIds = store.loadOnvifRecord(record.deviceId)?.entryIds.orEmpty())

    // The pending password is the most recent one sent to the camera; saving a record clears it.
    private fun knownOnvifPassword(deviceId: String): String? =
        store.loadPendingOnvifPassword(deviceId) ?: store.loadOnvifRecord(deviceId)?.password

    fun retryOnvif() {
        val device = checkNotNull(current.activatedDevice) { "No activated device for ONVIF" }
        check(checkNotNull(current.capabilities).tuyaOnvif) { "${device.deviceId} has no Tuya ONVIF data points" }
        check(current.onvifStatus == OnvifStatus.FAILED || current.onvifStatus == OnvifStatus.IDLE) {
            "ONVIF is ${current.onvifStatus}"
        }
        val generation = importGeneration.get()
        beginMutation(device.deviceId, null, "Setting up ONVIF…")
        markOnvifConfiguring()
        viewModelScope.launch {
            try {
                configureOnvif(device, targetPassword = null, generation)
            } finally {
                endMutation()
            }
        }
    }

    /** Advanced: sets a new ONVIF password on a camera whose ONVIF is controlled through Tuya data points. */
    fun changeCameraOnvifPassword(newPassword: String) {
        val device = checkNotNull(current.activatedDevice) { "No activated device for ONVIF" }
        check(checkNotNull(current.capabilities).tuyaOnvif) { "${device.deviceId} has no Tuya ONVIF data points" }
        check(newPassword.isNotBlank()) { "ONVIF password is empty" }
        val generation = importGeneration.get()
        beginMutation(device.deviceId, null, "Setting the ONVIF password…")
        markOnvifConfiguring()
        viewModelScope.launch {
            try {
                configureOnvif(device, newPassword, generation)
            } finally {
                endMutation()
            }
        }
    }

    /** Advanced: the credentials a device's own ONVIF and RTSP servers accept. The device itself is not changed. */
    fun saveDeviceCredentials(username: String, password: String) {
        val device = checkNotNull(current.activatedDevice) { "No device for credentials" }
        check(username.isNotBlank()) { "Username is empty" }
        check(current.scanStatus == ScanStatus.IDLE) { "A network scan is already running" }
        val record = current.onvifRecord?.copy(username = username, password = password)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                store.saveOnvifCredentials(device.deviceId, username, password)
                if (record != null) store.saveOnvifRecord(record)
            }
            update { copy(onvifRecord = record, notice = "Credentials saved. Rescanning…") }
            rescanNetwork()
        }
    }

    private fun markOnvifConfiguring() {
        scanGeneration.incrementAndGet()
        update {
            copy(
                onvifStatus = OnvifStatus.CONFIGURING,
                onvifError = null,
                onvifProgress = "Starting ONVIF setup…",
                showOnvifPassword = false,
                scanStatus = ScanStatus.IDLE,
                scanProgress = null,
                scanError = null
            )
        }
    }

    private suspend fun configureOnvif(device: ActivatedDevice, targetPassword: String?, generation: Long) {
        val capabilities = checkNotNull(current.capabilities) { "No capabilities for ${device.deviceId}" }
        val existingPassword = withContext(Dispatchers.IO) { knownOnvifPassword(device.deviceId) }
        if (generation != importGeneration.get()) return
        val errors = mutableListOf<String>()
        val record = try {
            signInToCamera(device.deviceId)
            onvifRepository.configure(
                device,
                existingPassword,
                targetPassword,
                onProgress = { message ->
                    if (generation == importGeneration.get()) update { copy(onvifProgress = message) }
                }
            ) { password ->
                withContext(Dispatchers.IO) { store.savePendingOnvifPassword(device.deviceId, password) }
            }.let { configured -> withContext(Dispatchers.IO) { keepEntryIds(configured).also(store::saveOnvifRecord) } }
        } catch (exception: CameraOnvifException) {
            if (generation != importGeneration.get()) return
            val sentPassword = withContext(Dispatchers.IO) { knownOnvifPassword(device.deviceId) }
            errors += "ONVIF setup failed: " + sanitizeError(
                checkNotNull(exception.message), current.settings, device, existingPassword, sentPassword, targetPassword,
                *accountSecrets()
            )
            null
        }
        if (generation != importGeneration.get()) return
        update {
            copy(
                onvifStatus = if (errors.isEmpty()) OnvifStatus.COMPLETE else OnvifStatus.FAILED,
                onvifRecord = record ?: onvifRecord,
                onvifError = errors.joinToString("\n").ifEmpty { null },
                onvifProgress = null
            )
        }
        if (record != null) {
            launchNetworkScan(device.deviceId, capabilities, DeviceAddress(record.address, AddressSource.ONVIF_DATA_POINT, null))
        }
    }

    fun toggleOnvifPasswordVisibility() = update { copy(showOnvifPassword = !showOnvifPassword) }

    fun consumeNotice() = update { copy(notice = null) }

    fun notify(text: String) = update { copy(notice = text) }

    fun addIntegration(key: String) {
        val option = current.integrationOptions.single { it.key == key }
        val device = checkNotNull(current.activatedDevice) { "No device for integration" }
        val report = checkNotNull(current.networkReport) { "No completed device scan" }
        val capabilities = checkNotNull(current.capabilities) { "No device schema for integration" }
        val record = current.onvifRecord
        beginMutation(device.deviceId, key, "Adding…")
        viewModelScope.launch {
            try {
                val usesTuyaProtocol = key == IntegrationKeys.TUYA_LOCAL || key == IntegrationKeys.LOCAL_TUYA
                val found = if (usesTuyaProtocol && report.protocolVersion == null) discoverLanInfo(device.deviceId, ::setMutationProgress) else null
                val versioned = if (found == null) report else {
                    saveLanInfo(device.deviceId, report, found)
                    report.copy(
                        protocolVersion = found.protocolVersion ?: report.protocolVersion,
                        productKey = found.productKey ?: report.productKey,
                        uuid = found.uuid ?: report.uuid
                    )
                }
                if (key == IntegrationKeys.TUYA_LOCAL) {
                    val host = checkNotNull(versioned.ip) { "Tuya Local needs a LAN address" }
                    // The scan-time profile check holds the same lock; it ends on its own within seconds.
                    if (tuyaLocalFlowLock.isLocked) setMutationProgress("Waiting for the Tuya Local check to finish…")
                    val result = tuyaLocalFlowLock.withLock {
                        setMutationProgress("Adding…")
                        withContext(Dispatchers.IO) {
                            homeAssistantClient.addTuyaLocal(device, host, versioned.protocolVersion, onProgress = ::setMutationProgress)
                        }
                    }
                    if (result.profiles.isNotEmpty()) saveTuyaLocalProfiles(device.deviceId, report, result.profiles)
                    persistIntegration(device.deviceId, option) { it.added(result.association, result.profile) }
                    rememberHomeAssistantHost(device.deviceId, key, host)
                } else {
                    val association = withContext(Dispatchers.IO) {
                        val credentials = record?.let { Credentials(it.username, it.password) }
                            ?: preferredCredentials(device.deviceId) ?: Credentials.DEFAULT
                        homeAssistantClient.addIntegration(option, device, versioned, credentials, capabilities.dataPoints)
                    }
                    persistIntegration(device.deviceId, option) { it.added(association, null) }
                    // The new entry's host is read on the next sync; a host left from an earlier entry no longer applies.
                    update { if (activatedDevice?.deviceId == device.deviceId) copy(homeAssistantHosts = homeAssistantHosts - key) else this }
                }
            } catch (e: HomeAssistantException) {
                val unsupported = key == IntegrationKeys.TUYA_LOCAL && e.error == HomeAssistantError.UNSUPPORTED_PROFILE
                val message = if (unsupported) "Tuya Local has no profile for product ${device.productId}. Add Local Tuya instead." else e.publicMessage
                persistIntegration(device.deviceId, option) { it.copy(status = IntegrationStatus.FAILED, error = message, updatedAt = System.currentTimeMillis()) }
                // Tuya Local is offered only with a profile; with none left, its row goes and Local Tuya is recommended.
                if (unsupported) {
                    saveTuyaLocalProfiles(device.deviceId, report, emptyList())
                    update { copy(notice = message) }
                }
            } finally {
                endMutation()
            }
        }
    }

    /** Replaces the existing Tuya Local entry in Home Assistant with one using the user's chosen profile. */
    fun changeTuyaLocalProfile(profile: TuyaLocalProfileOption) {
        val device = checkNotNull(current.activatedDevice) { "No device for profile change" }
        val report = checkNotNull(current.networkReport) { "No completed device scan" }
        val option = current.integrationOptions.single { it.key == IntegrationKeys.TUYA_LOCAL }
        check(option.status == IntegrationStatus.ADDED) { "Tuya Local is not added" }
        val entryId = checkNotNull(option.entryId) { "Added Tuya Local has no entry ID" }
        val host = checkNotNull(report.ip) { "Tuya Local needs a LAN address" }
        beginMutation(device.deviceId, IntegrationKeys.TUYA_LOCAL, "Changing profile to ${profile.label}…")
        viewModelScope.launch {
            var removedOld = false
            try {
                val result = tuyaLocalFlowLock.withLock {
                    withContext(Dispatchers.IO) { homeAssistantClient.removeIntegrationEntry(entryId) }
                    removedOld = true
                    withContext(Dispatchers.IO) {
                        homeAssistantClient.addTuyaLocal(
                            device,
                            host,
                            report.protocolVersion,
                            preferredType = profile.value,
                            onProgress = ::setMutationProgress
                        )
                    }
                }
                if (result.profiles.isNotEmpty()) saveTuyaLocalProfiles(device.deviceId, report, result.profiles)
                persistIntegration(device.deviceId, option) { it.added(result.association, result.profile) }
                rememberHomeAssistantHost(device.deviceId, IntegrationKeys.TUYA_LOCAL, host)
            } catch (e: HomeAssistantException) {
                if (removedOld) persistIntegration(device.deviceId, option) { it.removed().copy(status = IntegrationStatus.FAILED, error = e.publicMessage) }
                else update { copy(notice = "Could not change the Tuya Local profile: ${e.publicMessage}") }
            } finally {
                endMutation()
            }
        }
    }

    /**
     * Points every added entry that still connects to an old address at the device's current IP. Each integration is
     * updated on its own; the ones that fail are listed in one notice.
     */
    fun updateHomeAssistantAddresses() {
        val device = checkNotNull(current.activatedDevice) { "No device for address update" }
        val report = checkNotNull(current.networkReport) { "No completed device scan" }
        val ip = checkNotNull(report.ip) { "No current address" }
        val stale = current.staleHosts
        check(stale.isNotEmpty()) { "Every entry already uses $ip" }
        val options = current.integrationOptions.filter { it.key in stale }
        beginMutation(device.deviceId, null, "Updating Home Assistant to $ip…")
        viewModelScope.launch {
            val credentials = withContext(Dispatchers.IO) { preferredCredentials(device.deviceId) } ?: Credentials.DEFAULT
            val failures = mutableListOf<String>()
            try {
                for (option in options) {
                    val entryId = checkNotNull(option.entryId) { "Added ${option.key} has no entry ID" }
                    setMutationProgress("Updating ${option.label} to $ip…")
                    try {
                        when (val handler = checkNotNull(option.handler) { "Added ${option.key} has no handler" }) {
                            IntegrationKeys.TUYA_LOCAL -> {
                                val association = tuyaLocalFlowLock.withLock {
                                    withContext(Dispatchers.IO) {
                                        homeAssistantClient.updateTuyaLocalHost(device, entryId, ip, report.protocolVersion, ::setMutationProgress)
                                    }
                                }
                                persistIntegration(device.deviceId, option) { it.added(association, null) }
                            }
                            IntegrationKeys.ONVIF -> withContext(Dispatchers.IO) {
                                homeAssistantClient.updateOnvifHost(entryId, ip, credentials.username, credentials.password)
                            }
                            IntegrationKeys.GENERIC -> withContext(Dispatchers.IO) {
                                homeAssistantClient.updateGenericCameraHost(entryId, ip, credentials.username, credentials.password)
                            }
                            else -> error("No address update for $handler")
                        }
                        rememberHomeAssistantHost(device.deviceId, option.key, ip)
                    } catch (e: HomeAssistantException) {
                        failures += "${option.label}: ${e.publicMessage}"
                    }
                }
            } finally {
                endMutation()
            }
            if (failures.isNotEmpty()) update { copy(notice = "Not updated to $ip. " + failures.joinToString(" ")) }
        }
    }

    private fun rememberHomeAssistantHost(deviceId: String, key: String, host: String) =
        update { if (activatedDevice?.deviceId == deviceId) copy(homeAssistantHosts = homeAssistantHosts + (key to host)) else this }

    /** Removes the Tuya Local entry in Home Assistant and adds the device through Local Tuya instead, as one change. */
    fun switchTuyaLocalToLocalTuya() {
        val device = checkNotNull(current.activatedDevice) { "No device for integration switch" }
        val report = checkNotNull(current.networkReport) { "No completed device scan" }
        val capabilities = checkNotNull(current.capabilities) { "No device schema for integration" }
        val tuyaLocal = current.integrationOptions.single { it.key == IntegrationKeys.TUYA_LOCAL }
        val localTuya = current.integrationOptions.single { it.key == IntegrationKeys.LOCAL_TUYA }
        check(tuyaLocal.status == IntegrationStatus.ADDED) { "Tuya Local is not added" }
        val entryId = checkNotNull(tuyaLocal.entryId) { "Added Tuya Local has no entry ID" }
        beginMutation(device.deviceId, IntegrationKeys.TUYA_LOCAL, "Removing from Tuya Local…")
        viewModelScope.launch {
            try {
                tuyaLocalFlowLock.withLock { withContext(Dispatchers.IO) { homeAssistantClient.removeIntegrationEntry(entryId) } }
                persistIntegration(device.deviceId, tuyaLocal) { it.removed() }
            } catch (e: HomeAssistantException) {
                update { copy(notice = "Not removed from Tuya Local: ${e.publicMessage}") }
                endMutation()
                return@launch
            }
            update { copy(mutation = checkNotNull(mutation) { "Switch lost its running change" }.copy(integrationKey = IntegrationKeys.LOCAL_TUYA, progress = "Adding…")) }
            try {
                val association = withContext(Dispatchers.IO) {
                    homeAssistantClient.addIntegration(localTuya, device, report, null, capabilities.dataPoints)
                }
                persistIntegration(device.deviceId, localTuya) { it.added(association, null) }
            } catch (e: HomeAssistantException) {
                persistIntegration(device.deviceId, localTuya) { it.copy(status = IntegrationStatus.FAILED, error = e.publicMessage, updatedAt = System.currentTimeMillis()) }
            } finally {
                endMutation()
            }
        }
    }

    /** Claims the single change slot. The UI disables every change while one runs, so a second claim is a bug. */
    private fun beginMutation(deviceId: String, integrationKey: String?, progress: String) {
        check(current.mutation == null) { "A change is already running: ${current.mutation}" }
        update { copy(mutation = DeviceMutation(deviceId, integrationKey, progress)) }
    }

    // Called from IO threads. A progress line can arrive after its change ended; there is nothing left to label then.
    private fun setMutationProgress(text: String) {
        viewModelScope.launch { update { mutation?.let { copy(mutation = it.copy(progress = text)) } ?: this } }
    }

    private fun endMutation() = update { copy(mutation = null) }

    private fun HaIntegrationOption.added(association: HaEntryAssociation, profile: TuyaLocalProfileOption?) = copy(
        status = IntegrationStatus.ADDED,
        entryId = association.entryId,
        deviceRegistryId = association.deviceRegistryId,
        openUrl = association.openUrl,
        profile = profile ?: this.profile,
        error = null,
        updatedAt = System.currentTimeMillis()
    )

    private fun HaIntegrationOption.removed() = copy(
        status = IntegrationStatus.AVAILABLE, entryId = null, deviceRegistryId = null, openUrl = null,
        profile = null, error = null, updatedAt = System.currentTimeMillis()
    )

    /**
     * Writes one integration row by device ID, so a change that finishes after its screen closed still lands on its own
     * device. The open screen shows it only when it is that device.
     */
    private suspend fun persistIntegration(deviceId: String, base: HaIntegrationOption, transform: (HaIntegrationOption) -> HaIntegrationOption) {
        val saved = optionsLock.withLock {
            withContext(Dispatchers.IO) {
                // A row found by a discovery that is still running is stored only when that discovery ends.
                val stored = store.loadIntegrationOptions(deviceId).firstOrNull { it.key == base.key } ?: base
                transform(stored).also { store.updateIntegrationOption(deviceId, it) }
            }
        }
        update {
            if (activatedDevice?.deviceId != deviceId) this
            else copy(integrationOptions = if (integrationOptions.any { it.key == saved.key }) integrationOptions.map { if (it.key == saved.key) saved else it }
                else integrationOptions + saved)
        }
    }

    private suspend fun saveTuyaLocalProfiles(deviceId: String, base: NetworkReport, profiles: List<TuyaLocalProfileOption>) {
        withContext(Dispatchers.IO) {
            // A first discovery saves its report only when it ends.
            val saved = store.loadNetworkReport(deviceId) ?: base
            store.saveNetworkReport(deviceId, saved.copy(tuyaLocalProfiles = profiles))
        }
        update { if (activatedDevice?.deviceId == deviceId) copy(networkReport = networkReport?.copy(tuyaLocalProfiles = profiles)) else this }
    }

    // A scan saved before versions were recorded, or whose address came from ONVIF, has no Tuya LAN broadcast
    // metadata yet, so the device is asked for it. Null when it stays silent; Tuya Local then tries each version in turn.
    private suspend fun discoverLanInfo(deviceId: String, onProgress: (String) -> Unit): LanDiscoveryResult? {
        onProgress("Asking the device for its Tuya protocol version…")
        return withContext(Dispatchers.IO) { TuyaLanScanner.findDevice(deviceId) }
    }

    // Applied to the report as it is now, not to a copy read earlier: a scan may have replaced it meanwhile.
    private suspend fun saveLanInfo(deviceId: String, base: NetworkReport, found: LanDiscoveryResult) {
        fun NetworkReport.merge() = copy(
            protocolVersion = found.protocolVersion ?: protocolVersion,
            productKey = found.productKey ?: productKey,
            uuid = found.uuid ?: uuid
        )
        withContext(Dispatchers.IO) {
            // A first discovery saves its report only when it ends.
            val saved = store.loadNetworkReport(deviceId) ?: base
            store.saveNetworkReport(deviceId, saved.merge())
        }
        update { if (activatedDevice?.deviceId == deviceId) copy(networkReport = networkReport?.merge()) else this }
    }

    /** Asks whether to install a missing Tuya integration, after checking whether Marketplace or HACS is available. */
    fun offerInstall(key: String) {
        check(key in TUYA_INTEGRATION_LABELS) { "Unknown Tuya integration $key" }
        viewModelScope.launch {
            val store = try {
                withContext(Dispatchers.IO) { homeAssistantClient.integrationStore() }
            } catch (e: HomeAssistantException) {
                update { copy(notice = "Could not check Home Assistant for Marketplace or HACS: ${homeAssistantMessage(e, settings)}") }
                return@launch
            }
            update { copy(installOffer = InstallOffer(key, store), installError = null, installProgress = null) }
        }
    }

    fun dismissInstallOffer() {
        check(current.installProgress == null) { "Cannot dismiss while installing" }
        update { copy(installOffer = null, installError = null) }
    }

    // Marketplace reloads custom_components on first install; HACS (and updates) need a restart to load.
    fun confirmInstall() {
        val offer = checkNotNull(current.installOffer) { "No install offer" }
        val store = checkNotNull(offer.store) { "Neither Marketplace nor HACS is installed" }
        check(current.mutation == null) { "Install started while a change is running" }
        val name = checkNotNull(TUYA_INTEGRATION_LABELS[offer.key]) { "No label for ${offer.key}" }
        update { copy(installProgress = "Installing $name through ${store.label}…", installError = null) }
        viewModelScope.launch {
            try {
                val needsRestart = withContext(Dispatchers.IO) { homeAssistantClient.installIntegrations(store, listOf(offer.key)) }
                if (needsRestart) {
                    update { copy(installProgress = "Restarting Home Assistant. This takes a minute or two…") }
                    withContext(Dispatchers.IO) { homeAssistantClient.restartAndAwait(setOf(offer.key)) }
                }
            } catch (e: HomeAssistantException) {
                update {
                    copy(
                        installProgress = null,
                        installError = "${e.publicMessage} Install $name manually from ${store.label} in Home Assistant, then rescan this device."
                    )
                }
                return@launch
            }
            update { copy(installOffer = null, installProgress = null, notice = "$name installed in Home Assistant.") }
            // The open device's catalog was built without it; a new scan offers it and asks Tuya Local for a profile.
            if (current.deviceScreenOpen && current.scanStatus == ScanStatus.IDLE) rescanNetwork()
        }
    }

    /** Deletes the Home Assistant entry made for one integration; the device itself stays paired. */
    fun removeIntegration(key: String) {
        val device = checkNotNull(current.activatedDevice) { "No device for integration" }
        val option = current.integrationOptions.single { it.key == key }
        check(option.status == IntegrationStatus.ADDED) { "$key is not added to Home Assistant" }
        val entryId = checkNotNull(option.entryId) { "Added integration $key has no entry ID" }
        beginMutation(device.deviceId, key, "Removing…")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (key == IntegrationKeys.LOCAL_TUYA) homeAssistantClient.removeLocalTuyaDevice(device.deviceId)
                    else homeAssistantClient.removeIntegrationEntry(entryId)
                }
                persistIntegration(device.deviceId, option) { it.removed() }
            } catch (e: HomeAssistantException) {
                update { copy(notice = "Not removed from Home Assistant: ${e.publicMessage}") }
            } finally {
                endMutation()
            }
        }
    }

    /** The saved Tuya account the open device belongs to. */
    fun deviceOwner(): com.emi.tuyeasie.data.SavedTuyaAccount =
        checkNotNull(accountRepository.savedAccount()) { "No Tuya account is saved" }

    fun openIntegration(key: String, open: (String) -> Unit) {
        val option = current.integrationOptions.single { it.key == key }
        check(option.status == IntegrationStatus.ADDED) { "$key is not added to Home Assistant" }
        open(checkNotNull(option.openUrl) { "Added integration has no Home Assistant URL" })
    }

    fun refreshDataPoints() {
        val device = checkNotNull(current.activatedDevice) { "No device is open" }
        val ids = checkNotNull(current.capabilities) { "No device schema is loaded" }.dataPoints.map { it.id }
        if (ids.isEmpty()) return
        update { copy(dataPointsError = null) }
        viewModelScope.launch {
            ids.forEach { id -> updateDataPoint(device.deviceId, id) { it.copy(reading = true, error = null) } }
            try {
                val values = withContext(Dispatchers.IO) { readDeviceDataPoints(device, ids) }
                ids.forEach { id -> updateDataPoint(device.deviceId, id) { it.copy(value = values[id], reading = false) } }
            } catch (e: com.emi.tuyeasie.data.TuyaSdkException) {
                ids.forEach { id -> updateDataPoint(device.deviceId, id) { it.copy(reading = false) } }
                update { if (activatedDevice?.deviceId == device.deviceId) copy(dataPointsError = e.message) else this }
            }
        }
    }

    /**
     * Applies a saved light preset in one ordered sequence (power → brightness → temperature → colour → extra DPs → mode).
     * Shared presets only touch DPs the open device actually supports; unsupported fields are reported as notes.
     */
    fun applyLightPreset(preset: LightPreset) {
        val device = current.activatedDevice ?: return
        val points = checkNotNull(current.capabilities) { "No device schema is loaded" }.dataPoints
        val plan = planLightPreset(preset, device, points, current.manualDataPoints)
        if (plan.writes.isEmpty()) {
            val detail = plan.notes.joinToString("; ").ifBlank { "no compatible settings" }
            update { copy(dataPointsError = "Preset '${preset.name}' cannot be applied to ${device.name}: $detail") }
            return
        }
        update { copy(dataPointsError = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    plan.writes.forEach { (dpId, value) ->
                        publishDataPoint(device, dpId, value)
                        delay(120)
                    }
                }
                delay(350)
                refreshDataPoints()
                val suffix = if (plan.notes.isEmpty()) "" else " (${plan.notes.joinToString("; ")})"
                notify("Applied preset '${preset.name}' to ${device.name}$suffix")
            } catch (e: com.emi.tuyeasie.data.TuyaSdkException) {
                update {
                    if (activatedDevice?.deviceId == device.deviceId) {
                        copy(dataPointsError = "Preset '${preset.name}' failed: ${e.message}")
                    } else this
                }
            } catch (e: Exception) {
                update {
                    if (activatedDevice?.deviceId == device.deviceId) {
                        copy(dataPointsError = "Preset '${preset.name}' failed: ${e.message ?: e.javaClass.simpleName}")
                    } else this
                }
            }
        }
    }

    fun setDataPoint(id: String, raw: String) {
        val device = checkNotNull(current.activatedDevice) { "No device is open" }
        val schema = checkNotNull(current.capabilities) { "No device schema is loaded" }.dataPointById(id)
        check(schema.writable) { "Data point $id is not writable" }
        val value = parseDataPointValue(schema, raw)
        updateDataPoint(device.deviceId, id) { it.copy(writing = true, error = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { publishDataPoint(device, id, value) }
                updateDataPoint(device.deviceId, id) { it.copy(value = value, writing = false) }
                if (current.activatedDevice?.deviceId == device.deviceId) readDataPoint(id)
            } catch (e: com.emi.tuyeasie.data.TuyaSdkException) {
                updateDataPoint(device.deviceId, id) { it.copy(writing = false, error = e.message) }
            }
        }
    }

    fun readDataPoint(id: String) {
        val device = checkNotNull(current.activatedDevice) { "No device is open" }
        checkNotNull(current.capabilities).dataPointById(id)
        updateDataPoint(device.deviceId, id) { it.copy(reading = true, error = null) }
        viewModelScope.launch {
            try {
                val value = withContext(Dispatchers.IO) { readDeviceDataPoints(device, listOf(id))[id] }
                updateDataPoint(device.deviceId, id) { it.copy(value = value, reading = false) }
            } catch (e: com.emi.tuyeasie.data.TuyaSdkException) {
                updateDataPoint(device.deviceId, id) { it.copy(reading = false, error = e.message) }
            }
        }
    }

    private suspend fun readDeviceDataPoints(device: ActivatedDevice, ids: List<String>): Map<String, Any?> =
        sdkLock.withLock {
            check(ids.isNotEmpty()) { "At least one data-point ID is required" }
            val account = checkNotNull(deviceAccount) { "No Tuya account owns this device session" }
            accountRepository.ensureDeviceLoaded(account, device.deviceId)
            val sdk = com.thingclips.smart.home.sdk.ThingHomeSdk.newDeviceInstance(device.deviceId)
            awaitDataPointResult("Read data points", sdk) { callback -> sdk.getDpList(ids, callback) }
            val values = checkNotNull(com.thingclips.smart.home.sdk.ThingHomeSdk.getDataInstance().getDeviceBean(device.deviceId)) {
                "Tuya SDK has no device bean for ${device.deviceId}"
            }.dps.orEmpty()
            // DPs the device has never reported are absent from the bean.
            ids.associateWith { id -> values[id] }
        }

    /** Asks the open device which Wi-Fi network it is on, when its firmware can be moved to another one. */
    fun refreshDeviceWifi() {
        val device = checkNotNull(current.activatedDevice) { "No device is open" }
        val account = checkNotNull(deviceAccount) { "No Tuya account owns this device session" }
        viewModelScope.launch {
            try {
                val wifi = withContext(Dispatchers.IO) { sdkLock.withLock { accountRepository.deviceWifi(account, device.deviceId) } }
                update { if (activatedDevice?.deviceId == device.deviceId) copy(deviceWifi = wifi, deviceWifiError = null) else this }
            } catch (e: TuyaSdkException) {
                update { if (activatedDevice?.deviceId == device.deviceId) copy(deviceWifi = null, deviceWifiError = e.message) else this }
            }
        }
    }

    /** Moves the open device to the home Wi-Fi saved in Settings. It keeps its pairing and local key. */
    fun moveDeviceToHomeWifi() {
        val device = checkNotNull(current.activatedDevice) { "No device is open" }
        val ssid = current.settings.homeWifiSsid
        val password = current.settings.homeWifiPassword
        check(checkNotNull(current.deviceWifi) { "${device.deviceId} has not reported its Wi-Fi" }.differsFrom(ssid)) {
            "${device.deviceId} cannot be moved to $ssid"
        }
        val account = checkNotNull(deviceAccount) { "No Tuya account owns this device session" }
        beginMutation(device.deviceId, null, "Moving to $ssid…")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { sdkLock.withLock { accountRepository.switchDeviceWifi(account, device.deviceId, ssid, password) } }
                update {
                    // What the device reported is its old network now; it answers again once it is back online.
                    val open = if (activatedDevice?.deviceId == device.deviceId) copy(deviceWifi = null, deviceWifiError = null) else this
                    open.copy(notice = "${device.name} is joining $ssid. Refresh once it is back online to find its new address.")
                }
            } catch (e: TuyaSdkException) {
                update { copy(notice = "Moving to $ssid failed: ${e.message}") }
            } finally {
                endMutation()
            }
        }
    }

    /** Renames the device in Tuya, then every Home Assistant entry and device made for it. */
    fun renameDevice(name: String, renameEntityIds: Boolean, onRenamed: () -> Unit) {
        val device = checkNotNull(current.activatedDevice) { "No device is open" }
        check(name.isNotBlank()) { "Device name is empty" }
        val account = checkNotNull(deviceAccount) { "No Tuya account owns this device session" }
        val titles = entryTitles(name, current.integrationOptions)
        val homeAssistantConfigured = current.settings.homeAssistantConfigured
        beginMutation(device.deviceId, null, "Renaming…")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { sdkLock.withLock { accountRepository.renameDevice(account, device.deviceId, name) } }
                update {
                    val open = activatedDevice
                    val updatedNames = if (device.deviceId in sessionDeviceNames) sessionDeviceNames + (device.deviceId to name) else sessionDeviceNames
                    copy(
                        activatedDevice = if (open != null && open.deviceId == device.deviceId) open.copy(name = name) else open,
                        sessionDeviceNames = updatedNames
                    )
                }
                onRenamed()
                val notice = if (titles.isEmpty() || !homeAssistantConfigured) "Renamed." else try {
                    withContext(Dispatchers.IO) {
                        homeAssistantClient.renameEntries(device.deviceId, titles)
                        if (renameEntityIds) homeAssistantClient.renameEntityIds(device.deviceId, titles.keys, device.name, name)
                    }
                    "Renamed in Tuya and Home Assistant."
                } catch (e: HomeAssistantException) {
                    "Renamed in Tuya, but not in Home Assistant: ${homeAssistantMessage(e, current.settings)}"
                }
                update { copy(notice = notice) }
            } catch (e: TuyaSdkException) {
                update { copy(notice = "Rename failed: ${e.message}") }
            } finally {
                endMutation()
            }
        }
    }

    private suspend fun publishDataPoint(device: ActivatedDevice, id: String, value: Any) = sdkLock.withLock {
        val account = checkNotNull(deviceAccount) { "No Tuya account owns this device session" }
        accountRepository.ensureDeviceLoaded(account, device.deviceId)
        val sdk = com.thingclips.smart.home.sdk.ThingHomeSdk.newDeviceInstance(device.deviceId)
        val payload = com.alibaba.fastjson.JSON.toJSONString(mapOf(id to value))
        awaitDataPointResult("Set data point $id", sdk) { callback -> sdk.publishDps(payload, callback) }
    }

    private suspend fun awaitDataPointResult(
        stage: String,
        sdk: com.thingclips.smart.sdk.api.IThingDevice,
        start: (com.thingclips.smart.sdk.api.IResultCallback) -> Unit
    ) = kotlinx.coroutines.suspendCancellableCoroutine<Unit> { continuation ->
        start(object : com.thingclips.smart.sdk.api.IResultCallback {
            override fun onSuccess() {
                continuation.resume(Unit)
            }
            override fun onError(code: String, error: String?) {
                continuation.resumeWithException(com.emi.tuyeasie.data.TuyaSdkException(stage, code, error.orEmpty()))
            }
        })
    }


    // A read or write outlives the screen it started on; once another device (or none) is open, its result is stale.
    private fun updateDataPoint(deviceId: String, id: String, transform: (ManualDataPoint) -> ManualDataPoint) = update {
        if (activatedDevice?.deviceId != deviceId) return@update this
        val state = manualDataPoints[id] ?: error("No displayed state for data point $id")
        copy(manualDataPoints = manualDataPoints + (id to transform(state)))
    }

    private fun parseDataPointValue(schema: com.emi.tuyeasie.data.TuyaDataPointSchema, raw: String): Any {
        check(schema.writable) { "Data point ${schema.id} is read-only" }
        val property = com.alibaba.fastjson.JSON.parseObject(schema.propertyJson)
        return when (schema.editorType) {
            "boolean" -> raw.toBooleanStrict()
            "enum" -> raw.also { value ->
                val range = checkNotNull(property.getJSONArray("range")) { "Enum DP ${schema.id} has no range" }
                check((0 until range.size).any { range.getString(it) == value }) { "Value is not in the declared range" }
            }
            "integer" -> raw.toInt().also { number ->
                val min = property.getInteger("min")
                val max = property.getInteger("max")
                check(min == null || number >= min) { "Value is below minimum $min" }
                check(max == null || number <= max) { "Value is above maximum $max" }
            }
            "bitmap" -> raw.toInt().also { number ->
                val bits = checkNotNull(property.getInteger("maxlen")) { "Bitmap DP ${schema.id} has no maxlen" }
                check(number >= 0 && number < (1L shl bits)) { "Value does not fit in $bits bits" }
            }
            "string" -> raw.also { text ->
                val max = property.getInteger("maxlen")
                check(max == null || text.length <= max) { "Value is longer than $max characters" }
            }
            "raw" -> raw.also { hex ->
                check(hex.length % 2 == 0 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "Value is not whole hex bytes" }
            }
            else -> error("Data point ${schema.id} has no supported editor")
        }
    }

    private fun accountSecrets(): Array<String?> = arrayOf(
        store.loadTuyaAccount()?.account?.password,
        current.setupTuyaPassword,
        current.upgradePassword
    )

    private fun normalizedSettings() = current.settings.copy(
        hassUrl = current.settings.hassUrl.trim(),
        adminToken = current.settings.adminToken.trim(),
        countryCode = CountryCodeProvider.current(getApplication()),
        homeWifiSsid = current.settings.homeWifiSsid.trim()
    )

    private fun validateSettings(settings: AppSettings): String? = when {
        settings.hassUrl.isBlank() != settings.adminToken.isBlank() ->
            "Enter both the Home Assistant URL and an admin access token, or leave both empty to skip Home Assistant."
        settings.homeWifiSsid.isBlank() -> "Enter your home Wi-Fi name."
        else -> null
    }

    private fun hasScanPermissions(): Boolean {
        val context = getApplication<Application>()
        val locationGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val nearbyGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        val bluetoothGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        return locationGranted && nearbyGranted && bluetoothGranted
    }

    private val current: OnboardingUiState
        get() = _uiState.value

    private fun update(transform: OnboardingUiState.() -> OnboardingUiState) {
        _uiState.value = current.transform()
    }

    override fun onCleared() {
        importGeneration.incrementAndGet()
        activationRepository.close()
        hotspotRepository.close()
        bleRepository.close()
        super.onCleared()
    }
}

private const val TUYA_LOCAL_PORT = 6668

private fun homeAssistantMessage(
    exception: HomeAssistantException,
    settings: AppSettings
): String {
    val message = when (exception.error) {
        HomeAssistantError.UNAUTHORIZED ->
            "Invalid Home Assistant token. Create an admin long-lived access token and try again."
        HomeAssistantError.NON_ADMIN ->
            "This token belongs to a non-admin user. Use an administrator token."
        HomeAssistantError.CONNECTION_FAILED,
        HomeAssistantError.TIMEOUT ->
            "Home Assistant is unreachable. Check the URL, network, and that Home Assistant is running."
        HomeAssistantError.UNSUPPORTED_PROFILE -> exception.publicMessage
        else -> exception.publicMessage
    }
    return sanitizeError(message, settings, device = null)
}

private fun sanitizeError(
    error: String,
    settings: AppSettings,
    device: ActivatedDevice?,
    vararg secrets: String?
): String {
    var sanitized = error
    listOfNotNull(
        settings.adminToken,
        settings.homeWifiPassword,
        settings.homeWifiSsid,
        device?.localKey,
        *secrets
    ).filter { it.isNotEmpty() }
        .forEach { secret -> sanitized = sanitized.replace(secret, "[redacted]") }
    return sanitized.take(1000)
}
