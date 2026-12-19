package com.emi.tuyeasie.hass

import com.alibaba.fastjson.JSON
import com.alibaba.fastjson.JSONArray
import com.alibaba.fastjson.JSONException
import com.alibaba.fastjson.JSONObject
import com.emi.tuyeasie.data.ActivatedDevice
import com.emi.tuyeasie.data.Credentials
import com.emi.tuyeasie.data.HaEntryAssociation
import com.emi.tuyeasie.data.HaIntegrationOption
import com.emi.tuyeasie.data.IntegrationKeys
import com.emi.tuyeasie.data.NetworkReport
import com.emi.tuyeasie.data.SecureSettingsStore
import com.emi.tuyeasie.data.TuyaDataPointSchema
import com.emi.tuyeasie.data.TuyaLocalProfileOption
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class HomeAssistantError {
    UNAUTHORIZED,
    INVALID_FORMAT,
    HANDSHAKE_FAILED,
    UNSUPPORTED_PROFILE,
    NON_ADMIN,
    CONNECTION_FAILED,
    INVALID_RESPONSE,
    ENTRY_NOT_LOADED,
    TIMEOUT,
    INTERRUPTED,
    SERVER_ERROR
}

/** Tuya Local's answer for one device: a profile matched, none did, or Home Assistant could not reach the device. */
enum class TuyaLocalProbe { MATCH, NO_MATCH, UNREACHABLE }

/** A probe's answer, the protocol version that worked, and the matching profiles Tuya Local offered. */
class TuyaLocalProbeResult(
    val probe: TuyaLocalProbe,
    val protocolVersion: String?,
    val profiles: List<TuyaLocalProfileOption> = emptyList()
)

/** Result of adding or updating a Tuya Local entry, including the chosen profile and full list when select_type ran. */
class TuyaLocalAddResult(
    val association: HaEntryAssociation,
    val profile: TuyaLocalProfileOption?,
    val profiles: List<TuyaLocalProfileOption>
)

/** Store Home Assistant uses to install custom integrations: the built-in Marketplace (HA 2026.11+) or legacy HACS. */
enum class IntegrationStore(val label: String) {
    MARKETPLACE("Marketplace"),
    HACS("HACS")
}

class HomeAssistantException(
    val error: HomeAssistantError,
    val publicMessage: String,
    cause: Throwable? = null
) : Exception(publicMessage, cause)

class HomeAssistantClient(
    private val settingsStore: SecureSettingsStore,
    private val httpClient: OkHttpClient = DEFAULT_HTTP_CLIENT
) {
    // Tuya Local answers its connection form only after its own retries end. Against a device that accepts the
    // connection but never replies, that measured 30 s for most versions, 60 s for 3.22/3.42/3.52 and 395 s for 3.2.
    private val tuyaLocalConnectClient: OkHttpClient = httpClient.newBuilder().readTimeout(480, TimeUnit.SECONDS).build()

    fun availableFlowHandlers(): Set<String> {
        val response = httpRequest("GET", "/api/config/config_entries/flow_handlers", null)
        val handlers = try {
            JSON.parseArray(response)
        } catch (e: JSONException) {
            throw HomeAssistantException(HomeAssistantError.INVALID_RESPONSE, "Home Assistant returned an invalid flow handler list.", e)
        } ?: throw invalidResponse("Home Assistant returned no flow handler list.")
        return (0 until handlers.size).map { index -> handlers.getString(index) }.toSet()
    }

    private fun entryAssociation(deviceId: String, entryId: String, domain: String): HaEntryAssociation =
        openVerifiedSession().use { session ->
            checkNotNull(association(deviceRegistry(session), deviceId, entryId, domain)) { "No Home Assistant device for the new $domain entry" }
        }

    /**
     * The current device link of every entry (ID to domain) that still exists; entries deleted in Home Assistant are
     * absent, and so is a Local Tuya hub that no longer holds this device.
     */
    fun entryAssociations(deviceId: String, domains: Map<String, String>): Map<String, HaEntryAssociation> = withVerifiedSession { session ->
        val existing = configEntries(session).map { it.getString("entry_id") }.toSet()
        val registry = deviceRegistry(session)
        domains.filterKeys { it in existing }
            .mapNotNull { (entryId, domain) -> association(registry, deviceId, entryId, domain)?.let { entryId to it } }
            .toMap()
    }

    private fun configEntries(session: WebSocketSession): List<JSONObject> {
        val entries = session.callCommand("config_entries/get").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no config-entry list.")
        return (0 until entries.size).map { entries.getJSONObject(it) }
    }

    private fun deviceRegistry(session: WebSocketSession): JSONArray =
        session.callCommand("config/device_registry/list").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no device registry.")

    // One Local Tuya hub entry holds every device, so its device is found by the identifier Local Tuya gives it.
    private fun association(registry: JSONArray, deviceId: String, entryId: String, domain: String): HaEntryAssociation? {
        val devices = (0 until registry.size).map { registry.getJSONObject(it) }
        val device = if (domain == IntegrationKeys.LOCAL_TUYA) {
            devices.firstOrNull { localTuyaDevice(it, deviceId) } ?: return null
        } else devices.firstOrNull { entryId in registryEntries(it) }
        val registryId = device?.getString("id")
        val base = settingsStore.loadSettings().hassUrl.trimEnd('/')
        val openUrl = if (registryId != null) "$base/config/devices/device/$registryId"
        else "$base/config/integrations/integration/$domain#config_entry=$entryId"
        return HaEntryAssociation(entryId, registryId, openUrl)
    }

    private fun registryEntries(device: JSONObject): List<String> {
        val entries = device.getJSONArray("config_entries") ?: throw invalidResponse("A Home Assistant device has no config entries.")
        return (0 until entries.size).map { entries.getString(it) }
    }

    private fun localTuyaDevice(device: JSONObject, deviceId: String): Boolean {
        val identifiers = device.getJSONArray("identifiers") ?: throw invalidResponse("A Home Assistant device has no identifiers.")
        return (0 until identifiers.size).any { index ->
            val identifier = identifiers.getJSONArray(index)
            identifier.getString(0) == IntegrationKeys.LOCAL_TUYA && identifier.getString(1) == "local_$deviceId"
        }
    }

    fun addIntegration(
        option: HaIntegrationOption,
        device: ActivatedDevice,
        report: NetworkReport,
        credentials: Credentials?,
        dataPoints: List<TuyaDataPointSchema>
    ): HaEntryAssociation {
        val entryId = when (option.key) {
            IntegrationKeys.LOCAL_TUYA -> addLocalTuya(device, checkNotNull(report.ip) { "Local Tuya needs a LAN address" }, report.protocolVersion, dataPoints)
            "onvif" -> {
                val service = checkNotNull(report.onvif) { "No ONVIF service probe result is available" }
                val uri = java.net.URI(service.serviceUrl)
                createOnvifEntry(device.name, uri.host, if (uri.port == -1) 80 else uri.port,
                    credentials?.username ?: "admin", credentials?.password ?: "admin")
            }
            "generic" -> {
                val streams = report.onvif?.streams.orEmpty().ifEmpty { report.portScanStreams }
                check(streams.isNotEmpty()) { "No verified RTSP stream was detected" }
                val used = credentials ?: report.onvif?.credentials ?: Credentials.DEFAULT
                createCamera(device.name, streams.first().url, used.username, used.password)
            }
            else -> if (option.key.startsWith("generic:")) {
                val streams = report.onvif?.streams.orEmpty().ifEmpty { report.portScanStreams }
                val index = option.key.substringAfter(':').toInt()
                val stream = checkNotNull(streams.getOrNull(index)) { "No verified RTSP stream at index $index" }
                val used = credentials ?: report.onvif?.credentials ?: Credentials.DEFAULT
                // Stream names are firmware profile tokens such as PROFILE_001, so the entry is named by position.
                val title = if (index == 1) "${device.name} Substream" else "${device.name} Stream ${index + 1}"
                createCamera(title, stream.url, used.username, used.password)
            } else throw HomeAssistantException(HomeAssistantError.INVALID_FORMAT, "No explicit setup adapter for ${option.key}")
        }
        return entryAssociation(device.deviceId, entryId, checkNotNull(option.handler))
    }

    fun testConnection(): Boolean {
        openSession().use { session ->
            authenticate(session)
            requireAdmin(session)
            return true
        }
    }

    /**
     * Asks Tuya Local whether it has a profile for the device without adding anything: the flow connects to the
     * device and matches its data points, then is deleted before a profile is chosen.
     */
    fun probeTuyaLocal(
        device: ActivatedDevice,
        host: String,
        lanProtocolVersion: String?,
        onProgress: (String) -> Unit
    ): TuyaLocalProbeResult = withVerifiedSession { session ->
        validateDevice(device)
        if (findTuyaLocalEntryId(session, device.deviceId) != null) return@withVerifiedSession TuyaLocalProbeResult(TuyaLocalProbe.MATCH, null)
        dropTuyaLocalDiscoveries(session, device.deviceId, host)
        var step = postFlow("/api/config/config_entries/flow", mapOf("handler" to IntegrationKeys.TUYA_LOCAL))
        val flowId = step.getString("flow_id") ?: throw invalidResponse("Home Assistant returned no Tuya Local flow ID.")
        val flowPath = "/api/config/config_entries/flow/$flowId"
        try {
            if (step.getString("type") == "form" && step.getString("step_id") == "user") {
                step = postFlow(flowPath, mapOf("setup_mode" to "manual"))
            }
            requireFlowStep(step, "local")
            val (connected, protocolVersion) = connectTuyaLocal(
                flowPath,
                mapOf("device_id" to device.deviceId, "host" to host, "local_key" to device.localKey, "poll_only" to false),
                lanProtocolVersion,
                // A probe runs unasked during a scan, so it skips the versions that take a minute or more to fail.
                HomeAssistantProtocol.TUYA_LOCAL_FAST_PROTOCOLS,
                onProgress
            )
            step = connected
            // A flow that ends by itself (an abort) is already gone; one still showing a form is deleted below.
            // Both aborts come after Tuya Local's connection test passed.
            if (step.getString("type") == "abort") {
                return@withVerifiedSession when (step.getString("reason")) {
                    "not_supported" -> TuyaLocalProbeResult(TuyaLocalProbe.NO_MATCH, protocolVersion)
                    "already_configured" -> TuyaLocalProbeResult(TuyaLocalProbe.MATCH, protocolVersion)
                    else -> throw flowFailure(step)
                }
            }
            if (tuyaLocalConnectionFailed(step)) return@withVerifiedSession TuyaLocalProbeResult(TuyaLocalProbe.UNREACHABLE, null)
            val stepId = step.getString("step_id")
            if (stepId != "select_type" && stepId != "select_type_auto_detected") throw flowFailure(step)
            val profiles = HomeAssistantProtocol.tuyaLocalProfileOptions(step)
            TuyaLocalProbeResult(if (profiles.isEmpty()) TuyaLocalProbe.NO_MATCH else TuyaLocalProbe.MATCH, protocolVersion, profiles)
        } finally {
            if (step.getString("type") == "form") httpRequest("DELETE", flowPath, null)
        }
    }

    /** Which custom-integration store is loaded in Home Assistant, or null if neither Marketplace nor HACS is. */
    fun integrationStore(): IntegrationStore? = withVerifiedSession { session ->
        val loaded = configEntries(session)
            .filter { it.getString("state") == "loaded" }
            .mapNotNull { it.getString("domain") }
            .toSet()
        when {
            "marketplace" in loaded -> IntegrationStore.MARKETPLACE
            "hacs" in loaded -> IntegrationStore.HACS
            else -> null
        }
    }

    /**
     * Installs each integration through Home Assistant's Marketplace or legacy HACS. Returns whether Home Assistant
     * still needs a restart for every installed handler to become available.
     */
    fun installIntegrations(store: IntegrationStore, keys: List<String>): Boolean {
        withVerifiedSession { session ->
            when (store) {
                IntegrationStore.MARKETPLACE -> installWithMarketplace(session, keys)
                IntegrationStore.HACS -> installWithHacs(session, keys)
            }
        }
        return store == IntegrationStore.HACS || !availableFlowHandlers().containsAll(keys)
    }

    private fun installWithMarketplace(session: WebSocketSession, keys: List<String>) {
        val info = session.callCommand("marketplace/info").getJSONObject("result")
            ?: throw invalidResponse("Home Assistant Marketplace returned no info.")
        if (!info.getBooleanValue("warning_accepted")) {
            session.callCommand("marketplace/warning/accept")
        }
        for (key in keys) {
            val repository = checkNotNull(STORE_REPOSITORIES[key]) { "No Marketplace repository is known for $key" }
            val listed = storeRepository(session, "marketplace/repositories/list", repository) ?: run {
                session.callCommand("marketplace/repositories/add", mapOf("repository" to repository, "category" to "integration"))
                storeRepository(session, "marketplace/repositories/list", repository) ?: throw HomeAssistantException(
                    HomeAssistantError.SERVER_ERROR, "Marketplace could not add $repository. Check the Home Assistant logs."
                )
            }
            if (listed.getBooleanValue("installed")) continue
            val id = session.nextCommandId()
            session.send(mapOf("id" to id, "type" to "marketplace/repository/install", "repository" to listed.getString("id")))
            session.awaitResult(id, STORE_DOWNLOAD_TIMEOUT_SECONDS)
        }
    }

    private fun installWithHacs(session: WebSocketSession, keys: List<String>) {
        for (key in keys) {
            val repository = checkNotNull(STORE_REPOSITORIES[key]) { "No HACS repository is known for $key" }
            val listed = storeRepository(session, "hacs/repositories/list", repository) ?: run {
                session.callCommand("hacs/repositories/add", mapOf("repository" to repository, "category" to "integration"))
                // HACS reports a failed add as an event, not an error, so the repository's absence is the failure signal.
                storeRepository(session, "hacs/repositories/list", repository) ?: throw HomeAssistantException(
                    HomeAssistantError.SERVER_ERROR, "HACS could not add $repository. Check the HACS log in Home Assistant."
                )
            }
            if (listed.getBooleanValue("installed")) continue
            val id = session.nextCommandId()
            session.send(mapOf("id" to id, "type" to "hacs/repository/download", "repository" to listed.getString("id")))
            session.awaitResult(id, STORE_DOWNLOAD_TIMEOUT_SECONDS)
        }
    }

    private fun storeRepository(session: WebSocketSession, listCommand: String, fullName: String): JSONObject? {
        val repositories = session.callCommand(listCommand, mapOf("categories" to listOf("integration"))).getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no repository list.")
        return (0 until repositories.size).map { repositories.getJSONObject(it) }
            .firstOrNull { it.getString("full_name").equals(fullName, ignoreCase = true) }
    }

    /** Restarts Home Assistant and returns once it is back with every handler in `expected` available. */
    fun restartAndAwait(expected: Set<String>) {
        withVerifiedSession { session -> session.awaitRestart() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RESTART_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            Thread.sleep(RESTART_POLL_MILLIS)
            // While it boots, Home Assistant refuses connections or answers 5xx through a proxy; both mean "not yet".
            val handlers = try {
                availableFlowHandlers()
            } catch (e: HomeAssistantException) {
                if (e.error != HomeAssistantError.CONNECTION_FAILED && e.error != HomeAssistantError.SERVER_ERROR) throw e
                continue
            }
            if (handlers.containsAll(expected)) return
        }
        throw HomeAssistantException(
            HomeAssistantError.TIMEOUT,
            "Home Assistant did not come back with ${expected.joinToString(" and ")} within ${RESTART_TIMEOUT_SECONDS / 60} minutes."
        )
    }

    /**
     * Adds or updates the device in Home Assistant's Tuya Local integration. Picks Tuya Local's top-ranked profile by
     * default, or `preferredType` when the user chose a specific profile.
     */
    fun addTuyaLocal(
        device: ActivatedDevice,
        host: String,
        lanProtocolVersion: String?,
        preferredType: String? = null,
        onProgress: (String) -> Unit
    ): TuyaLocalAddResult = withVerifiedSession { session ->
        validateDevice(device)
        val existingId = findTuyaLocalEntryId(session, device.deviceId)
        if (existingId != null && preferredType == null) {
            updateTuyaLocalOptions(existingId, host, device.localKey, lanProtocolVersion, onProgress)
            session.callCommand("config_entries/update", mapOf("entry_id" to existingId, "title" to device.name))
            val entryId = awaitLoadedEntry(session, device)
            return@withVerifiedSession TuyaLocalAddResult(
                entryAssociation(device.deviceId, entryId, IntegrationKeys.TUYA_LOCAL),
                profile = null,
                profiles = emptyList()
            )
        }
        dropTuyaLocalDiscoveries(session, device.deviceId, host)
        var step = postFlow("/api/config/config_entries/flow", mapOf("handler" to "tuya_local"))
        val flowId = step.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no Tuya Local flow ID.")
        val flowPath = "/api/config/config_entries/flow/$flowId"
        try {
            if (step.getString("type") == "form" && step.getString("step_id") == "user") {
                step = postFlow(flowPath, mapOf("setup_mode" to "manual"))
            }
            requireFlowStep(step, "local")
            step = connectTuyaLocal(
                flowPath,
                mapOf("device_id" to device.deviceId, "host" to host, "local_key" to device.localKey, "poll_only" to false),
                lanProtocolVersion,
                HomeAssistantProtocol.TUYA_LOCAL_PROTOCOL_CYCLE,
                onProgress
            ).first
            if (tuyaLocalConnectionFailed(step)) throw tuyaLocalUnreachable(host, lanProtocolVersion)
            if (step.getString("type") == "abort") {
                if (step.getString("reason") == "not_supported") {
                    throw HomeAssistantException(
                        HomeAssistantError.UNSUPPORTED_PROFILE,
                        "The device profile is not supported by Tuya Local."
                    )
                }
                throw flowFailure(step)
            }
            val stepId = step.getString("step_id")
            if (step.getString("type") != "form" ||
                (stepId != "select_type" && stepId != "select_type_auto_detected")
            ) {
                throw flowFailure(step)
            }
            val options = HomeAssistantProtocol.tuyaLocalProfileOptions(step)
            val chosen = if (preferredType == null) options.firstOrNull() else {
                val targetConfig = preferredType.substringBefore("||")
                options.firstOrNull { it.value == preferredType || it.configType == targetConfig }
            }
            if (chosen == null) {
                throw HomeAssistantException(
                    HomeAssistantError.UNSUPPORTED_PROFILE,
                    if (preferredType == null) "Tuya Local offered no matching device profile."
                    else "Tuya Local no longer offers profile ${preferredType.substringBefore("||")} for this device."
                )
            }
            step = postFlow(flowPath, mapOf("type" to chosen.value))
            requireFlowStep(step, "choose_entities")
            val choosePayload = linkedMapOf<String, Any?>("name" to device.name)
            val schema = step.getJSONArray("data_schema")
            if (schema != null) {
                for (index in 0 until schema.size) {
                    val field = schema.getJSONObject(index) ?: continue
                    val fieldName = field.getString("name") ?: continue
                    if (fieldName != "name" && field.containsKey("default")) {
                        choosePayload[fieldName] = field.get("default")
                    }
                }
            }
            step = postFlow(flowPath, choosePayload)
            if (step.getString("type") != "create_entry") {
                throw flowFailure(step)
            }
            val entryId = awaitLoadedEntry(session, device)
            TuyaLocalAddResult(entryAssociation(device.deviceId, entryId, IntegrationKeys.TUYA_LOCAL), chosen, options)
        } finally {
            if (step.getString("type") == "form") httpRequest("DELETE", flowPath, null)
        }
    }

    /**
     * Adds the device to a Local Tuya hub entry, creating a cloud-less hub when there is none, with one entity per
     * data point. Local Tuya has no device profiles, so the entities come from the Tuya schema the app already has.
     */
    private fun addLocalTuya(device: ActivatedDevice, host: String, lanProtocolVersion: String?, dataPoints: List<TuyaDataPointSchema>): String {
        val entities = HomeAssistantProtocol.localTuyaEntities(dataPoints)
        if (entities.isEmpty()) {
            throw HomeAssistantException(HomeAssistantError.UNSUPPORTED_PROFILE, "None of this device's data points can become a Local Tuya entity.")
        }
        val hub = localTuyaHub()
        var step = postFlow("/api/config/config_entries/options/flow", mapOf("handler" to hub))
        val flowPath = "/api/config/config_entries/options/flow/" +
            (step.getString("flow_id") ?: throw invalidResponse("Home Assistant returned no Local Tuya options flow ID."))
        requireMenu(step, "init")
        step = postFlow(flowPath, mapOf("next_step_id" to "add_device"))
        requireFlowStep(step, "add_device")
        // "..." is Local Tuya's "Add Device Manually" choice, which takes the address and key instead of a scan result.
        step = postFlow(flowPath, mapOf("selected_device" to "..."))
        requireFlowStep(step, "configure_device")
        step = postFlow(flowPath, HomeAssistantProtocol.localTuyaDevicePayload(device, host, lanProtocolVersion, dataPoints))
        if (step.getString("step_id") == "configure_device") throw localTuyaConnectFailure(step, host)
        requireMenu(step, "device_setup_method")
        step = postFlow(flowPath, mapOf("next_step_id" to "pick_entity_type"))
        for ((index, entity) in entities.withIndex()) {
            requireFlowStep(step, "pick_entity_type")
            // The "no more entities" box only appears once one entity exists, and defaults to finishing.
            step = postFlow(flowPath, if (index == 0) mapOf("platform_to_add" to entity.platform)
                else mapOf("platform_to_add" to entity.platform, "no_additional_entities" to false))
            requireFlowStep(step, "configure_entity")
            step = postFlow(flowPath, entity.fields)
            // Local Tuya saves the device by itself once every data point it found has an entity.
            if (step.getString("type") == "create_entry") break
        }
        if (step.getString("type") != "create_entry") {
            requireFlowStep(step, "pick_entity_type")
            step = postFlow(flowPath, mapOf("platform_to_add" to entities.last().platform, "no_additional_entities" to true))
            if (step.getString("type") != "create_entry") throw flowFailure(step)
        }
        withVerifiedSession { session -> awaitLocalTuyaDevice(session, device.deviceId) }
        return hub
    }

    private fun localTuyaHub(): String {
        val existing = withVerifiedSession { session ->
            configEntries(session).filter { it.getString("domain") == IntegrationKeys.LOCAL_TUYA }.map { it.getString("entry_id") }
        }
        if (existing.isNotEmpty()) return existing.first()
        var step = postFlow("/api/config/config_entries/flow", mapOf("handler" to IntegrationKeys.LOCAL_TUYA))
        val flowPath = "/api/config/config_entries/flow/" +
            (step.getString("flow_id") ?: throw invalidResponse("Home Assistant returned no Local Tuya flow ID."))
        requireFlowStep(step, "user")
        step = postFlow(flowPath, mapOf("region" to "eu", "username" to IntegrationKeys.LOCAL_TUYA, "no_cloud" to true))
        if (step.getString("type") != "create_entry") throw flowFailure(step)
        val entryId = step.getJSONObject("result")?.getString("entry_id")
            ?: throw invalidResponse("Home Assistant returned no Local Tuya entry ID.")
        withVerifiedSession { session -> awaitEntryLoaded(session, entryId) }
        return entryId
    }

    private fun localTuyaConnectFailure(step: JSONObject, host: String): HomeAssistantException {
        val message = when (step.getJSONObject("errors")?.getString("base")) {
            "cannot_connect" -> "Local Tuya could not reach the device at $host."
            "invalid_auth" -> "Local Tuya could not talk to the device at $host with its local key."
            "empty_dps" -> "Local Tuya found no data points on the device at $host."
            else -> return flowFailure(step)
        }
        return HomeAssistantException(HomeAssistantError.SERVER_ERROR, message)
    }

    // The hub entry reloads after the options flow saves, and its devices register as that reload runs.
    private fun awaitLocalTuyaDevice(session: WebSocketSession, deviceId: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(IMPORT_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            val registry = deviceRegistry(session)
            if ((0 until registry.size).any { localTuyaDevice(registry.getJSONObject(it), deviceId) }) return
            try {
                Thread.sleep(POLL_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HomeAssistantException(HomeAssistantError.INTERRUPTED, "Local Tuya device poll was interrupted.")
            }
        }
        throw HomeAssistantException(HomeAssistantError.ENTRY_NOT_LOADED, "Timed out waiting for Local Tuya to load the device.")
    }

    /** Takes the device out of its Local Tuya hub; the hub and its other devices stay. */
    fun removeLocalTuyaDevice(deviceId: String) = withVerifiedSession { session -> detachLocalTuyaDevice(session, deviceId) }

    // A device already gone from every hub has nothing left to detach.
    private fun detachLocalTuyaDevice(session: WebSocketSession, deviceId: String) {
        val hubs = configEntries(session).filter { it.getString("domain") == IntegrationKeys.LOCAL_TUYA }.map { it.getString("entry_id") }.toSet()
        val registry = deviceRegistry(session)
        for (index in 0 until registry.size) {
            val device = registry.getJSONObject(index)
            if (!localTuyaDevice(device, deviceId)) continue
            for (entryId in registryEntries(device).filter { it in hubs }) {
                session.callCommand(
                    "config/device_registry/remove_config_entry",
                    mapOf("device_id" to device.getString("id"), "config_entry_id" to entryId)
                )
            }
        }
    }

    /**
     * Tuya Local's LAN scanner opens a "Discovered" flow for every device ID it hears. One for this device holds its
     * unique ID, so a new flow for it aborts with already_in_progress. Ones at the same address are earlier pairings of
     * this device, whose IDs no longer exist. Both are closed before adding.
     */
    private fun dropTuyaLocalDiscoveries(session: WebSocketSession, deviceId: String, host: String) {
        val flows = session.callCommand("config_entries/flow/progress").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no flow list.")
        for (index in 0 until flows.size) {
            val flow = flows.getJSONObject(index)
            if (flow.getString("handler") != IntegrationKeys.TUYA_LOCAL) continue
            val context = flow.getJSONObject("context") ?: throw invalidResponse("A Home Assistant flow has no context.")
            if (context.getString("source") != "integration_discovery") continue
            val sameDevice = context.getString("unique_id") == deviceId
            val sameHost = context.getJSONObject("title_placeholders")?.getString("name") == host
            if (sameDevice || sameHost) httpRequest("DELETE", "/api/config/config_entries/flow/${flow.getString("flow_id")}", null)
        }
    }

    // Entry summaries from config_entries/get carry no unique_id, so match on the device registry identifier
    // tuya-local registers: ("tuya_local", <device id>), then keep the device's tuya_local entry.
    private fun findTuyaLocalEntryId(session: WebSocketSession, deviceId: String): String? {
        val entries = session.callCommand("config_entries/get").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no config-entry list.")
        val tuyaLocalEntries = (0 until entries.size)
            .map { entries.getJSONObject(it) }
            .filter { it.getString("domain") == "tuya_local" }
            .map { checkNotNull(it.getString("entry_id")) { "A tuya_local config entry has no entry ID" } }
            .toSet()
        val devices = session.callCommand("config/device_registry/list").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no device registry.")
        for (index in 0 until devices.size) {
            val device = devices.getJSONObject(index)
            val identifiers = device.getJSONArray("identifiers") ?: continue
            val matches = (0 until identifiers.size).any { i ->
                val pair = identifiers.getJSONArray(i)
                pair.getString(0) == "tuya_local" && pair.getString(1) == deviceId
            }
            if (!matches) continue
            val deviceEntries = device.getJSONArray("config_entries")
                ?: throw invalidResponse("A Home Assistant device has no config entries.")
            return (0 until deviceEntries.size).map { deviceEntries.getString(it) }.single { it in tuyaLocalEntries }
        }
        return null
    }

    /** The host a Tuya Local entry connects to, read from its options form, which is deleted without changing anything. */
    fun tuyaLocalHost(entryId: String): String {
        val form = postFlow("/api/config/config_entries/options/flow", mapOf("handler" to entryId))
        val flowId = form.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no Tuya Local options flow ID.")
        try {
            requireFlowStep(form, "user")
            return HomeAssistantProtocol.tuyaLocalOptionsHost(form)
        } finally {
            httpRequest("DELETE", "/api/config/config_entries/options/flow/$flowId", null)
        }
    }

    /** Points an existing Tuya Local entry at [host]; the entry reloads on the new address. */
    fun updateTuyaLocalHost(
        device: ActivatedDevice,
        entryId: String,
        host: String,
        lanProtocolVersion: String?,
        onProgress: (String) -> Unit
    ): HaEntryAssociation = withVerifiedSession { session ->
        updateTuyaLocalOptions(entryId, host, device.localKey, lanProtocolVersion, onProgress)
        check(awaitLoadedEntry(session, device) == entryId) { "Tuya Local reloaded a different entry than $entryId" }
        entryAssociation(device.deviceId, entryId, IntegrationKeys.TUYA_LOCAL)
    }

    private fun updateTuyaLocalOptions(
        entryId: String,
        host: String,
        localKey: String,
        lanProtocolVersion: String?,
        onProgress: (String) -> Unit
    ) {
        val start = postFlow("/api/config/config_entries/options/flow", mapOf("handler" to entryId))
        requireFlowStep(start, "user")
        val flowId = start.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no Tuya Local options flow ID.")
        val result = connectTuyaLocal(
            "/api/config/config_entries/options/flow/$flowId",
            mapOf("local_key" to localKey, "host" to host, "poll_only" to false),
            lanProtocolVersion,
            HomeAssistantProtocol.TUYA_LOCAL_PROTOCOL_CYCLE,
            onProgress
        ).first
        if (tuyaLocalConnectionFailed(result)) throw tuyaLocalUnreachable(host, lanProtocolVersion)
        if (result.getString("type") != "create_entry") {
            throw flowFailure(result)
        }
    }

    /**
     * Posts a Tuya Local connection form once per candidate version until one connects, and returns the last response
     * with the version it was sent with. Tuya Local's own "auto" tries every version inside a single request, which
     * outlasts any HTTP read timeout for the later versions, so it is never sent.
     */
    private fun connectTuyaLocal(
        flowPath: String,
        fields: Map<String, Any?>,
        lanProtocolVersion: String?,
        versionsWhenUnknown: List<String>,
        onProgress: (String) -> Unit
    ): Pair<JSONObject, String> {
        val versions = HomeAssistantProtocol.tuyaLocalVersions(lanProtocolVersion, versionsWhenUnknown)
        lateinit var attempt: Pair<JSONObject, String>
        for ((index, version) in versions.withIndex()) {
            if (lanProtocolVersion == null) {
                onProgress("The device did not announce its protocol version. Tuya Local is trying $version (${index + 1} of ${versions.size})…")
            } else if (index > 0) {
                onProgress("Protocol $lanProtocolVersion did not connect. Tuya Local is trying its $version variant…")
            }
            attempt = postFlow(flowPath, fields + ("protocol_version" to version), tuyaLocalConnectClient) to version
            if (!tuyaLocalConnectionFailed(attempt.first)) break
        }
        return attempt
    }

    // Tuya Local shows its connection form again with this error when its connection test fails.
    private fun tuyaLocalConnectionFailed(step: JSONObject): Boolean =
        step.getString("type") == "form" && step.getJSONObject("errors")?.getString("base") == "connection"

    private fun tuyaLocalUnreachable(host: String, lanProtocolVersion: String?): HomeAssistantException {
        val tried = HomeAssistantProtocol.tuyaLocalVersions(lanProtocolVersion, HomeAssistantProtocol.TUYA_LOCAL_PROTOCOL_CYCLE)
        return HomeAssistantException(
            HomeAssistantError.SERVER_ERROR,
            "Tuya Local could not connect to the device at $host with protocol ${tried.joinToString(", ")}. Check that Home Assistant can reach the device."
        )
    }

    /** Removes every tracked integration entry, entries linked in HA's device registry, and legacy titled entries. */
    fun removeDevice(deviceId: String, entryIds: List<String>, legacyCameraTitles: List<String>): Int {
        val targets = withVerifiedSession { session ->
            val entries = session.callCommand("config_entries/get").getJSONArray("result")
                ?: throw invalidResponse("Home Assistant returned no config-entry list.")
            val registry = session.callCommand("config/device_registry/list").getJSONArray("result")
                ?: throw invalidResponse("Home Assistant returned no device registry.")
            val linkedIds = mutableListOf<String>()
            for (index in 0 until registry.size) {
                val device = registry.getJSONObject(index)
                val identifiers = device.getJSONArray("identifiers") ?: continue
                val linked = (0 until identifiers.size).any { identifierIndex ->
                    val identifier = identifiers.getJSONArray(identifierIndex)
                    identifier.size >= 2 && identifier.getString(1) == deviceId
                }
                if (linked) {
                    val configEntries = device.getJSONArray("config_entries")
                        ?: throw invalidResponse("A Home Assistant device has no config_entries list.")
                    for (entryIndex in 0 until configEntries.size) linkedIds += configEntries.getString(entryIndex)
                }
            }
            val legacyIds = mutableListOf<String>()
            val existingIds = mutableSetOf<String>()
            val hubs = mutableSetOf<String>()
            for (index in 0 until entries.size) {
                val entry = entries.getJSONObject(index)
                val id = checkNotNull(entry.getString("entry_id")) { "A config entry has no entry ID" }
                existingIds += id
                if (entry.getString("domain") == IntegrationKeys.LOCAL_TUYA) hubs += id
                if (entry.getString("domain") == "generic" && entry.getString("title") in legacyCameraTitles) legacyIds += id
            }
            // A Local Tuya hub entry holds other devices too, so only this device is taken out of it.
            detachLocalTuyaDevice(session, deviceId)
            (entryIds + linkedIds + legacyIds).distinct().filter { it in existingIds && it !in hubs }
        }
        targets.forEach(::removeIntegrationEntry)
        return targets.size
    }

    /**
     * Sets each integration's entry title, and the same name on every Home Assistant device that entry created. A
     * Local Tuya hub is shared, so only this device's name changes there.
     */
    fun renameEntries(deviceId: String, titles: Map<HaIntegrationOption, String>) = withVerifiedSession { session ->
        val registry = deviceRegistry(session)
        val devices = (0 until registry.size).map { registry.getJSONObject(it) }
        titles.forEach { (option, title) ->
            val entryId = checkNotNull(option.entryId) { "${option.key} has no entry to rename" }
            val renamed = if (option.key == IntegrationKeys.LOCAL_TUYA) devices.filter { localTuyaDevice(it, deviceId) }
            else {
                session.callCommand("config_entries/update", mapOf("entry_id" to entryId, "title" to title))
                devices.filter { entryId in registryEntries(it) }
            }
            renamed.forEach { device ->
                session.callCommand("config/device_registry/update", mapOf("device_id" to device.getString("id"), "name_by_user" to title))
            }
        }
    }

    /** Swaps the old name's slug for the new one at the start of every entity ID these entries own. */
    fun renameEntityIds(deviceId: String, options: Set<HaIntegrationOption>, oldName: String, newName: String) {
        val oldSlug = HomeAssistantProtocol.entitySlug(oldName)
        val newSlug = HomeAssistantProtocol.entitySlug(newName)
        if (newSlug.isEmpty()) {
            throw HomeAssistantException(HomeAssistantError.INVALID_FORMAT, "\"$newName\" has no letters or digits an entity ID can use.")
        }
        val entryIds = options.map { checkNotNull(it.entryId) { "${it.key} has no entry" } }.toSet()
        withVerifiedSession { session ->
            // In a shared Local Tuya hub only the entities of this device's registry entry are its own.
            val devices = deviceRegistry(session)
            val localTuyaDevices = (0 until devices.size).map { devices.getJSONObject(it) }
                .filter { localTuyaDevice(it, deviceId) }.map { it.getString("id") }.toSet()
            val registry = session.callCommand("config/entity_registry/list").getJSONArray("result")
                ?: throw invalidResponse("Home Assistant returned no entity registry.")
            val entities = (0 until registry.size).map { registry.getJSONObject(it) }
            val taken = entities
                .map { checkNotNull(it.getString("entity_id")) { "An entity registry entry has no entity_id" } }
                .toMutableSet()
            for (entity in entities) {
                val entryId = entity.getString("config_entry_id") ?: continue
                if (entryId !in entryIds) continue
                if (entity.getString("platform") == IntegrationKeys.LOCAL_TUYA && entity.getString("device_id") !in localTuyaDevices) continue
                val entityId = entity.getString("entity_id")
                val domain = entityId.substringBefore('.')
                val objectId = entityId.substringAfter('.')
                // IDs that were not built from the old name are left alone.
                if (objectId != oldSlug && !objectId.startsWith("${oldSlug}_")) continue
                val wanted = HomeAssistantProtocol.freeEntityId("$domain.$newSlug${objectId.removePrefix(oldSlug)}", taken - entityId)
                if (wanted == entityId) continue
                session.callCommand("config/entity_registry/update", mapOf("entity_id" to entityId, "new_entity_id" to wanted))
                taken -= entityId
                taken += wanted
            }
        }
    }

    private fun <T> withVerifiedSession(block: (WebSocketSession) -> T): T {
        val reconnectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RECONNECT_WINDOW_SECONDS)
        while (true) {
            val session = try {
                openVerifiedSession()
            } catch (exception: HomeAssistantException) {
                if (exception.error != HomeAssistantError.CONNECTION_FAILED ||
                    System.nanoTime() >= reconnectDeadline
                ) {
                    throw exception
                }
                try {
                    Thread.sleep(RECONNECT_DELAY_MILLIS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw HomeAssistantException(
                        HomeAssistantError.INTERRUPTED,
                        "Home Assistant reconnection was interrupted."
                    )
                }
                continue
            }
            return session.use(block)
        }
    }

    fun removeIntegrationEntry(entryId: String) {
        try {
            httpRequest("DELETE", "/api/config/config_entries/entry/$entryId", null)
        } catch (error: HomeAssistantException) {
            val stillPresent = withVerifiedSession { session ->
                val entries = session.callCommand("config_entries/get").getJSONArray("result")
                    ?: throw invalidResponse("Home Assistant returned no config-entry list.")
                (0 until entries.size).any { entries.getJSONObject(it).getString("entry_id") == entryId }
            }
            if (stillPresent) throw error
        }
    }

    private fun enableCameraEntities(session: WebSocketSession, entryIds: Set<String>) {
        val registry = session.callCommand("config/entity_registry/list").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no entity registry.")
        val touchedEntries = mutableSetOf<String>()
        for (index in 0 until registry.size) {
            val entity = registry.getJSONObject(index)
            val configEntryId = entity.getString("config_entry_id") ?: continue
            if (configEntryId !in entryIds) continue
            val disabledBy = entity.getString("disabled_by") ?: continue
            val entityId = checkNotNull(entity.getString("entity_id")) { "An entity registry entry has no entity_id" }
            if (entityId.startsWith("camera.") && disabledBy == "integration") {
                session.callCommand(
                    "config/entity_registry/update",
                    mapOf("entity_id" to entityId, "disabled_by" to null)
                )
                touchedEntries += configEntryId
            }
        }
        touchedEntries.forEach { awaitEntryLoaded(session, it) }
    }

    fun createCamera(name: String, streamUrl: String, username: String, password: String): String {
        if (name.isBlank() || streamUrl.isBlank()) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Camera name and stream URL are required."
            )
        }
        val entryId = findCameraEntryId(name) ?: createCameraEntry(streamUrl, username, password)
        openVerifiedSession().use { session ->
            session.callCommand("config_entries/update", mapOf("entry_id" to entryId, "title" to name))
            awaitEntryLoaded(session, entryId)
            enableCameraEntities(session, setOf(entryId))
            nameCameraEntity(session, entryId, name)
        }
        return entryId
    }

    // Home Assistant builds a generic camera's entity ID from its stream's host; it is replaced with the camera's name.
    private fun nameCameraEntity(session: WebSocketSession, entryId: String, name: String) {
        val slug = HomeAssistantProtocol.entitySlug(name)
        // A name with no Latin letters or digits has no slug, so Home Assistant's own ID stays.
        if (slug.isEmpty()) return
        val registry = session.callCommand("config/entity_registry/list").getJSONArray("result")
            ?: throw invalidResponse("Home Assistant returned no entity registry.")
        val entities = (0 until registry.size).map { registry.getJSONObject(it) }
        val ids = entities.map { checkNotNull(it.getString("entity_id")) { "An entity registry entry has no entity_id" } }
        val current = entities
            .filter { it.getString("config_entry_id") == entryId && it.getString("entity_id").startsWith("camera.") }
            .singleOrNull()?.getString("entity_id")
            ?: throw invalidResponse("The generic camera entry does not have exactly one camera entity.")
        val wanted = HomeAssistantProtocol.freeEntityId("camera.$slug", ids.toSet() - current)
        if (wanted == current) return
        session.callCommand("config/entity_registry/update", mapOf("entity_id" to current, "new_entity_id" to wanted))
    }

    private fun findCameraEntryId(name: String): String? {
        val entries = try {
            JSON.parseArray(httpRequest("GET", "/api/config/config_entries/entry?domain=generic", null))
        } catch (e: JSONException) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_RESPONSE,
                "Home Assistant returned invalid JSON.",
                e
            )
        } ?: throw invalidResponse("Home Assistant returned no generic camera entry list.")
        for (index in 0 until entries.size) {
            val entry = entries.getJSONObject(index)
            if (entry.getString("title") == name) {
                return entry.getString("entry_id")
                    ?: throw invalidResponse("A generic camera entry has no entry ID.")
            }
        }
        return null
    }

    private fun createCameraEntry(streamUrl: String, username: String, password: String): String {
        val start = postFlow("/api/config/config_entries/flow", mapOf("handler" to "generic"))
        requireFlowStep(start, "user")
        val flowId = start.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no camera flow ID.")
        val flowPath = "/api/config/config_entries/flow/$flowId"
        val form = postFlow(
            flowPath,
            mapOf(
                "stream_source" to streamUrl,
                "username" to username,
                "password" to password,
                "advanced" to mapOf(
                    "framerate" to 2,
                    "verify_ssl" to true,
                    "rtsp_transport" to "tcp",
                    "authentication" to "basic"
                )
            )
        )
        requireFlowStep(form, "user_confirm")
        val created = postFlow(flowPath, mapOf("confirmed_ok" to true))
        if (created.getString("type") != "create_entry") {
            throw flowFailure(created)
        }
        return created.getJSONObject("result")?.getString("entry_id")
            ?: throw invalidResponse("Home Assistant returned no camera entry ID.")
    }

    fun createOnvifEntry(name: String, host: String, port: Int, username: String, password: String): String {
        if (name.isBlank() || host.isBlank()) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "ONVIF camera name and host are required."
            )
        }
        // Always run the flow: for a device HA already knows (same MAC), it writes the new address and credentials
        // onto the existing entry and aborts with already_configured.
        val entryId = createOnvifFlowEntry(name, host, port, username, password)
        openVerifiedSession().use { session ->
            session.callCommand("config_entries/update", mapOf("entry_id" to entryId, "title" to name))
            awaitEntryLoaded(session, entryId)
            enableCameraEntities(session, setOf(entryId))
        }
        return entryId
    }

    // Entry data is not exposed over the API, but the ONVIF reconfigure form suggests the entry's current host
    // and port, so each entry's reconfigure flow is opened, read and deleted without changing anything.
    private fun findOnvifEntryId(host: String, port: Int): String? {
        val entries = try {
            JSON.parseArray(httpRequest("GET", "/api/config/config_entries/entry?domain=onvif", null))
        } catch (e: JSONException) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_RESPONSE,
                "Home Assistant returned invalid JSON.",
                e
            )
        } ?: throw invalidResponse("Home Assistant returned no ONVIF entry list.")
        for (index in 0 until entries.size) {
            val entryId = entries.getJSONObject(index).getString("entry_id")
                ?: throw invalidResponse("An ONVIF entry has no entry ID.")
            if (onvifAddress(entryId) == host to port) return entryId
        }
        return null
    }

    /** The host and port an ONVIF entry connects to, read from its reconfigure form, which is deleted unchanged. */
    fun onvifAddress(entryId: String): Pair<String, Int> {
        val form = postFlow("/api/config/config_entries/flow", mapOf("handler" to "onvif", "entry_id" to entryId))
        val flowId = form.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no ONVIF reconfigure flow ID.")
        try {
            requireFlowStep(form, "reconfigure")
            return HomeAssistantProtocol.onvifReconfigureAddress(form)
        } finally {
            httpRequest("DELETE", "/api/config/config_entries/flow/$flowId", null)
        }
    }

    /** Points an ONVIF entry at [host], keeping its port. Home Assistant checks that the camera there is the same device. */
    fun updateOnvifHost(entryId: String, host: String, username: String, password: String) {
        val form = postFlow("/api/config/config_entries/flow", mapOf("handler" to "onvif", "entry_id" to entryId))
        requireFlowStep(form, "reconfigure")
        val flowPath = "/api/config/config_entries/flow/" +
            (form.getString("flow_id") ?: throw invalidResponse("Home Assistant returned no ONVIF reconfigure flow ID."))
        val port = HomeAssistantProtocol.onvifReconfigureAddress(form).second
        val result = postFlow(flowPath, mapOf("host" to host, "port" to port, "username" to username, "password" to password))
        if (result.getString("type") == "abort" && result.getString("reason") == "reconfigure_successful") return
        if (result.getString("type") == "form") httpRequest("DELETE", flowPath, null)
        throw HomeAssistantProtocol.onvifFlowFailure(result)
    }

    /** The host of a Generic Camera entry's stream URL, read from its options form, which is deleted unchanged. */
    fun genericCameraHost(entryId: String): String {
        val form = postFlow("/api/config/config_entries/options/flow", mapOf("handler" to entryId))
        val flowId = form.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no camera options flow ID.")
        try {
            requireFlowStep(form, "init")
            val stream = HomeAssistantProtocol.suggestedValues(form)["stream_source"] as? String
                ?: throw invalidResponse("The camera options form has no stream URL.")
            return HomeAssistantProtocol.urlHost(stream)
        } finally {
            httpRequest("DELETE", "/api/config/config_entries/options/flow/$flowId", null)
        }
    }

    /**
     * Moves a Generic Camera entry's stream and still-image URLs from their current host to [host]. The password is
     * a secret the form does not echo back, so the credentials are sent again.
     */
    fun updateGenericCameraHost(entryId: String, host: String, username: String, password: String) {
        val form = postFlow("/api/config/config_entries/options/flow", mapOf("handler" to entryId))
        requireFlowStep(form, "init")
        val flowPath = "/api/config/config_entries/options/flow/" +
            (form.getString("flow_id") ?: throw invalidResponse("Home Assistant returned no camera options flow ID."))
        val current = HomeAssistantProtocol.suggestedValues(form)
        val stream = current["stream_source"] as? String
            ?: throw invalidResponse("The camera options form has no stream URL.")
        val oldHost = HomeAssistantProtocol.urlHost(stream)
        val moved = current + mapOf(
            "stream_source" to HomeAssistantProtocol.withUrlHost(stream, oldHost, host),
            "username" to username,
            "password" to password
        ) + ((current["still_image_url"] as? String)
            // The app never sets a still URL; one the user set may point at another host on purpose.
            ?.takeIf { HomeAssistantProtocol.urlHost(it) == oldHost }
            ?.let { mapOf("still_image_url" to HomeAssistantProtocol.withUrlHost(it, oldHost, host)) } ?: emptyMap())
        val confirm = postFlow(flowPath, moved)
        if (confirm.getString("type") != "form" || confirm.getString("step_id") != "user_confirm") {
            if (confirm.getString("type") == "form") httpRequest("DELETE", flowPath, null)
            throw flowFailure(confirm)
        }
        val done = postFlow(flowPath, mapOf("confirmed_ok" to true))
        if (done.getString("type") != "create_entry") throw flowFailure(done)
    }

    private fun createOnvifFlowEntry(name: String, host: String, port: Int, username: String, password: String): String {
        var step = postFlow("/api/config/config_entries/flow", mapOf("handler" to "onvif"))
        requireFlowStep(step, "user")
        val flowId = step.getString("flow_id")
            ?: throw invalidResponse("Home Assistant returned no ONVIF flow ID.")
        val flowPath = "/api/config/config_entries/flow/$flowId"
        try {
            step = postFlow(flowPath, mapOf("auto" to false))
            requireFlowStep(step, "configure")
            step = postFlow(flowPath, HomeAssistantProtocol.onvifConfigurePayload(step, name, host, port, username, password))
            if (step.getString("type") == "create_entry") {
                return step.getJSONObject("result")?.getString("entry_id")
                    ?: throw invalidResponse("Home Assistant returned no ONVIF entry ID.")
            }
            // The device's MAC or serial already has an entry; the flow moved that entry to this host and port.
            if (step.getString("type") == "abort" && step.getString("reason") == "already_configured") {
                return findOnvifEntryId(host, port)
                    ?: throw invalidResponse("Home Assistant reported the ONVIF device as configured, but no entry uses $host:$port.")
            }
            throw HomeAssistantProtocol.onvifFlowFailure(step)
        } finally {
            if (step.getString("type") == "form") httpRequest("DELETE", flowPath, null)
        }
    }

    private fun requireFlowStep(response: JSONObject, stepId: String) {
        if (response.getString("type") != "form" || response.getString("step_id") != stepId) {
            throw flowFailure(response)
        }
        val errors = response.getJSONObject("errors")
        if (errors != null && errors.isNotEmpty()) {
            throw flowFailure(response)
        }
    }

    private fun requireMenu(response: JSONObject, stepId: String) {
        if (response.getString("type") != "menu" || response.getString("step_id") != stepId) throw flowFailure(response)
    }

    private fun flowFailure(response: JSONObject): HomeAssistantException {
        val detail = response.getJSONObject("errors")?.toJSONString()
            ?: response.getString("reason")
            ?: "${response.getString("type")} ${response.getString("step_id")}"
        return HomeAssistantException(
            HomeAssistantError.SERVER_ERROR,
            "Home Assistant rejected the setup: $detail"
        )
    }

    private fun postFlow(path: String, body: Map<String, Any?>, client: OkHttpClient = httpClient): JSONObject {
        val text = httpRequest("POST", path, JSON.toJSONString(body), client)
        return try {
            JSON.parseObject(text)
        } catch (e: JSONException) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_RESPONSE,
                "Home Assistant returned invalid JSON.",
                e
            )
        } ?: throw invalidResponse("Home Assistant returned an empty response.")
    }

    private fun httpRequest(method: String, path: String, jsonBody: String?, client: OkHttpClient = httpClient): String {
        val settings = settingsStore.loadSettings()
        if (settings.hassUrl.isBlank() || settings.adminToken.isBlank()) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Home Assistant URL and admin token are required."
            )
        }
        val base = settings.hassUrl.trim().trimEnd('/')
        if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Home Assistant URL must use http or https."
            )
        }
        val builder = try {
            Request.Builder().url(base + path)
        } catch (e: IllegalArgumentException) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Home Assistant URL is invalid."
            )
        }
        builder.header("Authorization", "Bearer ${settings.adminToken}")
        builder.method(method, jsonBody?.toRequestBody("application/json".toMediaType()))
        try {
            client.newCall(builder.build()).execute().use { response ->
                if (response.code == 401) throw serverError("unauthorized")
                if (response.code != 200 && response.code != 201) {
                    val detail = response.body?.string()?.trim()?.take(200)?.takeIf { it.isNotEmpty() }
                    throw HomeAssistantException(
                        HomeAssistantError.SERVER_ERROR,
                        if (detail != null) "Home Assistant returned HTTP ${response.code} for $method $path: $detail"
                        else "Home Assistant returned HTTP ${response.code} for $method $path."
                    )
                }
                return response.body?.string()
                    ?: throw invalidResponse("Home Assistant returned an empty response.")
            }
        } catch (e: IOException) {
            throw HomeAssistantException(
                HomeAssistantError.CONNECTION_FAILED,
                "Could not reach the Home Assistant REST API (${e.javaClass.simpleName}: ${e.message}).",
                e
            )
        }
    }

    private fun awaitEntryLoaded(session: WebSocketSession, entryId: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(IMPORT_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            val response = session.callCommand("config_entries/get")
            val entries = response.getJSONArray("result")
                ?: throw invalidResponse("Home Assistant returned no config-entry list.")
            for (index in 0 until entries.size) {
                val entry = entries.getJSONObject(index)
                if (entry.getString("entry_id") == entryId && entry.getString("state") == "loaded") {
                    return
                }
            }
            try {
                Thread.sleep(POLL_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HomeAssistantException(
                    HomeAssistantError.INTERRUPTED,
                    "Config-entry loading poll was interrupted."
                )
            }
        }
        throw HomeAssistantException(
            HomeAssistantError.ENTRY_NOT_LOADED,
            "Timed out waiting for the Home Assistant config entry to finish loading."
        )
    }

    private fun openVerifiedSession(): WebSocketSession {
        val session = openSession()
        try {
            authenticate(session)
            requireAdmin(session)
            return session
        } catch (exception: Exception) {
            session.close()
            throw exception
        }
    }

    private fun openSession(): WebSocketSession {
        val settings = settingsStore.loadSettings()
        if (settings.hassUrl.isBlank() || settings.adminToken.isBlank()) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Home Assistant URL and admin token are required."
            )
        }
        val url = HomeAssistantProtocol.webSocketUrl(settings.hassUrl)
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Home Assistant URL is invalid."
            )
        }
        return WebSocketSession(httpClient, request, settings.adminToken)
    }

    private fun authenticate(session: WebSocketSession) {
        val required = session.nextJson()
        if (required.getString("type") != "auth_required") {
            throw HomeAssistantException(
                HomeAssistantError.HANDSHAKE_FAILED,
                "Home Assistant did not request WebSocket authentication."
            )
        }
        session.send(
            mapOf(
                "type" to "auth",
                "access_token" to session.adminToken
            )
        )
        val response = session.nextJson()
        when (response.getString("type")) {
            "auth_ok" -> Unit
            "auth_invalid" -> throw HomeAssistantException(
                HomeAssistantError.UNAUTHORIZED,
                "Home Assistant rejected the admin access token."
            )
            else -> throw HomeAssistantException(
                HomeAssistantError.HANDSHAKE_FAILED,
                "Home Assistant WebSocket authentication failed."
            )
        }
    }

    private fun requireAdmin(session: WebSocketSession) {
        val response = session.callCommand("auth/current_user")
        val user = response.getJSONObject("result")
            ?: throw invalidResponse("Home Assistant returned no current-user record.")
        if (!user.getBooleanValue("is_admin")) {
            throw HomeAssistantException(
                HomeAssistantError.NON_ADMIN,
                "The Home Assistant token belongs to a non-admin user."
            )
        }
    }

    private fun awaitLoadedEntry(session: WebSocketSession, device: ActivatedDevice): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(IMPORT_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            val response = session.callCommand("config_entries/get")
            val entries = response.getJSONArray("result")
                ?: throw invalidResponse("Home Assistant returned no config-entry list.")
            for (index in 0 until entries.size) {
                val entry = entries.getJSONObject(index)
                if (entry.getString("domain") != "tuya_local") continue
                val uniqueId = entry.getString("unique_id")
                val matches = if (uniqueId != null) {
                    uniqueId == device.deviceId
                } else {
                    entry.getString("title") == device.name
                }
                if (matches && entry.getString("state") == "loaded") {
                    return entry.getString("entry_id")
                        ?: throw invalidResponse("The loaded Tuya Local entry has no entry ID.")
                }
            }
            try {
                Thread.sleep(POLL_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HomeAssistantException(
                    HomeAssistantError.INTERRUPTED,
                    "Config-entry loading poll was interrupted."
                )
            }
        }
        throw HomeAssistantException(
            HomeAssistantError.ENTRY_NOT_LOADED,
            "Timed out waiting for the Tuya Local config entry to finish loading."
        )
    }

    private fun validateDevice(device: ActivatedDevice) {
        if (device.deviceId.isBlank() || device.localKey.isBlank() ||
            device.name.isBlank() || device.productId.isBlank()
        ) {
            throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Device ID, local key, name, and product ID are required for Tuya Local."
            )
        }
    }

    private class WebSocketSession(
        httpClient: OkHttpClient,
        request: Request,
        val adminToken: String
    ) : Closeable {
        private val messages = LinkedBlockingQueue<Any>()
        private val webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.offer(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                messages.offer(ConnectionFailure)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                messages.offer(ConnectionClosed)
            }
        })
        private var commandId = 0L

        fun nextCommandId(): Long = ++commandId

        fun send(payload: Map<String, Any?>) {
            if (!webSocket.send(JSON.toJSONString(payload))) {
                throw HomeAssistantException(
                    HomeAssistantError.CONNECTION_FAILED,
                    "Home Assistant WebSocket is not accepting messages."
                )
            }
        }

        fun callCommand(type: String, fields: Map<String, Any?> = emptyMap()): JSONObject {
            val id = nextCommandId()
            send(mapOf("id" to id, "type" to type) + fields)
            return awaitResult(id)
        }

        fun awaitResult(id: Long, timeoutSeconds: Long = MESSAGE_TIMEOUT_SECONDS): JSONObject {
            while (true) {
                val message = nextJson(timeoutSeconds)
                if (message.getString("type") == "result" && message.getLongValue("id") == id) {
                    if (!message.getBooleanValue("success")) {
                        val error = message.getJSONObject("error")
                        throw serverError(error?.getString("code"), error?.getString("message"))
                    }
                    return message
                }
            }
        }

        // Home Assistant drops the connection as it stops, sometimes before answering the call; either way the
        // restart has begun once the socket closes. A failed result means it refused, such as on a bad configuration.
        fun awaitRestart() {
            val id = nextCommandId()
            send(mapOf("id" to id, "type" to "call_service", "domain" to "homeassistant", "service" to "restart"))
            while (true) {
                val message = try {
                    nextJson(RESTART_TIMEOUT_SECONDS)
                } catch (e: HomeAssistantException) {
                    if (e.error != HomeAssistantError.CONNECTION_FAILED) throw e
                    return
                }
                if (message.getString("type") == "result" && message.getLongValue("id") == id && !message.getBooleanValue("success")) {
                    throw HomeAssistantException(
                        HomeAssistantError.SERVER_ERROR,
                        "Home Assistant refused to restart (${message.getJSONObject("error")?.getString("message")})."
                    )
                }
            }
        }

        fun nextJson(timeoutSeconds: Long = MESSAGE_TIMEOUT_SECONDS): JSONObject {
            val message = nextMessage(timeoutSeconds)
            return try {
                JSON.parseObject(message)
            } catch (e: JSONException) {
                throw invalidResponse("Home Assistant returned invalid JSON.")
            }
        }

        private fun nextMessage(timeoutSeconds: Long): String {
            val event = try {
                messages.poll(timeoutSeconds, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw HomeAssistantException(
                    HomeAssistantError.INTERRUPTED,
                    "Home Assistant WebSocket wait was interrupted."
                )
            }
            return when (event) {
                null -> throw HomeAssistantException(
                    HomeAssistantError.TIMEOUT,
                    "Timed out waiting for Home Assistant."
                )
                ConnectionFailure -> throw HomeAssistantException(
                    HomeAssistantError.CONNECTION_FAILED,
                    "Could not connect to the Home Assistant WebSocket."
                )
                ConnectionClosed -> throw HomeAssistantException(
                    HomeAssistantError.CONNECTION_FAILED,
                    "Home Assistant closed the WebSocket connection."
                )
                is String -> event
                else -> throw IllegalStateException("Unknown WebSocket event")
            }
        }

        override fun close() {
            webSocket.close(1000, null)
        }
    }

    private object ConnectionFailure
    private object ConnectionClosed

    private companion object {
        const val MESSAGE_TIMEOUT_SECONDS = 15L
        const val IMPORT_TIMEOUT_SECONDS = 60L
        const val RECONNECT_WINDOW_SECONDS = 15L
        const val RECONNECT_DELAY_MILLIS = 500L
        const val POLL_INTERVAL_MILLIS = 1000L
        const val STORE_DOWNLOAD_TIMEOUT_SECONDS = 180L
        const val RESTART_TIMEOUT_SECONDS = 300L
        const val RESTART_POLL_MILLIS = 3000L
        val STORE_REPOSITORIES = mapOf(
            IntegrationKeys.TUYA_LOCAL to "make-all/tuya-local",
            IntegrationKeys.LOCAL_TUYA to "xZetsubou/hass-localtuya"
        )
        val DEFAULT_HTTP_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

internal object HomeAssistantProtocol {
    /** Home Assistant's slug: lower case, accents dropped, every other run of characters becomes one underscore. */
    fun entitySlug(name: String): String =
        java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')

    /** Home Assistant numbers an entity ID that is already in use: `_2`, `_3`, and so on. */
    fun freeEntityId(wanted: String, taken: Set<String>): String {
        if (wanted !in taken) return wanted
        var number = 2
        while ("${wanted}_$number" in taken) number++
        return "${wanted}_$number"
    }

    fun webSocketUrl(hassUrl: String): String {
        val base = hassUrl.trim().trimEnd('/')
        val converted = when {
            base.startsWith("http://", ignoreCase = true) ->
                "ws://" + base.substring(7)
            base.startsWith("https://", ignoreCase = true) ->
                "wss://" + base.substring(8)
            else -> throw HomeAssistantException(
                HomeAssistantError.INVALID_FORMAT,
                "Home Assistant URL must use http or https."
            )
        }
        return converted + "/api/websocket"
    }

    fun isRfc1918Address(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return false
            val octet = part.toIntOrNull() ?: return false
            if (octet !in 0..255) return false
            octet
        }
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }

    // Most common first. Each of these fails within 30 s.
    val TUYA_LOCAL_FAST_PROTOCOLS = listOf("3.3", "3.5", "3.4", "3.1")

    // Tuya Local's names for 3.3, 3.4 and 3.5 with "device22" detection on, which some devices need.
    private val TUYA_LOCAL_DEVICE22_VARIANT = mapOf("3.3" to "3.22", "3.4" to "3.42", "3.5" to "3.52")

    // 3.2 is last because Tuya Local takes minutes to give up on it.
    val TUYA_LOCAL_PROTOCOL_CYCLE = TUYA_LOCAL_FAST_PROTOCOLS + TUYA_LOCAL_DEVICE22_VARIANT.values + "3.2"

    /** The versions to send to Tuya Local, in order: a known version and its device22 variant, or `whenUnknown`. */
    fun tuyaLocalVersions(lanProtocolVersion: String?, whenUnknown: List<String>): List<String> =
        if (lanProtocolVersion == null) whenUnknown else listOfNotNull(lanProtocolVersion, TUYA_LOCAL_DEVICE22_VARIANT[lanProtocolVersion])

    /**
     * Reads Tuya Local's `select_type` options, deduplicated to one entry per `config_type` (multiple brand/model
     * variants of the same YAML config produce identical entities) with the default pick first.
     */
    fun tuyaLocalProfileOptions(step: JSONObject): List<TuyaLocalProfileOption> {
        val schema = step.getJSONArray("data_schema") ?: return emptyList()
        val field = (0 until schema.size).mapNotNull { schema.getJSONObject(it) }
            .firstOrNull { it.getString("name") == "type" } ?: return emptyList()
        val defaultValue = field.getString("default")?.takeIf { it.isNotBlank() }
        val rawOptions = field.getJSONObject("selector")?.getJSONObject("select")?.getJSONArray("options")
            ?: field.getJSONArray("options")
        val parsed = buildList {
            if (rawOptions != null) {
                for (index in 0 until rawOptions.size) {
                    val item = rawOptions.get(index)
                    val (value, label) = when (item) {
                        is JSONObject -> {
                            val v = item.getString("value")?.takeIf { it.isNotBlank() } ?: continue
                            val l = item.getString("label")?.takeIf { it.isNotBlank() } ?: v.substringBefore("||")
                            v to l
                        }
                        is String -> item.takeIf { it.isNotBlank() }?.let { it to it.substringBefore("||") } ?: continue
                        else -> continue
                    }
                    add(TuyaLocalProfileOption(value, value.substringBefore("||"), label))
                }
            }
        }
        if (parsed.isEmpty()) {
            return defaultValue?.let { listOf(TuyaLocalProfileOption(it, it.substringBefore("||"), it.substringBefore("||"))) }
                ?: emptyList()
        }
        // Put the default first so it wins deduplication for its config_type and is preselected in the UI.
        val ordered = if (defaultValue == null) parsed else {
            val defaultOption = parsed.firstOrNull { it.value == defaultValue }
                ?: TuyaLocalProfileOption(defaultValue, defaultValue.substringBefore("||"), defaultValue.substringBefore("||"))
            listOf(defaultOption) + parsed.filterNot { it.value == defaultValue }
        }
        return ordered.distinctBy { it.configType }
    }

    // Local Tuya tries each version in turn for "auto", and gives up on the first one that errors.
    private val LOCAL_TUYA_PROTOCOLS = setOf("3.1", "3.2", "3.3", "3.4", "3.5")

    /** Every data point is listed by hand, so the ones the device has not reported yet can still get an entity. */
    fun localTuyaDevicePayload(device: ActivatedDevice, host: String, lanProtocolVersion: String?, dataPoints: List<TuyaDataPointSchema>): Map<String, Any?> = linkedMapOf(
        "friendly_name" to device.name,
        "host" to host,
        "device_id" to device.deviceId,
        "local_key" to device.localKey,
        "protocol_version" to (lanProtocolVersion?.takeIf { it in LOCAL_TUYA_PROTOCOLS } ?: "auto"),
        "enable_debug" to false,
        "manual_dps_strings" to dataPoints.joinToString(",") { it.id }
    )

    class LocalTuyaEntity(val platform: String, val fields: Map<String, Any?>)

    // Tuya's standard codes on IR blasters (category wnykq), the same ones Local Tuya's own remote mapping uses.
    const val IR_SEND_CODE = "ir_send"
    const val IR_LEARNED_CODE = "ir_study_code"

    /**
     * Controls become switches, selects and numbers; read-only values become sensors. Raw data points get none.
     * An IR blaster's send and learned-code data points together become one remote, which learns and sends codes.
     */
    fun localTuyaEntities(dataPoints: List<TuyaDataPointSchema>): List<LocalTuyaEntity> {
        val send = dataPoints.firstOrNull { it.code == IR_SEND_CODE } ?: return dataPointEntities(dataPoints)
        val learned = dataPoints.firstOrNull { it.code == IR_LEARNED_CODE }
        val remote = LocalTuyaEntity("remote", buildMap {
            put("id", send.id)
            put("friendly_name", "IR remote")
            if (learned != null) put("receive_dp", learned.id)
        })
        return listOf(remote) + dataPointEntities(dataPoints.filter { it !== send && it !== learned })
    }

    private fun dataPointEntities(dataPoints: List<TuyaDataPointSchema>): List<LocalTuyaEntity> = dataPoints.mapNotNull { dp ->
        val base = linkedMapOf<String, Any?>("id" to dp.id, "friendly_name" to dataPointName(dp))
        val property = JSON.parseObject(dp.propertyJson)
        val settable = mapOf("restore_on_reconnect" to false, "is_passive_entity" to false)
        if (dp.type != "obj") return@mapNotNull null
        when (dp.schemaType) {
            "bool" -> if (dp.writable) LocalTuyaEntity("switch", base + settable) else LocalTuyaEntity("binary_sensor", base)
            "enum" -> if (dp.writable) {
                val range = checkNotNull(property.getJSONArray("range")) { "Enum DP ${dp.id} has no range" }
                LocalTuyaEntity("select", base + settable + ("select_options" to (0 until range.size).associate { range.getString(it) to range.getString(it) }))
            } else LocalTuyaEntity("sensor", base)
            "value" -> {
                val measure = buildMap<String, Any?> {
                    property.getString("unit")?.takeIf { it.isNotBlank() }?.let { put("unit_of_measurement", it) }
                    // Tuya sends value data points as integers scaled by 10^scale.
                    property.getInteger("scale")?.takeIf { it > 0 }?.let { put("scaling", Math.pow(10.0, -it.toDouble())) }
                }
                if (dp.writable) LocalTuyaEntity("number", base + settable + measure + mapOf(
                    "min_value" to checkNotNull(property.getDouble("min")) { "Value DP ${dp.id} has no min" },
                    "max_value" to checkNotNull(property.getDouble("max")) { "Value DP ${dp.id} has no max" },
                    "step_size" to (property.getDouble("step") ?: 1.0)
                )) else LocalTuyaEntity("sensor", base + measure)
            }
            "string", "bitmap" -> LocalTuyaEntity("sensor", base)
            else -> null
        }
    }

    // The schema's name is often just the code; a code like "basic_flip" reads better as "Basic flip".
    private fun dataPointName(dp: TuyaDataPointSchema): String =
        if (dp.name.isNotBlank() && dp.name != dp.code) dp.name else dp.code.replace('_', ' ').replaceFirstChar { it.uppercase() }

    fun onvifConfigurePayload(
        name: String,
        host: String,
        port: Int,
        username: String,
        password: String
    ): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "host" to host,
        "port" to port,
        "username" to username,
        "password" to password
    )

    // Home Assistant 2026 removed "name" from the ONVIF configure form schema; omit it when the form doesn't ask for it.
    fun onvifConfigurePayload(
        form: JSONObject,
        name: String,
        host: String,
        port: Int,
        username: String,
        password: String
    ): Map<String, Any?> {
        val fields = form.getJSONArray("data_schema")
            ?.let { schema -> (0 until schema.size).mapNotNull { schema.getJSONObject(it)?.getString("name") }.toSet() }
        val payload = onvifConfigurePayload(name, host, port, username, password)
        return if (fields != null && "name" !in fields) payload - "name" else payload
    }

    fun onvifReconfigureAddress(form: JSONObject): Pair<String, Int> {
        val schema = form.getJSONArray("data_schema")
            ?: throw invalidResponse("The ONVIF reconfigure form has no schema.")
        val fields = (0 until schema.size).map { schema.getJSONObject(it) }
        fun suggested(name: String): Any = fields.single { it.getString("name") == name }
            .getJSONObject("description")?.get("suggested_value")
            ?: throw invalidResponse("The ONVIF reconfigure form has no current $name.")
        return suggested("host") as String to suggested("port") as Int
    }

    /** Every field's current value in a form built with suggested values, with sections as nested maps. */
    fun suggestedValues(form: JSONObject): Map<String, Any?> {
        fun read(schema: JSONArray): Map<String, Any?> =
            (0 until schema.size).map { schema.getJSONObject(it) }.mapNotNull { field ->
                val name = checkNotNull(field.getString("name")) { "A form field has no name" }
                if (field.getString("type") == "expandable") return@mapNotNull name to read(field.getJSONArray("schema"))
                val description = field.getJSONObject("description") ?: return@mapNotNull null
                if (!description.containsKey("suggested_value")) return@mapNotNull null
                name to description.get("suggested_value")
            }.toMap()
        return read(form.getJSONArray("data_schema") ?: throw invalidResponse("The form has no schema."))
    }

    /** The host of a URL such as `rtsp://user:pass@192.168.1.5:554/stream`, read without URL-decoding the user info. */
    fun urlHost(url: String): String {
        val authority = url.substringAfter("://").substringBefore('/')
        return authority.substringAfterLast('@').substringBefore(':')
    }

    fun withUrlHost(url: String, oldHost: String, newHost: String): String {
        check(urlHost(url) == oldHost) { "URL host is not $oldHost" }
        val scheme = url.substringBefore("://") + "://"
        val authority = url.substringAfter("://").substringBefore('/')
        val rest = url.substringAfter("://").removePrefix(authority)
        val userInfo = if ('@' in authority) authority.substringBeforeLast('@') + "@" else ""
        val hostPort = authority.substringAfterLast('@')
        val port = if (':' in hostPort) ":" + hostPort.substringAfter(':') else ""
        return scheme + userInfo + newHost + port + rest
    }

    // Tuya Local's options form defaults each field to the entry's current value (tuya_local/config_flow.py OptionsFlowHandler).
    fun tuyaLocalOptionsHost(form: JSONObject): String {
        val schema = form.getJSONArray("data_schema")
            ?: throw invalidResponse("The Tuya Local options form has no schema.")
        return (0 until schema.size).map { schema.getJSONObject(it) }
            .single { it.getString("name") == "host" }
            .getString("default")
            ?: throw invalidResponse("The Tuya Local options form has no current host.")
    }

    // Errors and aborts produced by the ONVIF configure step (homeassistant/components/onvif/config_flow.py).
    fun onvifFlowFailure(response: JSONObject): HomeAssistantException {
        val message = when (val type = response.getString("type")) {
            "form" -> {
                val errors = response.getJSONObject("errors")
                if (errors == null || errors.isEmpty()) {
                    "Home Assistant showed an unexpected ONVIF setup step (${response.getString("step_id")})."
                } else {
                    errors.entries.joinToString(" ") { (field, key) ->
                        when (key) {
                            "auth_failed" ->
                                "Home Assistant could not log in to the ONVIF device: ${onvifErrorDetail(response, key)} (auth_failed)."
                            "onvif_error" ->
                                "Home Assistant could not set up the ONVIF device: ${onvifErrorDetail(response, key)} (onvif_error)."
                            "no_onvif_service" ->
                                "No ONVIF service answered on that host and port. Check the port number (no_onvif_service)."
                            else ->
                                "Home Assistant rejected the ONVIF configuration ($field: $key)."
                        }
                    }
                }
            }
            "abort" -> when (val reason = response.getString("reason")) {
                "no_h264" ->
                    "The ONVIF device offers no H.264 stream. Check its profile configuration (no_h264)."
                "no_mac" ->
                    "Home Assistant could not read a MAC address or serial number from the ONVIF device (no_mac)."
                else ->
                    "Home Assistant aborted the ONVIF setup ($reason)."
            }
            else -> "Home Assistant returned an unexpected ONVIF setup result ($type)."
        }
        return HomeAssistantException(HomeAssistantError.SERVER_ERROR, message)
    }

    private fun onvifErrorDetail(response: JSONObject, key: Any?): String =
        response.getJSONObject("description_placeholders")?.getString("error")
            ?: throw invalidResponse("Home Assistant returned the ONVIF $key error without its detail.")
}

internal fun serverError(code: String?, message: String? = null): HomeAssistantException = when (code) {
    "unauthorized", "auth_invalid" -> HomeAssistantException(HomeAssistantError.UNAUTHORIZED, "Home Assistant rejected the request as unauthorized.")
    "invalid_format" -> HomeAssistantException(HomeAssistantError.INVALID_FORMAT, "Home Assistant rejected the request format.")
    else -> HomeAssistantException(
        HomeAssistantError.SERVER_ERROR,
        message?.takeIf { it.isNotBlank() }
            ?: "Home Assistant could not complete the request (${code ?: "no error code"})."
    )
}

private fun invalidResponse(message: String) = HomeAssistantException(
    HomeAssistantError.INVALID_RESPONSE,
    message
)
