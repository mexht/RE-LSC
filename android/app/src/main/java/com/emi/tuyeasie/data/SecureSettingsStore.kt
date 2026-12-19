package com.emi.tuyeasie.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

data class AppSettings(
    val hassUrl: String = "",
    val adminToken: String = "",
    val countryCode: String = "55",
    val homeWifiSsid: String = "",
    val homeWifiPassword: String = ""
) {
    // Home Assistant is optional: without a URL and token, devices are only paired with Tuya.
    val homeAssistantConfigured: Boolean
        get() = hassUrl.isNotBlank() && adminToken.isNotBlank()
}

data class ActivatedDevice(
    val deviceId: String,
    val localKey: String,
    val name: String,
    val productId: String,
    val category: String?,
    val ip: String?,
    // Tuya's product image; null when the bean that produced this device carried none.
    val iconUrl: String? = null
)

// countryCode picks the Tuya data center the account lives in, so it is fixed when the account is created.
data class TuyaAccount(
    val uid: String,
    val password: String,
    val countryCode: String
) {
    override fun toString() = "TuyaAccount(uid=$uid, password=[redacted], countryCode=$countryCode)"
}

data class OnvifRecord(
    val deviceId: String,
    val address: String,
    val username: String,
    val password: String,
    val mainUrl: String,
    val subUrl: String?,
    val destination: String? = null,
    val registered: Boolean = false,
    val mainCodec: String? = null,
    val mainResolution: String? = null,
    val subCodec: String? = null,
    val subResolution: String? = null,
    // Home Assistant config entries created for this feed, removed again when the device is unpaired.
    val entryIds: List<String> = emptyList(),
    val verified: Boolean
) {
    override fun toString() =
        "OnvifRecord(deviceId=$deviceId, address=$address, username=$username, password=[redacted], " +
            "mainUrl=[redacted], subUrl=[redacted], destination=$destination, registered=$registered, " +
            "mainCodec=$mainCodec, mainResolution=$mainResolution, subCodec=$subCodec, subResolution=$subResolution, " +
            "entryIds=$entryIds, verified=$verified)"
}

class SecureSettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val masterKey = MasterKey.Builder(appContext)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    private val preferences = EncryptedSharedPreferences.create(
        appContext,
        "tuya_onboarding_secure_settings",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    init {
        removeStaleKeys()
    }

    private fun removeStaleKeys() {
        val keys = preferences.all.keys
        val currentUid = if (preferences.contains(KEY_TUYA_KIND)) preferences.getString(KEY_TUYA_UID, null) else null
        val stale = keys.filter { key ->
            key in STALE_KEYS ||
                key.startsWith(STALE_EXTRA_PASSWORD_PREFIX) ||
                (key.startsWith(KEY_CACHED_DEVICES_PREFIX) && key != KEY_CACHED_DEVICES_PREFIX + currentUid) ||
                (key.startsWith(KEY_DATA_CENTER_PREFIX) && key != KEY_DATA_CENTER_PREFIX + currentUid)
        }.toMutableList()
        if (currentUid == null && preferences.contains(KEY_TUYA_UID)) {
            stale += listOf(KEY_TUYA_UID, KEY_TUYA_PASSWORD, KEY_TUYA_COUNTRY_CODE, KEY_TUYA_USER)
        }
        val toRemove = stale.filter { it in keys }
        if (toRemove.isEmpty()) return
        val editor = preferences.edit()
        toRemove.forEach(editor::remove)
        check(editor.commit()) { "Unable to remove stale settings" }
    }

    fun isSetupCompleted(): Boolean = preferences.getBoolean(KEY_SETUP_COMPLETED, false)

    fun markSetupCompleted() {
        check(preferences.edit().putBoolean(KEY_SETUP_COMPLETED, true).commit()) {
            "Unable to persist setup completion"
        }
    }

    fun loadSettings(): AppSettings = AppSettings(
        hassUrl = preferences.getString(KEY_HASS_URL, "").orEmpty(),
        adminToken = preferences.getString(KEY_ADMIN_TOKEN, "").orEmpty(),
        countryCode = preferences.getString(KEY_COUNTRY_CODE, "55").orEmpty(),
        homeWifiSsid = preferences.getString(KEY_WIFI_SSID, "").orEmpty(),
        homeWifiPassword = preferences.getString(KEY_WIFI_PASSWORD, "").orEmpty()
    )

    fun saveSettings(settings: AppSettings) {
        val committed = preferences.edit()
            .putString(KEY_HASS_URL, settings.hassUrl)
            .putString(KEY_ADMIN_TOKEN, settings.adminToken)
            .putString(KEY_COUNTRY_CODE, settings.countryCode)
            .putString(KEY_WIFI_SSID, settings.homeWifiSsid)
            .putString(KEY_WIFI_PASSWORD, settings.homeWifiPassword)
            .commit()
        check(committed) { "Unable to persist encrypted settings" }
    }

    // The temporary guest account's SDK User JSON, which loginSuccess() restores without a cloud login.
    fun loadTuyaUserJson(): String? = preferences.getString(KEY_TUYA_USER, null)

    fun loadTuyaAccount(): SavedTuyaAccount? {
        val uid = preferences.getString(KEY_TUYA_UID, null) ?: return null
        val kindName = preferences.getString(KEY_TUYA_KIND, null) ?: return null
        val account = TuyaAccount(
            uid = uid,
            password = checkNotNull(preferences.getString(KEY_TUYA_PASSWORD, null)) { "Stored Tuya account has no password" },
            countryCode = checkNotNull(preferences.getString(KEY_TUYA_COUNTRY_CODE, null)) { "Stored Tuya account has no country code" }
        )
        return SavedTuyaAccount(TuyaAccountKind.valueOf(kindName), account)
    }

    fun saveTuyaAccount(saved: SavedTuyaAccount, userJson: String? = null) {
        val previousUid = preferences.getString(KEY_TUYA_UID, null)
        val editor = preferences.edit()
            .putString(KEY_TUYA_KIND, saved.kind.name)
            .putString(KEY_TUYA_UID, saved.account.uid)
            .putString(KEY_TUYA_PASSWORD, saved.account.password)
            .putString(KEY_TUYA_COUNTRY_CODE, saved.account.countryCode)
        if (userJson != null) editor.putString(KEY_TUYA_USER, userJson) else editor.remove(KEY_TUYA_USER)
        if (previousUid != null && previousUid != saved.account.uid) {
            editor.remove(KEY_CACHED_DEVICES_PREFIX + previousUid).remove(KEY_DATA_CENTER_PREFIX + previousUid)
        }
        check(editor.commit()) { "Unable to persist Tuya account" }
    }

    /** Moves cached device list and data center when a guest account upgrades in place to an email account. */
    fun remapAccountData(fromUid: String, toUid: String) {
        if (fromUid == toUid) return
        val editor = preferences.edit()
        preferences.getString(KEY_CACHED_DEVICES_PREFIX + fromUid, null)?.let {
            editor.putString(KEY_CACHED_DEVICES_PREFIX + toUid, it)
        }
        preferences.getString(KEY_DATA_CENTER_PREFIX + fromUid, null)?.let {
            editor.putString(KEY_DATA_CENTER_PREFIX + toUid, it)
        }
        editor.remove(KEY_CACHED_DEVICES_PREFIX + fromUid).remove(KEY_DATA_CENTER_PREFIX + fromUid)
        check(editor.commit()) { "Unable to remap Tuya account cache" }
    }

    // Tuya's code for the data center the account last signed in to, such as "EU"; null until it has signed in.
    fun loadDataCenter(accountUid: String): String? = preferences.getString(KEY_DATA_CENTER_PREFIX + accountUid, null)

    fun saveDataCenter(accountUid: String, regionCode: String) {
        check(preferences.edit().putString(KEY_DATA_CENTER_PREFIX + accountUid, regionCode).commit()) {
            "Unable to persist the Tuya data center"
        }
    }

    fun deleteTuyaAccount(expectedUid: String? = null) {
        val uid = preferences.getString(KEY_TUYA_UID, null)
        if (expectedUid != null && uid != expectedUid) return
        val editor = preferences.edit()
            .remove(KEY_TUYA_KIND)
            .remove(KEY_TUYA_UID)
            .remove(KEY_TUYA_PASSWORD)
            .remove(KEY_TUYA_COUNTRY_CODE)
            .remove(KEY_TUYA_USER)
        if (uid != null) editor.remove(KEY_CACHED_DEVICES_PREFIX + uid).remove(KEY_DATA_CENTER_PREFIX + uid)
        check(editor.commit()) { "Unable to delete Tuya account" }
    }

    fun loadOnvifRecord(deviceId: String): OnvifRecord? {
        val address = preferences.getString(onvifKey(deviceId, "address"), null) ?: return null
        fun required(field: String) = checkNotNull(preferences.getString(onvifKey(deviceId, field), null)) {
            "Stored ONVIF record for $deviceId has no $field"
        }
        return OnvifRecord(
            deviceId = deviceId,
            address = address,
            // Records stored before usernames were kept all used the cameras' fixed "admin" user.
            username = preferences.getString(onvifKey(deviceId, "username"), "admin")!!.ifEmpty { "admin" },
            password = required("password").ifEmpty { "admin" },
            mainUrl = required("main_url"),
            // Single-stream devices have no substream.
            subUrl = preferences.getString(onvifKey(deviceId, "sub_url"), null),
            destination = preferences.getString(onvifKey(deviceId, "destination"), null),
            registered = preferences.getBoolean(onvifKey(deviceId, "registered"), false),
            mainCodec = preferences.getString(onvifKey(deviceId, "main_codec"), null),
            mainResolution = preferences.getString(onvifKey(deviceId, "main_resolution"), null),
            subCodec = preferences.getString(onvifKey(deviceId, "sub_codec"), null),
            subResolution = preferences.getString(onvifKey(deviceId, "sub_resolution"), null),
            entryIds = preferences.getString(onvifKey(deviceId, "entry_ids"), "")!!.split(',').filter { it.isNotEmpty() },
            // Records stored before this flag existed were only ever saved after full verification.
            verified = preferences.getBoolean(onvifKey(deviceId, "verified"), true)
        )
    }

    fun loadOnvifRecords(): List<OnvifRecord> =
        preferences.all.keys
            .filter { it.startsWith(ONVIF_PREFIX) && it.endsWith(ONVIF_ADDRESS_SUFFIX) }
            .map { key ->
                val deviceId = key.removePrefix(ONVIF_PREFIX).removeSuffix(ONVIF_ADDRESS_SUFFIX)
                checkNotNull(loadOnvifRecord(deviceId)) { "ONVIF record for $deviceId vanished while loading" }
            }

    fun loadPendingOnvifPassword(deviceId: String): String? =
        preferences.getString(onvifKey(deviceId, "pending_password"), null)

    fun loadPendingOnvifUsername(deviceId: String): String? =
        preferences.getString(onvifKey(deviceId, "pending_username"), null)

    /** Credentials entered for a device that has no ONVIF record yet; saving a record clears them. */
    fun saveOnvifCredentials(deviceId: String, username: String, password: String) {
        val committed = preferences.edit()
            .putString(onvifKey(deviceId, "pending_username"), username)
            .putString(onvifKey(deviceId, "pending_password"), password)
            .commit()
        check(committed) { "Unable to persist ONVIF credentials" }
    }

    fun savePendingOnvifPassword(deviceId: String, password: String) {
        val committed = preferences.edit()
            .putString(onvifKey(deviceId, "pending_password"), password)
            .commit()
        check(committed) { "Unable to persist pending ONVIF password" }
    }

    fun saveOnvifRecord(record: OnvifRecord) {
        val committed = preferences.edit()
            .remove(onvifKey(record.deviceId, "pending_password"))
            .remove(onvifKey(record.deviceId, "pending_username"))
            .putString(onvifKey(record.deviceId, "address"), record.address)
            .putString(onvifKey(record.deviceId, "username"), record.username)
            .putString(onvifKey(record.deviceId, "password"), record.password)
            .putString(onvifKey(record.deviceId, "main_url"), record.mainUrl)
            .apply {
                // A null string would be stored as a null entry, which the secret redaction can't read.
                if (record.subUrl == null) remove(onvifKey(record.deviceId, "sub_url"))
                else putString(onvifKey(record.deviceId, "sub_url"), record.subUrl)
            }
            .putString(onvifKey(record.deviceId, "destination"), record.destination)
            .putBoolean(onvifKey(record.deviceId, "registered"), record.registered)
            .putString(onvifKey(record.deviceId, "main_codec"), record.mainCodec)
            .putString(onvifKey(record.deviceId, "main_resolution"), record.mainResolution)
            .putString(onvifKey(record.deviceId, "sub_codec"), record.subCodec)
            .putString(onvifKey(record.deviceId, "sub_resolution"), record.subResolution)
            .putString(onvifKey(record.deviceId, "entry_ids"), record.entryIds.joinToString(","))
            .putBoolean(onvifKey(record.deviceId, "verified"), record.verified)
            .commit()
        check(committed) { "Unable to persist ONVIF record" }
    }

    fun loadCapabilities(deviceId: String): DeviceCapabilities? {
        val raw = preferences.getString(KEY_CAPABILITIES_PREFIX + deviceId, null) ?: return null
        val json = JSONObject(raw)
        return DeviceCapabilities(
            dataPoints = readDataPointSchemas(json),
            mac = if (json.isNull("mac")) null else json.getString("mac"),
            tuyaLan = json.getBoolean("tuyaLan")
        )
    }

    fun saveCapabilities(deviceId: String, capabilities: DeviceCapabilities) {
        val json = JSONObject()
            .put("dataPoints", writeDataPointSchemas(capabilities.dataPoints))
            .put("mac", capabilities.mac ?: JSONObject.NULL)
            .put("tuyaLan", capabilities.tuyaLan)
        val committed = preferences.edit().putString(KEY_CAPABILITIES_PREFIX + deviceId, json.toString()).commit()
        check(committed) { "Unable to persist device capabilities" }
    }

    fun loadIntegrationOptions(deviceId: String): List<HaIntegrationOption> {
        val raw = preferences.getString(KEY_INTEGRATION_PREFIX + deviceId, null)
        if (raw != null) {
            val array = JSONArray(raw)
            fun JSONObject.optText(key: String): String? = if (isNull(key)) null else getString(key)
            // 2.0.0 also stored detected-but-unaddable options as REMOVED; those are no longer tracked.
            return (0 until array.length()).map(array::getJSONObject).filter { it.getString("status") != "REMOVED" }.map { item ->
                // Builds from earlier today persisted an in-progress "ADDING"; that add never finished.
                val rawStatus = item.getString("status").let { if (it == "ADDING") IntegrationStatus.AVAILABLE else IntegrationStatus.valueOf(it) }
                HaIntegrationOption(
                    key = item.getString("key"),
                    label = item.getString("label"),
                    handler = item.optText("handler"),
                    status = rawStatus,
                    entryId = item.optText("entryId"),
                    deviceRegistryId = item.optText("deviceRegistryId"),
                    openUrl = item.optText("openUrl"),
                    error = item.optText("error"),
                    updatedAt = item.getLong("updatedAt"),
                    profile = item.optJSONObject("profile")?.let(::readProfileOption)
                )
            }
        }
        val legacy = loadOnvifRecord(deviceId) ?: return emptyList()
        if (legacy.entryIds.isEmpty() && legacy.destination == null) return emptyList()
        val migrated = buildList {
            legacy.entryIds.forEachIndexed { index, entryId ->
                val key = when (legacy.destination) {
                    "tuya_local" -> IntegrationKeys.TUYA_LOCAL
                    "onvif" -> IntegrationKeys.ONVIF
                    "generic_camera" -> if (index == 0) IntegrationKeys.GENERIC else "generic_substream"
                    else -> if (index == 0) IntegrationKeys.GENERIC else "legacy_entry_$index"
                }
                add(HaIntegrationOption(
                    key, key, key.takeIf { it in setOf(IntegrationKeys.TUYA_LOCAL, IntegrationKeys.ONVIF, IntegrationKeys.GENERIC) },
                    IntegrationStatus.ADDED, entryId, null, null, null, System.currentTimeMillis()
                ))
            }
        }.distinctBy { it.key }
        saveIntegrationOptions(deviceId, migrated)
        return migrated
    }

    fun saveIntegrationOptions(deviceId: String, options: List<HaIntegrationOption>) {
        val json = JSONArray(options.map(::integrationOptionJson))
        val committed = preferences.edit().putString(KEY_INTEGRATION_PREFIX + deviceId, json.toString()).commit()
        check(committed) { "Unable to persist Home Assistant options for $deviceId" }
    }

    fun updateIntegrationOption(deviceId: String, option: HaIntegrationOption) {
        val current = loadIntegrationOptions(deviceId)
        val updated = if (current.any { it.key == option.key }) current.map { if (it.key == option.key) option else it }
        else current + option
        saveIntegrationOptions(deviceId, updated)
    }

    fun integrationEntryIds(deviceId: String): List<String> =
        (loadIntegrationOptions(deviceId).mapNotNull { it.entryId } + loadOnvifRecord(deviceId)?.entryIds.orEmpty()).distinct()

    private fun integrationOptionJson(option: HaIntegrationOption) = JSONObject()
        .put("key", option.key)
        .put("label", option.label)
        .put("handler", option.handler ?: JSONObject.NULL)
        .put("status", option.status.name)
        .put("entryId", option.entryId ?: JSONObject.NULL)
        .put("deviceRegistryId", option.deviceRegistryId ?: JSONObject.NULL)
        .put("openUrl", option.openUrl ?: JSONObject.NULL)
        .put("error", option.error ?: JSONObject.NULL)
        .put("updatedAt", option.updatedAt)
        .put("profile", option.profile?.let(::writeProfileOption) ?: JSONObject.NULL)

    private fun writeProfileOption(profile: TuyaLocalProfileOption) = JSONObject()
        .put("value", profile.value)
        .put("configType", profile.configType)
        .put("label", profile.label)

    private fun readProfileOption(json: JSONObject) = TuyaLocalProfileOption(
        value = json.getString("value"),
        configType = json.getString("configType"),
        label = json.getString("label")
    )

    private fun writeDataPointSchemas(points: List<TuyaDataPointSchema>) = JSONArray(points.map {
        JSONObject()
            .put("id", it.id)
            .put("code", it.code)
            .put("name", it.name)
            .put("mode", it.mode)
            .put("type", it.type)
            .put("propertyJson", it.propertyJson)
            .put("schemaType", it.schemaType)
    })

    private fun readDataPointSchemas(json: JSONObject): List<TuyaDataPointSchema> {
        val raw = json.get("dataPoints")
        if (raw is JSONObject) {
            return raw.keys().asSequence().map { code ->
                TuyaDataPointSchema(raw.getString(code), code, code, "ro", "unknown", "{}", "")
            }.toList()
        }
        val points = raw as JSONArray
        return (0 until points.length()).map { index ->
            val point = points.getJSONObject(index)
            TuyaDataPointSchema(
                id = point.getString("id"),
                code = point.getString("code"),
                name = point.getString("name"),
                mode = point.getString("mode"),
                type = point.getString("type"),
                propertyJson = point.getString("propertyJson"),
                schemaType = point.getString("schemaType")
            )
        }
    }

    fun loadNetworkReport(deviceId: String): NetworkReport? {
        val raw = preferences.getString(KEY_NETWORK_PREFIX + deviceId, null) ?: return null
        val json = JSONObject(raw)
        fun JSONObject.optText(name: String): String? = if (isNull(name)) null else getString(name)
        fun streams(array: JSONArray) = (0 until array.length()).map { index ->
            val stream = array.getJSONObject(index)
            DetectedStream(
                name = stream.getString("name"),
                url = stream.getString("url"),
                codec = stream.optText("codec"),
                resolution = stream.optText("resolution"),
                source = StreamSource.valueOf(stream.getString("source"))
            )
        }
        val ports = json.getJSONArray("openPorts")
        val onvif = if (json.isNull("onvif")) null else json.getJSONObject("onvif")
        return NetworkReport(
            ip = json.optText("ip"),
            addressSource = json.optText("addressSource")?.let(AddressSource::valueOf),
            protocolVersion = json.optText("protocolVersion"),
            productKey = json.optText("productKey"),
            uuid = json.optText("uuid"),
            scannedAt = json.getLong("scannedAt"),
            openPorts = (0 until ports.length()).map { index ->
                val port = ports.getJSONObject(index)
                OpenPort(port.getInt("port"), port.getString("service"), port.getString("description"), port.optText("detail"))
            },
            onvif = onvif?.let {
                OnvifInfo(
                    serviceUrl = it.getString("serviceUrl"),
                    manufacturer = it.optText("manufacturer"),
                    model = it.optText("model"),
                    firmware = it.optText("firmware"),
                    mac = it.optText("mac"),
                    authRequired = it.getBoolean("authRequired"),
                    streams = streams(it.getJSONArray("streams"))
                )
            },
            onvifError = json.optText("onvifError"),
            portScanStreams = streams(json.getJSONArray("portScanStreams")),
            // Absent or null: Tuya Local has not been asked about this device yet.
            tuyaLocalProfiles = json.optJSONArray("tuyaLocalProfiles")?.let { array ->
                (0 until array.length()).map { readProfileOption(array.getJSONObject(it)) }
            }
        )
    }

    fun saveNetworkReport(deviceId: String, report: NetworkReport) {
        fun Any?.orNull(): Any = this ?: JSONObject.NULL
        fun streams(list: List<DetectedStream>) = JSONArray(list.map {
            JSONObject()
                .put("name", it.name)
                .put("url", it.url)
                .put("codec", it.codec.orNull())
                .put("resolution", it.resolution.orNull())
                .put("source", it.source.name)
        })
        val json = JSONObject()
            .put("ip", report.ip ?: JSONObject.NULL)
            .put("addressSource", report.addressSource?.name ?: JSONObject.NULL)
            .put("protocolVersion", report.protocolVersion.orNull())
            .put("productKey", report.productKey.orNull())
            .put("uuid", report.uuid.orNull())
            .put("scannedAt", report.scannedAt)
            .put("openPorts", JSONArray(report.openPorts.map {
                JSONObject()
                    .put("port", it.port)
                    .put("service", it.service)
                    .put("description", it.description)
                    .put("detail", it.detail.orNull())
            }))
            .put("onvif", report.onvif?.let {
                JSONObject()
                    .put("serviceUrl", it.serviceUrl)
                    .put("manufacturer", it.manufacturer.orNull())
                    .put("model", it.model.orNull())
                    .put("firmware", it.firmware.orNull())
                    .put("mac", it.mac.orNull())
                    .put("authRequired", it.authRequired)
                    .put("streams", streams(it.streams))
            }.orNull())
            .put("onvifError", report.onvifError.orNull())
            .put("portScanStreams", streams(report.portScanStreams))
            .put("tuyaLocalProfiles", report.tuyaLocalProfiles?.let { JSONArray(it.map(::writeProfileOption)) } ?: JSONObject.NULL)
        val committed = preferences.edit().putString(KEY_NETWORK_PREFIX + deviceId, json.toString()).commit()
        check(committed) { "Unable to persist network report" }
    }

    /** The devices other than [deviceId] whose saved report points at [ip]. */
    private fun otherDevicesAt(ip: String, deviceId: String): List<String> = preferences.all.keys
        .filter { it.startsWith(KEY_NETWORK_PREFIX) }
        .map { it.removePrefix(KEY_NETWORK_PREFIX) }
        .filter { it != deviceId && checkNotNull(loadNetworkReport(it)) { "No network report under its own key for $it" }.ip == ip }

    /** DHCP hands a departed device's address to the next one, so two saved reports can point at the same address. */
    fun addressShared(ip: String, deviceId: String): Boolean = otherDevicesAt(ip, deviceId).isNotEmpty()

    /**
     * [deviceId] was found at [ip] by its own ID or MAC, so every other report saved with that address is stale. What
     * those reports found there belongs to [deviceId]; only what they know about their own device is kept.
     */
    fun releaseAddress(ip: String, deviceId: String) {
        otherDevicesAt(ip, deviceId).forEach { other ->
            val report = checkNotNull(loadNetworkReport(other)) { "No network report under its own key for $other" }
            saveNetworkReport(other, report.copy(
                ip = null, addressSource = null, openPorts = emptyList(), onvif = null, onvifError = null, portScanStreams = emptyList()
            ))
        }
    }

    fun loadCachedDeviceIds(): Set<String> = preferences.all.keys
        .filter { it.startsWith(KEY_CAPABILITIES_PREFIX) }
        .map { it.removePrefix(KEY_CAPABILITIES_PREFIX) }
        .toSet()

    fun loadCachedDevices(accountUid: String): List<TuyaManagedDevice>? {
        val raw = preferences.getString(KEY_CACHED_DEVICES_PREFIX + accountUid, null) ?: return null
        val array = JSONArray(raw)
        fun JSONObject.optText(name: String): String? = if (isNull(name)) null else getString(name)
        return (0 until array.length()).map { index ->
            val obj = array.getJSONObject(index)
            val deviceId = obj.getString("deviceId")
            val name = obj.getString("name")
            val productId = obj.getString("productId")
            val points = readDataPointSchemas(obj)
            val capabilities = DeviceCapabilities(
                dataPoints = points,
                mac = obj.optText("mac"),
                tuyaLan = obj.getBoolean("tuyaLan")
            )
            TuyaManagedDevice(
                deviceId = deviceId,
                name = name,
                productId = productId,
                homeName = obj.getString("homeName"),
                capabilities = capabilities,
                activated = ActivatedDevice(
                    deviceId = deviceId,
                    localKey = obj.getString("localKey"),
                    name = name,
                    productId = productId,
                    category = obj.optText("category"),
                    ip = obj.optText("ip"),
                    iconUrl = obj.optText("iconUrl")
                )
            )
        }
    }

    fun saveCachedDevices(accountUid: String, devices: List<TuyaManagedDevice>) {
        fun Any?.orNull(): Any = this ?: JSONObject.NULL
        val array = JSONArray(devices.map { device ->
            saveCapabilities(device.deviceId, device.capabilities)
            JSONObject()
                .put("deviceId", device.deviceId)
                .put("name", device.name)
                .put("productId", device.productId)
                .put("homeName", device.homeName)
                .put("iconUrl", device.activated.iconUrl.orNull())
                .put("localKey", device.activated.localKey)
                .put("category", device.activated.category.orNull())
                .put("ip", device.activated.ip.orNull())
                .put("dataPoints", writeDataPointSchemas(device.capabilities.dataPoints))
                .put("mac", device.capabilities.mac.orNull())
                .put("tuyaLan", device.capabilities.tuyaLan)
        })
        val committed = preferences.edit().putString(KEY_CACHED_DEVICES_PREFIX + accountUid, array.toString()).commit()
        check(committed) { "Unable to persist cached devices for $accountUid" }
    }

    /** Drops everything stored about an unpaired device. */
    fun forgetDevice(deviceId: String) {
        val editor = preferences.edit()
            .remove(KEY_CAPABILITIES_PREFIX + deviceId)
            .remove(KEY_NETWORK_PREFIX + deviceId)
            .remove(KEY_INTEGRATION_PREFIX + deviceId)
            .remove(KEY_WIFI_MOVE_FAILURE_PREFIX + deviceId)
        preferences.all.keys.filter { it.startsWith("$ONVIF_PREFIX${deviceId}_") }.forEach { editor.remove(it) }
        preferences.all.keys.filter { it.startsWith(KEY_CACHED_DEVICES_PREFIX) }.forEach { key ->
            val raw = preferences.getString(key, null) ?: return@forEach
            val array = JSONArray(raw)
            val kept = JSONArray()
            for (index in 0 until array.length()) {
                val obj = array.getJSONObject(index)
                if (obj.getString("deviceId") != deviceId) kept.put(obj)
            }
            editor.putString(key, kept.toString())
        }
        check(editor.commit()) { "Unable to forget device $deviceId" }
    }

    /** Why the last Wi-Fi move of each device failed, by device ID. Kept until a manual refresh of the Devices list. */
    fun loadWifiMoveFailures(): Map<String, String> = preferences.all.keys
        .filter { it.startsWith(KEY_WIFI_MOVE_FAILURE_PREFIX) }
        .associate { it.removePrefix(KEY_WIFI_MOVE_FAILURE_PREFIX) to checkNotNull(preferences.getString(it, null)) { "Empty $it" } }

    fun saveWifiMoveFailure(deviceId: String, reason: String) {
        check(preferences.edit().putString(KEY_WIFI_MOVE_FAILURE_PREFIX + deviceId, reason).commit()) { "Unable to persist the Wi-Fi move of $deviceId" }
    }

    fun clearWifiMoveFailure(deviceId: String) {
        check(preferences.edit().remove(KEY_WIFI_MOVE_FAILURE_PREFIX + deviceId).commit()) { "Unable to clear the Wi-Fi move of $deviceId" }
    }

    fun clearWifiMoveFailures() {
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(KEY_WIFI_MOVE_FAILURE_PREFIX) }.forEach { editor.remove(it) }
        check(editor.commit()) { "Unable to clear Wi-Fi move failures" }
    }

    private fun onvifKey(deviceId: String, field: String) = "${ONVIF_PREFIX}${deviceId}_$field"

    private fun sanitizeError(error: String?, device: ActivatedDevice): String? {
        if (error == null) return null
        val settings = loadSettings()
        var sanitized: String = error
        listOf(
            settings.adminToken,
            settings.homeWifiPassword,
            settings.homeWifiSsid,
            device.localKey,
            preferences.getString(KEY_TUYA_PASSWORD, null).orEmpty()
        ).plus(
            preferences.all
                .filterKeys {
                    it.startsWith(ONVIF_PREFIX) &&
                        (it.endsWith("_password") || it.endsWith("_main_url") || it.endsWith("_sub_url"))
                }
                .values.map { it as String }
        ).filter { it.isNotEmpty() }
            .forEach { secret -> sanitized = sanitized.replace(secret, "[redacted]") }
        return sanitized.take(MAX_ERROR_LENGTH)
    }

    private companion object {
        const val KEY_HASS_URL = "hass_url"
        const val KEY_ADMIN_TOKEN = "hass_admin_token"
        const val KEY_COUNTRY_CODE = "country_code"
        const val KEY_WIFI_SSID = "home_wifi_ssid"
        const val KEY_WIFI_PASSWORD = "home_wifi_password"
        const val KEY_SETUP_COMPLETED = "setup_completed"
        const val KEY_TUYA_KIND = "tuya_account_kind"
        const val KEY_TUYA_UID = "tuya_uid"
        const val KEY_TUYA_PASSWORD = "tuya_password"
        const val KEY_TUYA_COUNTRY_CODE = "tuya_country_code"
        const val KEY_TUYA_USER = "tuya_user_json"
        const val KEY_DATA_CENTER_PREFIX = "data_center_"
        const val STALE_EXTRA_PASSWORD_PREFIX = "extra_tuya_password_"
        val STALE_KEYS = setOf(
            "camera_account_email",
            "camera_account_password",
            "camera_account_country_code",
            "camera_account_country_code_guessed",
            "tuya_country_code_guessed",
            "extra_tuya_accounts"
        )
        const val ONVIF_PREFIX = "onvif_"
        const val ONVIF_ADDRESS_SUFFIX = "_address"
        const val KEY_CAPABILITIES_PREFIX = "capabilities_"
        const val KEY_NETWORK_PREFIX = "network_"
        const val KEY_CACHED_DEVICES_PREFIX = "cached_devices_"
        const val KEY_INTEGRATION_PREFIX = "ha_integrations_"
        const val KEY_WIFI_MOVE_FAILURE_PREFIX = "wifi_move_failure_"
        const val MAX_ERROR_LENGTH = 1000
    }
}
