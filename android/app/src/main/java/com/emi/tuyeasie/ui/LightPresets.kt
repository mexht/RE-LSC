package com.emi.tuyeasie.ui

import android.content.Context
import com.alibaba.fastjson.JSON
import com.alibaba.fastjson.JSONArray
import com.alibaba.fastjson.JSONObject
import com.emi.tuyeasie.data.ActivatedDevice
import com.emi.tuyeasie.data.ManualDataPoint
import com.emi.tuyeasie.data.TuyaDataPointSchema
import kotlin.math.roundToInt

/** One extra writable light DP captured with a preset (scene/paint/segment settings etc.). */
data class PresetRawDp(
    val id: String,
    val code: String,
    val value: Any?,
    val productId: String
)

data class PresetColour(val h: Int, val s: Int, val v: Int)

/** Shared, device-aware light preset. Semantic fields apply to any compatible light; raw DPs only where valid. */
data class LightPreset(
    val name: String,
    val updatedAt: Long,
    val savedFromName: String,
    val savedFromProductId: String,
    val power: Boolean?,
    val mode: String?,
    val colour: PresetColour?,
    val brightnessPct: Int?,
    val temperaturePct: Int?,
    val raw: List<PresetRawDp>
)

data class LightPresetPlan(
    val writes: List<Pair<String, Any>>,
    val notes: List<String>
)

private const val PRESET_PREFS = "relsc_light_presets"
private const val PRESET_KEY = "profiles_v1"
private val PRESET_RAW_SKIP_CODES = setOf("countdown", "music_data", "dreamlightmic_music_data")
private val PRESET_RAW_SKIP_IDS = setOf("26", "27", "52")

fun loadLightPresets(context: Context): List<LightPreset> {
    val text = context.getSharedPreferences(PRESET_PREFS, Context.MODE_PRIVATE).getString(PRESET_KEY, null) ?: return emptyList()
    return runCatching {
        val array = JSON.parseArray(text) ?: return emptyList()
        (0 until array.size).mapNotNull { index -> presetFromJson(array.getJSONObject(index)) }
    }.getOrDefault(emptyList())
}

fun saveLightPresets(context: Context, presets: List<LightPreset>) {
    val array = JSONArray()
    presets.forEach { array.add(presetToJson(it)) }
    context.getSharedPreferences(PRESET_PREFS, Context.MODE_PRIVATE).edit()
        .putString(PRESET_KEY, array.toJSONString())
        .apply()
}

private fun presetToJson(preset: LightPreset): JSONObject = JSONObject(true).apply {
    put("name", preset.name)
    put("updatedAt", preset.updatedAt)
    put("savedFromName", preset.savedFromName)
    put("savedFromProductId", preset.savedFromProductId)
    preset.power?.let { put("power", it) }
    preset.mode?.let { put("mode", it) }
    preset.colour?.let { colour ->
        put("colour", JSONObject(true).apply { put("h", colour.h); put("s", colour.s); put("v", colour.v) })
    }
    preset.brightnessPct?.let { put("brightnessPct", it) }
    preset.temperaturePct?.let { put("temperaturePct", it) }
    if (preset.raw.isNotEmpty()) {
        val raw = JSONArray()
        preset.raw.forEach { entry ->
            raw.add(JSONObject(true).apply {
                put("id", entry.id)
                put("code", entry.code)
                put("value", entry.value)
                put("productId", entry.productId)
            })
        }
        put("raw", raw)
    }
}

private fun presetFromJson(json: JSONObject): LightPreset? {
    val name = json.getString("name")?.takeIf { it.isNotBlank() } ?: return null
    val colourJson = json.getJSONObject("colour")
    val colour = colourJson?.let {
        val h = it.getInteger("h") ?: return@let null
        val s = it.getInteger("s") ?: return@let null
        val v = it.getInteger("v") ?: return@let null
        PresetColour(h, s, v)
    }
    val raw = json.getJSONArray("raw")?.let { array ->
        (0 until array.size).mapNotNull { index ->
            val item = array.getJSONObject(index) ?: return@mapNotNull null
            PresetRawDp(
                id = item.getString("id").orEmpty(),
                code = item.getString("code").orEmpty(),
                value = item.get("value"),
                productId = item.getString("productId").orEmpty()
            )
        }
    }.orEmpty()
    return LightPreset(
        name = name,
        updatedAt = json.getLongValue("updatedAt"),
        savedFromName = json.getString("savedFromName").orEmpty(),
        savedFromProductId = json.getString("savedFromProductId").orEmpty(),
        power = json.getBoolean("power"),
        mode = json.getString("mode"),
        colour = colour,
        brightnessPct = json.getInteger("brightnessPct"),
        temperaturePct = json.getInteger("temperaturePct"),
        raw = raw
    )
}

/** Snapshot the currently displayed values of all light DPs into a shared preset. */
fun buildLightPreset(name: String, state: OnboardingUiState): LightPreset? {
    val device = state.activatedDevice ?: return null
    val points = state.capabilities?.dataPoints ?: return null
    val dps = detectLightDps(points) ?: return null
    fun value(id: String?): Any? = id?.let { state.manualDataPoints[it]?.value }

    val power = dps.switchId?.let { value(it) }?.let { asBool(it) }
    val mode = dps.modeId?.let { value(it)?.toString() }
    val colourRaw = dps.colourId?.let { value(it) }
    val colourFormat = dps.colourSchema?.let { inferColourFormat(it, colourRaw) } ?: "hex12"
    val colour = parseColour(colourRaw, colourFormat)?.let { (h, sat, level) ->
        PresetColour(h, sat * 10, level * 10)
    }
    val brightnessPct = dps.brightId?.let { id ->
        value(id)?.let { raw -> rawToPercent(asInt(raw, dps.brightRange.first), dps.brightRange) }
    }
    val temperaturePct = dps.tempId?.let { id ->
        value(id)?.let { raw -> rawToPercent(asInt(raw, dps.tempRange.first), dps.tempRange) }
    }
    val coreIds = setOfNotNull(dps.switchId, dps.modeId, dps.brightId, dps.tempId, dps.colourId)
    val rawEntries = points.filter { point ->
        point.writable &&
            point.id !in coreIds &&
            point.id !in PRESET_RAW_SKIP_IDS &&
            point.code !in PRESET_RAW_SKIP_CODES &&
            state.manualDataPoints[point.id]?.value != null
    }.map { point ->
        PresetRawDp(point.id, point.code, state.manualDataPoints[point.id]?.value, device.productId)
    }
    if (power == null && mode == null && colour == null && brightnessPct == null && temperaturePct == null && rawEntries.isEmpty()) {
        return null
    }
    return LightPreset(
        name = name.trim(),
        updatedAt = System.currentTimeMillis() / 1000,
        savedFromName = device.name,
        savedFromProductId = device.productId,
        power = power,
        mode = mode,
        colour = colour,
        brightnessPct = brightnessPct,
        temperaturePct = temperaturePct,
        raw = rawEntries
    )
}

private fun rawToPercent(raw: Int, range: IntRange): Int? {
    val span = range.last - range.first
    if (span <= 0) return null
    return ((raw - range.first) * 100.0 / span).roundToInt().coerceIn(0, 100)
}

private fun scaleToRaw(pct: Int, range: IntRange): Int =
    range.first + ((range.last - range.first) * pct.coerceIn(0, 100) / 100.0).roundToInt()

private fun encodeColourPayload(h: Int, s: Int, v: Int, format: String): String {
    val hh = h.coerceIn(0, 360)
    val ss = s.coerceIn(0, 1000)
    val vv = v.coerceIn(0, 1000)
    return when (format) {
        "hex12" -> "%04x%04x%04x".format(hh, ss, vv)
        "json_v2" -> "{\"h\":$hh,\"s\":$ss,\"v\":$vv}"
        else -> "{\"h\":$hh,\"s\":${(ss * 255 / 1000.0).roundToInt()},\"v\":${(vv * 255 / 1000.0).roundToInt()}}"
    }
}

private fun scaleColourValue(current: Any?, pct: Int, format: String): String {
    val level = pct.coerceIn(0, 100)
    val text = current?.toString()?.trim().orEmpty()
    if (format == "hex12") {
        var h = 0
        var s = 1000
        if (Regex("[0-9a-fA-F]{12}").matches(text)) {
            h = text.substring(0, 4).toInt(16)
            s = text.substring(4, 8).toInt(16)
        }
        return "%04x%04x%04x".format(h, s, level * 10)
    }
    val max = if (format == "json_v2") 1000 else 255
    var h = 0
    var s = max
    runCatching {
        if (text.startsWith("{")) {
            val obj = JSON.parseObject(text)
            h = (obj?.getInteger("h") ?: 0).coerceIn(0, 360)
            s = (obj?.getInteger("s") ?: max).coerceIn(0, max)
        }
    }
    val v = (level * max / 100.0).roundToInt()
    return if (format == "json_v2") "{\"h\":$h,\"s\":$s,\"v\":$v}" else "{\"h\":$h,\"s\":$s,\"v\":$v}"
}

private val RANDOM_BASE_HUES = listOf(0, 20, 40, 120, 180, 210, 240, 280, 320)

/** Next free auto-name: "Random 1", "Random 2", … (case-insensitive). */
fun nextRandomLightPresetName(presets: List<LightPreset>): String {
    val used = presets.map { it.name.lowercase() }.toSet()
    var index = 1
    while ("random $index" in used) index++
    return "Random $index"
}

/**
 * Creates a random preset that is valid for this device's schema:
 *  - only picks modes the light exposes,
 *  - uses the hue/saturation/value ranges and unit of its colour DP,
 *  - uses in-range percentages for brightness / colour temperature DPs.
 * The result is a pure semantic preset, so it is shared-safe and can be saved/applied on any compatible light.
 */
fun generateRandomLightPreset(name: String, device: ActivatedDevice, points: List<TuyaDataPointSchema>): LightPreset? {
    val dps = detectLightDps(points) ?: return null
    val random = java.util.Random()
    val modes = dps.modeValues
    val controllable = mutableListOf<String>()
    if (dps.colourId != null && ("colour" in modes || modes.isEmpty())) controllable.add("colour")
    if ((dps.tempId != null || dps.brightId != null) && ("white" in modes || modes.isEmpty())) controllable.add("white")

    val requestedMode: String? = when {
        controllable.isNotEmpty() -> controllable[random.nextInt(controllable.size)]
        dps.colourId != null -> if ("colour" in modes || modes.isEmpty()) "colour" else null
        modes.isNotEmpty() -> modes[random.nextInt(modes.size)]
        else -> null
    }

    var power: Boolean? = if (dps.switchId != null) true else null
    var brightnessPct: Int? = null
    var temperaturePct: Int? = null
    var colour: PresetColour? = null

    fun randomColour() {
        val base = RANDOM_BASE_HUES[random.nextInt(RANDOM_BASE_HUES.size)]
        val hue = ((base + random.nextInt(31) - 15) + 360) % 360
        val sat = 65 + random.nextInt(36) // 65..100 %
        val level = 30 + random.nextInt(66) // 30..95 %
        colour = PresetColour(hue, sat * 10, level * 10)
        if (dps.brightId != null) brightnessPct = 20 + random.nextInt(81) // 20..100 %
    }

    when {
        requestedMode == "colour" && dps.colourId != null -> randomColour()
        requestedMode == "white" && (dps.tempId != null || dps.brightId != null) -> {
            if (dps.tempId != null) temperaturePct = 10 + random.nextInt(91) // 10..100 % cool
            if (dps.brightId != null) brightnessPct = 20 + random.nextInt(81)
        }
        dps.colourId != null -> randomColour()
        dps.tempId != null || dps.brightId != null -> {
            if (dps.tempId != null) temperaturePct = 10 + random.nextInt(91)
            if (dps.brightId != null) brightnessPct = 20 + random.nextInt(81)
        }
        // Only power / work_mode are controllable: a random valid mode is still a viable preset.
    }

    val mode = requestedMode?.takeIf { it in modes }
    if (power == null && mode == null && colour == null && brightnessPct == null && temperaturePct == null) return null
    return LightPreset(
        name = name,
        updatedAt = System.currentTimeMillis() / 1000,
        savedFromName = device.name,
        savedFromProductId = device.productId,
        power = power,
        mode = mode,
        colour = colour,
        brightnessPct = brightnessPct,
        temperaturePct = temperaturePct,
        raw = emptyList()
    )
}

/**
 * Build the ordered DP writes for applying [preset] to [device]. work_mode is deliberately last:
 * writing colour_data switches most lights to colour mode, which would otherwise erase a saved scene/music mode.
 */
fun planLightPreset(
    preset: LightPreset,
    device: ActivatedDevice,
    points: List<TuyaDataPointSchema>,
    manual: Map<String, ManualDataPoint>
): LightPresetPlan {
    val writes = mutableListOf<Pair<String, Any>>()
    val notes = mutableListOf<String>()
    val dps = detectLightDps(points)
    if (dps == null) {
        notes.add("this device is not recognized as a light")
        return LightPresetPlan(emptyList(), notes)
    }
    fun current(id: String?): Any? = id?.let { manual[it]?.value }

    if (preset.power != null) {
        val id = dps.switchId
        if (id != null) writes.add(id to preset.power) else notes.add("power skipped (no power DP)")
    }

    val colour = preset.colour
    val brightPct = preset.brightnessPct
    val tempPct = preset.temperaturePct

    if (brightPct != null) {
        val brightId = dps.brightId
        if (brightId != null) {
            writes.add(brightId to scaleToRaw(brightPct, dps.brightRange))
        } else if (dps.colourId != null && colour == null) {
            val schema = dps.colourSchema
            val currentRaw = current(dps.colourId)
            val format = schema?.let { inferColourFormat(it, currentRaw) } ?: "hex12"
            writes.add(dps.colourId to scaleColourValue(currentRaw, brightPct, format))
        } else if (dps.colourId == null) {
            notes.add("brightness skipped (no brightness or colour DP)")
        }
    }

    if (tempPct != null) {
        val tempId = dps.tempId
        if (tempId != null) writes.add(tempId to scaleToRaw(tempPct, dps.tempRange)) else notes.add("temperature skipped (no colour-temperature DP)")
    }

    if (colour != null) {
        val colourId = dps.colourId
        if (colourId != null) {
            val schema = dps.colourSchema
            val currentRaw = current(colourId)
            val format = schema?.let { inferColourFormat(it, currentRaw) } ?: "hex12"
            // On a colour-only light, an explicit brightness setting dims through the colour's value component.
            val v = if (brightPct != null && dps.brightId == null) brightPct.coerceIn(0, 100) * 10 else colour.v
            writes.add(colourId to encodeColourPayload(colour.h, colour.s, v, format))
        } else {
            notes.add("colour skipped (no colour DP)")
        }
    }

    // Extra raw light DPs (scene selection, paint, segment count, …), applied before mode.
    preset.raw.forEach { entry ->
        var target = if (entry.code.isNotBlank()) {
            points.firstOrNull { it.code == entry.code && it.writable }
        } else null
        if (target == null && entry.id.isNotBlank()) {
            val sameModel = entry.productId.isBlank() || entry.productId == device.productId
            if (sameModel) target = points.firstOrNull { it.id == entry.id && it.writable }
        }
        if (target == null) {
            notes.add("raw ${entry.code.ifBlank { "dp" + entry.id }} skipped (not on this device)")
        } else {
            var value = entry.value
            if (target.schemaType == "string" && (value is Map<*, *> || value is List<*> || value is JSONObject || value is JSONArray)) {
                value = JSON.toJSONString(value)
            }
            if (value != null) writes.add(target.id to value)
        }
    }

    // Mode last: explicit mode, otherwise derive from colour/temperature.
    var wantMode = preset.mode
    if (wantMode == null) {
        wantMode = when {
            colour != null && "colour" in dps.modeValues -> "colour"
            tempPct != null && "white" in dps.modeValues -> "white"
            else -> null
        }
    }
    if (wantMode != null) {
        val modeId = dps.modeId
        if (modeId != null) {
            if (wantMode in dps.modeValues) {
                writes.add(modeId to wantMode)
            } else {
                notes.add("mode '$wantMode' skipped (device modes: ${dps.modeValues.joinToString("/")})")
            }
        } else {
            notes.add("mode '$wantMode' skipped (no mode DP)")
        }
    }
    return LightPresetPlan(writes, notes)
}
