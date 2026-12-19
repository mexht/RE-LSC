package com.emi.tuyeasie.ui

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.emi.tuyeasie.data.AddressSource
import com.emi.tuyeasie.data.DeviceWifi
import com.emi.tuyeasie.data.PortScanner
import com.emi.tuyeasie.data.SavedTuyaAccount
import com.emi.tuyeasie.data.SecureSettingsStore
import com.emi.tuyeasie.data.SettingsBackup
import com.emi.tuyeasie.data.SettingsFileException
import com.emi.tuyeasie.data.TuyaAccountKind
import com.emi.tuyeasie.data.TuyaAccountRepository
import com.emi.tuyeasie.data.TuyaLanScanner
import com.emi.tuyeasie.data.TuyaLanWifi
import com.emi.tuyeasie.data.TuyaManagedDevice
import com.emi.tuyeasie.data.TuyaSdkException
import com.emi.tuyeasie.data.clearSessionLocally
import com.emi.tuyeasie.data.isSessionExpiredError
import com.emi.tuyeasie.data.tuyaSdkLock
import com.emi.tuyeasie.hass.HomeAssistantClient
import com.emi.tuyeasie.hass.HomeAssistantException
import com.alibaba.fastjson.JSONArray
import com.alibaba.fastjson.JSONObject
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class AccountDevicesState(
    val saved: SavedTuyaAccount,
    // Tuya's data-center code ("AZ", "EU", "IN", "RU", "AY"), known once the account has signed in on this phone.
    val dataCenter: String? = null,
    val loading: Boolean = false,
    val devices: List<TuyaManagedDevice>? = null,
    val error: String? = null,
    val sessionExpired: Boolean = false
)

sealed interface MyDevicesConfirmation {
    data class Unpair(val saved: SavedTuyaAccount, val deviceId: String, val name: String, val removeFromHomeAssistant: Boolean = true) : MyDevicesConfirmation
    data class Forget(val saved: SavedTuyaAccount, val sessionExpired: Boolean = false) : MyDevicesConfirmation
}

data class MyDevicesUiState(
    val account: AccountDevicesState? = null,
    val confirmation: MyDevicesConfirmation? = null,
    // True from the start of a refresh until the account is loaded and duplicate names are numbered.
    val refreshing: Boolean = false,
    // Devices absent here were never scanned or had no open port, so there is nothing to try.
    val online: Map<String, Boolean> = emptyMap(),
    val unpairingDeviceId: String? = null,
    // The network each device that can change Wi-Fi reported during the last refresh, by device ID.
    val deviceWifi: Map<String, DeviceWifi> = emptyMap(),
    // True once every device was asked after the last refresh; before that, a missing report means nothing yet.
    val wifiChecked: Boolean = false,
    // The home Wi-Fi name Settings held when the devices were asked.
    val homeWifiSsid: String = "",
    // Devices sent the home Wi-Fi since the last refresh. Ones that cannot report would otherwise be offered again.
    val wifiSent: Set<String> = emptySet(),
    // Why each device's last Wi-Fi move failed, by device ID. Saved, and cleared only by a manual refresh.
    val wifiMoveFailures: Map<String, String> = emptyMap(),
    // The name of the device being moved to the home Wi-Fi, while a move runs.
    val movingWifiDevice: String? = null,
    val actionError: String? = null,
    val backupDialogOpen: Boolean = false,
    // Empty means the backup uses the app-wide key instead of a passphrase.
    val backupPassphrase: String = "",
    val backupPassphraseConfirm: String = "",
    // Set when the file picker opens; lost if Android kills the app meanwhile, along with the passphrase.
    val backupExportPending: Boolean = false,
    val exportingBackup: Boolean = false,
    val backupError: String? = null,
    val backupExported: Boolean = false,
    // The chosen settings file, held until the import is confirmed.
    val importJson: String? = null,
    val importNeedsPassphrase: Boolean = false,
    val importPassphrase: String = "",
    val importing: Boolean = false,
    val importError: String? = null,
    val settingsImported: Boolean = false,
    // Path of the last Linux bundle written by Export for Linux, or why writing it failed.
    val linuxExportPath: String? = null,
    val linuxExportError: String? = null
) {
    /** Devices that reported another Wi-Fi than the one in Settings and accept being moved to it through the cloud. */
    val wifiMismatches: List<TuyaManagedDevice>
        get() = account?.devices.orEmpty().filter { it.deviceId !in wifiSent && deviceWifi[it.deviceId]?.differsFrom(homeWifiSsid) == true }

    /**
     * Devices that did not report their Wi-Fi: no firmware support, offline in the cloud, or the question failed. They
     * are sent the home Wi-Fi over the local network, even when they are already on it.
     */
    val wifiUnknown: List<TuyaManagedDevice>
        get() = if (!wifiChecked || homeWifiSsid.isBlank()) emptyList()
        else account?.devices.orEmpty().filter { it.deviceId !in wifiSent && it.deviceId !in deviceWifi }
}

const val MIN_BACKUP_PASSPHRASE_LENGTH = 8
// A real device was heard 4.5 s after listening began on one run and 8.3 s on another.
private const val MOVED_DEVICE_LISTEN_MILLIS = 12_000

// Tuya lets several devices share a name, but Home Assistant entries are told apart by it. Numbering follows device ID.
fun numberedDuplicateNames(devices: List<TuyaManagedDevice>): Map<String, String> {
    val taken = devices.map { it.name }.toMutableSet()
    return devices.groupBy { it.name }
        .filterValues { it.size > 1 }
        .flatMap { (name, group) ->
            var number = 0
            group.sortedBy { it.deviceId }.map { device ->
                var candidate: String
                do {
                    number++
                    candidate = "$name $number"
                } while (candidate in taken)
                taken += candidate
                device.deviceId to candidate
            }
        }
        .toMap()
}

/** The default name of a newly paired device: its own, or the number after the last device already called that. */
fun nextDeviceName(name: String, taken: Collection<String>): String {
    val numbers = taken.mapNotNull { other ->
        if (other == name) 1
        else other.removePrefix("$name ").takeIf { it != other && it.all(Char::isDigit) }?.toIntOrNull()
    }
    return if (numbers.isEmpty()) name else "$name ${numbers.max() + 1}"
}

class MyDevicesViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SecureSettingsStore(application)
    private val repository = TuyaAccountRepository(application, store)
    private val settingsBackup = SettingsBackup(store)
    private val homeAssistantClient = HomeAssistantClient(store)
    private val sdkLock = tuyaSdkLock
    private var refreshJob: Job? = null
    // What follows a refresh without being part of it: both steps wait on devices, and refresh() skips while one runs.
    private var followUpJob: Job? = null
    private val _uiState = MutableStateFlow(MyDevicesUiState())
    val uiState: StateFlow<MyDevicesUiState> = _uiState.asStateFlow()

    init {
        // Load cached account/devices without touching ThingHomeSdk so Pair tab keeps its session on startup.
        reloadSavedAccount()
        _uiState.update { it.copy(wifiMoveFailures = store.loadWifiMoveFailures()) }
    }

    /** The refresh button: like [refresh], and it also forgets why earlier Wi-Fi moves failed. */
    fun refreshManually() {
        store.clearWifiMoveFailures()
        _uiState.update { it.copy(wifiMoveFailures = emptyMap()) }
        refresh()
    }

    /**
     * Writes a plain JSON bundle for the Linux CLI: device IDs, local keys, LAN addresses, protocol versions and DP
     * schemas. Control on Linux then runs directly over the LAN, with no account or cloud session involved.
     */
    fun exportLinuxBundle() {
        val devices = _uiState.value.account?.devices.orEmpty()
        if (devices.isEmpty()) {
            _uiState.update { it.copy(linuxExportPath = null, linuxExportError = "No paired devices to export yet.") }
            return
        }
        viewModelScope.launch {
            try {
                val path = withContext(Dispatchers.IO) {
                    val root = JSONObject(true)
                    root["format"] = "relsc-export"
                    root["version"] = 1
                    root["exportedAt"] = System.currentTimeMillis() / 1000
                    val array = JSONArray()
                    devices.forEach { device ->
                        val report = store.loadNetworkReport(device.deviceId)
                        val item = JSONObject(true)
                        item["id"] = device.deviceId
                        item["name"] = device.name
                        item["productId"] = device.productId
                        item["category"] = device.activated.category
                        item["localKey"] = device.activated.localKey
                        item["mac"] = device.capabilities.mac
                        item["ip"] = report?.ip ?: device.activated.ip
                        item["version"] = report?.protocolVersion
                        item["productKey"] = report?.productKey
                        item["uuid"] = report?.uuid
                        val points = JSONArray()
                        device.capabilities.dataPoints.forEach { point ->
                            val dp = JSONObject(true)
                            dp["id"] = point.id
                            dp["code"] = point.code
                            dp["name"] = point.name
                            dp["mode"] = point.mode
                            dp["type"] = point.type
                            dp["schemaType"] = point.schemaType
                            dp["property"] = point.propertyJson
                            points.add(dp)
                        }
                        item["dataPoints"] = points
                        array.add(item)
                    }
                    root["devices"] = array
                    val dir = getApplication<Application>().getExternalFilesDir(null)
                        ?: throw IOException("External files directory is unavailable")
                    val file = File(dir, "relsc-export.json")
                    file.writeText(root.toJSONString())
                    file.absolutePath
                }
                _uiState.update { it.copy(linuxExportPath = path, linuxExportError = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(linuxExportPath = null, linuxExportError = e.message ?: "Export failed") }
            }
        }
    }

    /** Syncs the saved account from storage without touching ThingHomeSdk (e.g. after Pair tab upgrades or resets it). */
    fun reloadSavedAccount() {
        val saved = repository.savedAccount()
        val existing = _uiState.value.account
        _uiState.update { state ->
            state.copy(
                account = saved?.let {
                    if (existing?.saved == it) existing.copy(dataCenter = store.loadDataCenter(it.account.uid))
                    else AccountDevicesState(
                        it,
                        store.loadDataCenter(it.account.uid),
                        loading = false,
                        devices = store.loadCachedDevices(it.account.uid)
                    )
                }
            )
        }
    }

    fun refresh() {
        // Don't interrupt an already-running refresh (for example switching to Devices right after app launch).
        if (refreshJob?.isActive == true) return
        val saved = repository.savedAccount()
        val existing = _uiState.value.account
        _uiState.update { state ->
            state.copy(
                account = saved?.let {
                    val cached = if (existing?.saved == it) existing.devices else store.loadCachedDevices(it.account.uid)
                    AccountDevicesState(it, store.loadDataCenter(it.account.uid), loading = true, devices = cached)
                },
                refreshing = saved != null,
                // Asked again below: Settings may hold another Wi-Fi by now.
                deviceWifi = emptyMap(),
                wifiChecked = false,
                wifiSent = emptySet(),
                actionError = null
            )
        }
        if (saved == null) return
        // A newer refresh replaces one still running, so the list never settles on the older answer.
        refreshJob?.cancel()
        followUpJob?.cancel()
        refreshJob = viewModelScope.launch {
            // The cached list is checked right away; signing in to Tuya takes seconds.
            val cached = launch { checkOnline() }
            loadDevices(saved)
            saveNumberedNames()
            _uiState.update { it.copy(refreshing = false) }
            cached.join()
            checkOnline()
            followUpJob = viewModelScope.launch {
                findMovedDevices()
                checkDeviceWifi(saved)
            }
        }
    }

    // A device that stopped answering at its saved address may only have been given another one by DHCP. One listen
    // for Tuya's LAN announcements finds all of them, where opening each device would look for one at a time.
    private suspend fun findMovedDevices() {
        if (!onLocalNetwork()) return
        val state = _uiState.value
        val candidates = withContext(Dispatchers.IO) {
            state.account?.devices.orEmpty().map { it.deviceId }
                .filter { state.online[it] != true && store.loadNetworkReport(it) != null }
                .toSet()
        }
        if (candidates.isEmpty()) return
        val found = try {
            withContext(Dispatchers.IO) { TuyaLanScanner.findDevices(candidates, MOVED_DEVICE_LISTEN_MILLIS) }
        } catch (e: IOException) {
            _uiState.update { it.copy(actionError = "Could not look for devices at a new address: ${e.message}") }
            return
        }
        for ((id, address) in found) {
            withContext(Dispatchers.IO) {
                val report = checkNotNull(store.loadNetworkReport(id)) { "No network report for $id" }
                store.releaseAddress(address.ip, id)
                // The ports a device had open go with it to its new address. Probing them again here can collide with
                // the online check, and most Tuya devices take one local connection at a time. Only a report without
                // any, as releaseAddress leaves it, is filled in.
                val openPorts = report.openPorts.ifEmpty { PortScanner.scanPorts(address.ip, PortScanner.QUICK_CHECK_PORTS) }
                store.saveNetworkReport(id, report.copy(
                    ip = address.ip,
                    addressSource = AddressSource.TUYA_LAN,
                    protocolVersion = address.protocolVersion ?: report.protocolVersion,
                    productKey = address.productKey ?: report.productKey,
                    uuid = address.uuid ?: report.uuid,
                    openPorts = openPorts
                ))
            }
            // It announced itself from that address just now.
            _uiState.update { it.copy(online = it.online + (id to true)) }
        }
    }

    // Tuya's LAN discovery is a broadcast; away from Wi-Fi and Ethernet there is no local network to send it on.
    private fun onLocalNetwork(): Boolean {
        val connectivity = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        // Null when the phone has no network at all.
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    // One question per device that can answer it, each sent through Tuya's cloud.
    private suspend fun checkDeviceWifi(saved: SavedTuyaAccount) {
        val entry = _uiState.value.account ?: return
        // A failed account shows its cached list; the Tuya SDK holds none of those devices.
        if (entry.error != null) return
        val homeSsid = store.loadSettings().homeWifiSsid
        val reported = mutableMapOf<String, DeviceWifi>()
        for (device in entry.devices.orEmpty()) {
            try {
                val wifi = sdkLock.withLock { repository.deviceWifi(saved.account, device.deviceId) } ?: continue
                reported[device.deviceId] = wifi
            } catch (e: TuyaSdkException) {
                _uiState.update { it.copy(actionError = "${device.name} did not report its Wi-Fi: ${e.message}") }
            }
        }
        _uiState.update { it.copy(deviceWifi = reported, wifiChecked = true, homeWifiSsid = homeSsid) }
    }

    /**
     * Sends the home Wi-Fi in Settings to every device not known to be on it, one after the other: through Tuya's cloud
     * for devices that reported another network, over the local network for devices that could not report one.
     */
    fun moveToHomeWifi() {
        val state = _uiState.value
        val saved = checkNotNull(state.account) { "No Tuya account is loaded" }.saved
        val cloud = state.wifiMismatches
        val lan = state.wifiUnknown
        check(cloud.isNotEmpty() || lan.isNotEmpty()) { "No device to move" }
        check(state.movingWifiDevice == null) { "A Wi-Fi move is already running" }
        val settings = store.loadSettings()
        check(settings.homeWifiSsid == state.homeWifiSsid) { "The home Wi-Fi changed after the devices were asked" }
        viewModelScope.launch {
            for (device in cloud) {
                _uiState.update { it.copy(movingWifiDevice = device.name) }
                try {
                    sdkLock.withLock {
                        repository.switchDeviceWifi(saved.account, device.deviceId, settings.homeWifiSsid, settings.homeWifiPassword)
                    }
                    wifiMoved(device.deviceId)
                } catch (e: TuyaSdkException) {
                    wifiMoveFailed(device.deviceId, "Tuya's cloud refused: ${e.message}")
                }
            }
            if (lan.isNotEmpty()) moveOverLan(lan, settings.homeWifiSsid, settings.homeWifiPassword)
            _uiState.update { it.copy(movingWifiDevice = null) }
        }
    }

    private suspend fun moveOverLan(devices: List<TuyaManagedDevice>, ssid: String, password: String) {
        if (!onLocalNetwork()) {
            devices.forEach { wifiMoveFailed(it.deviceId, "The phone is not on a local network") }
            return
        }
        _uiState.update { it.copy(movingWifiDevice = "devices on the local network") }
        // Where each device answers right now; one that stays silent is tried at the address saved at its last scan.
        val heard = try {
            withContext(Dispatchers.IO) { TuyaLanScanner.findDevices(devices.map { it.deviceId }.toSet(), MOVED_DEVICE_LISTEN_MILLIS) }
        } catch (e: IOException) {
            devices.forEach { wifiMoveFailed(it.deviceId, "Could not listen for devices: ${e.message}") }
            return
        }
        for (device in devices) {
            _uiState.update { it.copy(movingWifiDevice = device.name) }
            val report = withContext(Dispatchers.IO) { store.loadNetworkReport(device.deviceId) }
            val ip = heard[device.deviceId]?.ip ?: report?.ip
            val version = heard[device.deviceId]?.protocolVersion ?: report?.protocolVersion
            val failure = when {
                ip == null -> "No local address known. Open the device to find it"
                version == null -> "Its local protocol version is unknown. Open the device to scan it"
                version !in TuyaLanWifi.VERSIONS -> "Local protocol $version can't take a Wi-Fi change"
                else -> try {
                    val reply = withContext(Dispatchers.IO) {
                        TuyaLanWifi.send(ip, version, device.activated.localKey, ssid, password)
                    }
                    if (reply.accepted) null else "It refused the Wi-Fi change" + reply.text.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                } catch (e: IOException) {
                    "Could not reach it at $ip: ${e.message}"
                }
            }
            if (failure == null) wifiMoved(device.deviceId) else wifiMoveFailed(device.deviceId, failure)
        }
    }

    private suspend fun wifiMoved(deviceId: String) {
        withContext(Dispatchers.IO) { store.clearWifiMoveFailure(deviceId) }
        _uiState.update { it.copy(wifiSent = it.wifiSent + deviceId, wifiMoveFailures = it.wifiMoveFailures - deviceId) }
    }

    private suspend fun wifiMoveFailed(deviceId: String, reason: String) {
        withContext(Dispatchers.IO) { store.saveWifiMoveFailure(deviceId, reason) }
        _uiState.update { it.copy(wifiMoveFailures = it.wifiMoveFailures + (deviceId to reason)) }
    }

    private suspend fun checkOnline() {
        val ids = _uiState.value.account?.devices.orEmpty().map { it.deviceId }
        val checked = coroutineScope {
            ids.map { id -> async { id to PortScanner.isOnline(withContext(Dispatchers.IO) { store.loadNetworkReport(id) }) } }.awaitAll()
        }
        _uiState.update { state -> state.copy(online = checked.mapNotNull { (id, online) -> online?.let { id to it } }.toMap()) }
    }

    // Saved to Tuya once, so a device paired later can never shift the numbers of the ones already there.
    private suspend fun saveNumberedNames() {
        val entry = _uiState.value.account ?: return
        // A failed account shows its cached list, which may no longer match Tuya.
        if (entry.error != null) return
        val saved = entry.saved
        val names = numberedDuplicateNames(entry.devices.orEmpty())
        for (device in entry.devices.orEmpty()) {
            val name = names[device.deviceId] ?: continue
            try {
                sdkLock.withLock { repository.renameDevice(saved.account, device.deviceId, name) }
            } catch (e: TuyaSdkException) {
                _uiState.update { it.copy(actionError = "\"${device.name}\" could not be numbered: ${e.message}") }
                return
            }
            val renamed = device.copy(name = name, activated = device.activated.copy(name = name))
            val devices = checkNotNull(_uiState.value.account?.devices)
                .map { if (it.deviceId == device.deviceId) renamed else it }
            updateAccount(saved) { it.copy(devices = devices) }
            val titles = withContext(Dispatchers.IO) {
                store.saveCachedDevices(saved.account.uid, devices)
                entryTitles(name, store.loadIntegrationOptions(device.deviceId))
            }
            if (titles.isEmpty() || !store.loadSettings().homeAssistantConfigured) continue
            try {
                withContext(Dispatchers.IO) { homeAssistantClient.renameEntries(device.deviceId, titles) }
            } catch (e: HomeAssistantException) {
                _uiState.update { it.copy(actionError = "$name was renamed in Tuya, but not in Home Assistant: ${e.publicMessage}") }
            }
        }
    }

    private suspend fun loadDevices(saved: SavedTuyaAccount) {
        val result = try {
            val devices = sdkLock.withLock {
                try {
                    repository.listDevices(saved.account)
                } catch (e: TuyaSdkException) {
                    // 102 and session-expired errors can come from a stale cached session; re-login once when possible.
                    val retryable = e.code == "102" || (saved.kind == TuyaAccountKind.USER && isSessionExpiredError(e.code))
                    if (!retryable) throw e
                    repository.listDevices(saved.account, forceRefresh = true)
                }
            }
            withContext(Dispatchers.IO) { store.saveCachedDevices(saved.account.uid, devices) }
            Result.success(devices)
        } catch (e: TuyaSdkException) {
            Result.failure(e)
        }
        val failure = result.exceptionOrNull() as? TuyaSdkException
        val expired = failure != null && saved.kind == TuyaAccountKind.TEMPORARY && isSessionExpiredError(failure.code)
        updateAccount(saved) {
            it.copy(
                dataCenter = store.loadDataCenter(saved.account.uid),
                loading = false,
                devices = result.getOrNull() ?: it.devices,
                error = result.exceptionOrNull()?.message,
                sessionExpired = expired
            )
        }
    }

    private fun updateAccount(saved: SavedTuyaAccount, transform: (AccountDevicesState) -> AccountDevicesState) {
        _uiState.update { state ->
            val current = state.account
            if (current != null && current.saved == saved) state.copy(account = transform(current)) else state
        }
    }

    fun requestUnpair(saved: SavedTuyaAccount, deviceId: String, name: String) =
        _uiState.update { it.copy(confirmation = MyDevicesConfirmation.Unpair(saved, deviceId, name)) }

    fun toggleUnpairHomeAssistant() = _uiState.update {
        val unpair = it.confirmation as MyDevicesConfirmation.Unpair
        it.copy(confirmation = unpair.copy(removeFromHomeAssistant = !unpair.removeFromHomeAssistant))
    }

    fun requestForget(saved: SavedTuyaAccount) {
        val entry = checkNotNull(_uiState.value.account?.takeIf { it.saved == saved }) { "Account ${saved.account.uid} is not active" }
        // Forgetting an active account with devices would leave them unmanageable; an expired guest session is already dead.
        check(entry.devices.isNullOrEmpty() || entry.sessionExpired) { "${saved.account.uid} still has devices" }
        _uiState.update { it.copy(confirmation = MyDevicesConfirmation.Forget(saved, entry.sessionExpired)) }
    }

    fun dismissConfirmation() = _uiState.update { it.copy(confirmation = null) }

    fun confirm() {
        val confirmation = checkNotNull(_uiState.value.confirmation) { "No confirmation pending" }
        _uiState.update { it.copy(confirmation = null) }
        when (confirmation) {
            is MyDevicesConfirmation.Forget -> viewModelScope.launch {
                sdkLock.withLock { repository.forgetAccount(confirmation.saved) }
                refresh()
            }
            is MyDevicesConfirmation.Unpair -> unpair(confirmation)
        }
    }

    private fun unpair(confirmation: MyDevicesConfirmation.Unpair) {
        val deviceId = confirmation.deviceId
        _uiState.update { it.copy(unpairingDeviceId = deviceId, actionError = null) }
        viewModelScope.launch {
            if (confirmation.removeFromHomeAssistant && store.loadSettings().homeAssistantConfigured) {
                try {
                    withContext(Dispatchers.IO) {
                        homeAssistantClient.removeDevice(
                            deviceId,
                            store.integrationEntryIds(deviceId),
                            listOf("${confirmation.name} Main", "${confirmation.name} Substream")
                        )
                    }
                } catch (e: HomeAssistantException) {
                    _uiState.update {
                        it.copy(unpairingDeviceId = null, actionError = "Home Assistant cleanup failed, so the device was not unpaired: ${e.publicMessage}")
                    }
                    return@launch
                }
            }
            try {
                sdkLock.withLock { repository.removeDevice(confirmation.saved.account, deviceId) }
            } catch (e: TuyaSdkException) {
                _uiState.update { it.copy(unpairingDeviceId = null, actionError = e.message) }
                return@launch
            }
            withContext(Dispatchers.IO) { store.forgetDevice(deviceId) }
            _uiState.update { it.copy(unpairingDeviceId = null) }
            refresh()
        }
    }

    fun openBackupDialog() = _uiState.update {
        it.copy(backupDialogOpen = true, backupPassphrase = "", backupPassphraseConfirm = "", backupError = null, backupExported = false)
    }

    fun dismissBackupDialog() = _uiState.update {
        it.copy(backupDialogOpen = false, backupPassphrase = "", backupPassphraseConfirm = "")
    }

    fun onBackupPassphraseChange(value: String) = _uiState.update { it.copy(backupPassphrase = value) }

    fun onBackupPassphraseConfirmChange(value: String) = _uiState.update { it.copy(backupPassphraseConfirm = value) }

    /** Closes the dialog but keeps the passphrase until the file picker returns. */
    fun startBackupExport() {
        val state = _uiState.value
        check(state.backupPassphrase.isEmpty() || state.backupPassphrase.length >= MIN_BACKUP_PASSPHRASE_LENGTH) { "Backup passphrase too short" }
        check(state.backupPassphrase == state.backupPassphraseConfirm) { "Backup passphrases differ" }
        _uiState.update { it.copy(backupDialogOpen = false, backupExportPending = true) }
    }

    fun onBackupFileChosen(uri: Uri?) {
        val state = _uiState.value
        _uiState.update { it.copy(backupPassphrase = "", backupPassphraseConfirm = "", backupExportPending = false) }
        if (uri == null) return
        if (!state.backupExportPending) {
            _uiState.update { it.copy(backupError = "The app restarted while choosing the file. Export the settings again.") }
            return
        }
        val passphrase = state.backupPassphrase.ifEmpty { null }
        val account = repository.savedAccount()
        _uiState.update { it.copy(exportingBackup = true, backupError = null, backupExported = false) }
        viewModelScope.launch {
            val json = withContext(Dispatchers.Default) { settingsBackup.export(passphrase, account) }
            try {
                withContext(Dispatchers.IO) {
                    val output = checkNotNull(getApplication<Application>().contentResolver.openOutputStream(uri, "wt")) {
                        "No output stream for $uri"
                    }
                    output.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }
            } catch (e: IOException) {
                _uiState.update { it.copy(exportingBackup = false, backupError = "Could not write the settings file: ${e.message}") }
                return@launch
            }
            _uiState.update { it.copy(exportingBackup = false, backupExported = true) }
        }
    }

    fun onImportFileChosen(uri: Uri?) {
        if (uri == null) return
        _uiState.update { it.copy(backupError = null, backupExported = false, settingsImported = false) }
        viewModelScope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    val input = checkNotNull(getApplication<Application>().contentResolver.openInputStream(uri)) { "No input stream for $uri" }
                    input.use { it.readBytes().toString(Charsets.UTF_8) }
                }
                val needsPassphrase = settingsBackup.needsPassphrase(json)
                _uiState.update { it.copy(importJson = json, importNeedsPassphrase = needsPassphrase, importPassphrase = "", importError = null) }
            } catch (e: IOException) {
                _uiState.update { it.copy(backupError = "Could not read the settings file: ${e.message}") }
            } catch (e: SettingsFileException) {
                _uiState.update { it.copy(backupError = e.message) }
            }
        }
    }

    fun onImportPassphraseChange(value: String) = _uiState.update { it.copy(importPassphrase = value, importError = null) }

    fun dismissImport() = _uiState.update { it.copy(importJson = null, importPassphrase = "", importError = null) }

    fun confirmImport(onImported: () -> Unit) {
        val state = _uiState.value
        val json = checkNotNull(state.importJson) { "No settings file is waiting to be imported" }
        check(!state.importing) { "An import is already running" }
        val passphrase = if (state.importNeedsPassphrase) state.importPassphrase else null
        _uiState.update { it.copy(importing = true, importError = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) { settingsBackup.restore(json, passphrase) }
            } catch (e: SettingsFileException) {
                _uiState.update { it.copy(importing = false, importError = e.message) }
                return@launch
            }
            sdkLock.withLock { clearSessionLocally() }
            _uiState.update { it.copy(importing = false, importJson = null, importPassphrase = "", settingsImported = true) }
            refresh()
            onImported()
        }
    }
}
