package com.emi.tuyeasie.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.alibaba.fastjson.JSON
import com.emi.tuyeasie.data.ManualDataPoint
import com.emi.tuyeasie.data.TuyaDataPointSchema
import kotlin.math.roundToInt

/**
 * Friendly controls for LSC / Tuya lights (lightbars, bulbs, strips).
 *
 * Tuya lights exist in two generations:
 *  - Current: DP 20 switch_led, 21 work_mode, 22 bright_value(_v2), 23 temp_value(_v2), 24 colour_data(_v2)
 *  - Older:   DP 1 switch, 2 bright, 3 temp, 4 mode, 5 colour
 *
 * The exact IDs are read from the device schema downloaded by the SDK, so both generations work.
 */
internal data class LightDps(
    val switchId: String?,
    val modeId: String?,
    val brightId: String?,
    val tempId: String?,
    val colourId: String?,
    val brightRange: IntRange,
    val tempRange: IntRange,
    val modeValues: List<String>,
    val colourSchema: TuyaDataPointSchema?
)

private fun propInt(propertyJson: String, key: String): Int? =
    runCatching { JSON.parseObject(propertyJson)?.getInteger(key) }.getOrNull()

private fun propRange(propertyJson: String): List<String> =
    runCatching {
        val array = JSON.parseObject(propertyJson)?.getJSONArray("range") ?: return@runCatching emptyList()
        (0 until array.size).mapNotNull { array.getString(it) }
    }.getOrDefault(emptyList())

internal fun detectLightDps(points: List<TuyaDataPointSchema>): LightDps? {
    fun pick(vararg codes: String): TuyaDataPointSchema? = codes.firstNotNullOfOrNull { code -> points.firstOrNull { it.code == code } }

    val switch = pick("switch_led", "switch", "switch_1")
        ?: points.firstOrNull { it.code.startsWith("switch") && it.schemaType == "bool" }
    val bright = pick("bright_value_v2", "bright_value", "bright")
    val temp = pick("temp_value_v2", "temp_value", "temp")
    val colour = pick("colour_data_v2", "colour_data", "colour")
    val mode = pick("work_mode", "mode")
    val isLight = switch?.code == "switch_led" ||
        (bright != null && (temp != null || colour != null)) ||
        (colour != null && (mode != null || switch != null)) ||
        (temp != null && mode != null && points.size <= 16)
    if (!isLight) return null

    val brightMin = bright?.propertyJson?.let { propInt(it, "min") } ?: 10
    val brightMax = bright?.propertyJson?.let { propInt(it, "max") } ?: 1000
    val tempMin = temp?.propertyJson?.let { propInt(it, "min") } ?: 0
    val tempMax = temp?.propertyJson?.let { propInt(it, "max") } ?: 1000
    val modes = mode?.propertyJson?.let { propRange(it) }.orEmpty().ifEmpty {
        if (mode != null) listOf("white", "colour") else emptyList()
    }
    return LightDps(
        switchId = switch?.takeIf { it.writable }?.id,
        modeId = mode?.takeIf { it.writable }?.id,
        brightId = bright?.takeIf { it.writable }?.id,
        tempId = temp?.takeIf { it.writable }?.id,
        colourId = colour?.takeIf { it.writable }?.id,
        brightRange = if (brightMin < brightMax) brightMin..brightMax else 10..1000,
        tempRange = if (tempMin < tempMax) tempMin..tempMax else 0..1000,
        modeValues = modes,
        colourSchema = colour
    )
}

internal fun asBool(value: Any?): Boolean = when (value) {
    is Boolean -> value
    is Number -> value.toInt() != 0
    is String -> value.equals("true", ignoreCase = true) || value == "1"
    else -> false
}

internal fun asInt(value: Any?, fallback: Int): Int = when (value) {
    is Number -> value.toInt()
    is String -> value.toIntOrNull() ?: fallback
    else -> fallback
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LightControlCard(state: OnboardingUiState, viewModel: OnboardingViewModel) {
    val device = state.activatedDevice ?: return
    val points = state.capabilities?.dataPoints ?: return
    val dps = remember(points) { detectLightDps(points) } ?: return

    // Load the current values when the device panel opens.
    LaunchedEffect(device.deviceId) { viewModel.refreshDataPoints() }

    val switchPoint = dps.switchId?.let { state.manualDataPoints[it] }
    val modePoint = dps.modeId?.let { state.manualDataPoints[it] }
    val brightPoint = dps.brightId?.let { state.manualDataPoints[it] }
    val tempPoint = dps.tempId?.let { state.manualDataPoints[it] }
    val colourPoint = dps.colourId?.let { state.manualDataPoints[it] }
    val currentMode = modePoint?.value?.toString()
    val hasColour = dps.colourId != null
    val context = LocalContext.current
    var presets by remember { mutableStateOf(loadLightPresets(context)) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var presetName by remember { mutableStateOf("") }
    val anyBusy = state.manualDataPoints.values.any { it.reading || it.writing }
    val hasAnyValue = listOfNotNull(switchPoint, modePoint, brightPoint, tempPoint, colourPoint).any { it.value != null }

    HaCard(title = "Light") {
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (dps.switchId != null && switchPoint != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Power", style = MaterialTheme.typography.titleMedium)
                        Text(
                            when {
                                switchPoint.writing || switchPoint.reading -> "Updating…"
                                asBool(switchPoint.value) -> "On"
                                switchPoint.value == null -> "No state reported yet"
                                else -> "Off"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = asBool(switchPoint.value),
                        enabled = !switchPoint.writing,
                        onCheckedChange = { viewModel.setDataPoint(dps.switchId, it.toString()) }
                    )
                }
            }

            if (dps.modeId != null && modePoint != null && dps.modeValues.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Mode", style = MaterialTheme.typography.titleSmall)
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        dps.modeValues.forEach { mode ->
                            FilterChip(
                                selected = currentMode == mode,
                                enabled = !modePoint.writing,
                                onClick = { if (currentMode != mode) viewModel.setDataPoint(dps.modeId, mode) },
                                label = { Text(mode.replaceFirstChar { it.uppercase() }) }
                            )
                        }
                    }
                    if (currentMode == "scene") {
                        Text(
                            "Scenes are sent from Data points → scene_data / scene_data_v2.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (dps.brightId != null && brightPoint != null) {
                LightSlider(
                    label = "Brightness",
                    point = brightPoint,
                    range = dps.brightRange,
                    onSet = { value -> viewModel.setDataPoint(dps.brightId, value.toString()) }
                )
            }

            if (dps.tempId != null && tempPoint != null) {
                LightSlider(
                    label = "Colour temperature",
                    hintStart = "Warm",
                    hintEnd = "Cool",
                    point = tempPoint,
                    range = dps.tempRange,
                    onSet = { value ->
                        // Most Tuya lights only apply temp_value while in white mode.
                        if (dps.modeId != null && dps.modeValues.contains("white") && currentMode != "white" && !modePoint?.writing.orFalse()) {
                            viewModel.setDataPoint(dps.modeId, "white")
                        }
                        viewModel.setDataPoint(dps.tempId, value.toString())
                    }
                )
            }

            if (hasColour && colourPoint != null) {
                ColorControls(
                    dps = dps,
                    colourPoint = colourPoint,
                    modePoint = modePoint,
                    currentMode = currentMode,
                    onSetColour = { json ->
                        if (dps.modeId != null && dps.modeValues.contains("colour") && currentMode != "colour" && !modePoint?.writing.orFalse()) {
                            viewModel.setDataPoint(dps.modeId, "colour")
                        }
                        viewModel.setDataPoint(dps.colourId, json)
                    }
                )
            }

            if (switchPoint?.value == null && brightPoint?.value == null && tempPoint?.value == null && colourPoint?.value == null) {
                Text(
                    "Waiting for the device to report its state. Make sure it is powered and online.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("Presets", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
            if (presets.isEmpty()) {
                Text(
                    "No presets yet. Set this light how you like it, then save the current state as a preset.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.forEach { preset ->
                        InputChip(
                            selected = false,
                            enabled = !anyBusy,
                            onClick = { viewModel.applyLightPreset(preset) },
                            label = { Text(preset.name) },
                            trailingIcon = {
                                IconButton(
                                    onClick = {
                                        val updated = loadLightPresets(context).filterNot { it.name.equals(preset.name, ignoreCase = true) }
                                        saveLightPresets(context, updated)
                                        presets = loadLightPresets(context)
                                        viewModel.notify("Deleted preset '${preset.name}'")
                                    },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Delete preset ${preset.name}", modifier = Modifier.size(16.dp))
                                }
                            }
                        )
                    }
                }
            }
            OutlinedButtonWide(
                text = "Save current state as preset",
                enabled = hasAnyValue && !anyBusy,
                onClick = { presetName = ""; showPresetDialog = true }
            )
            OutlinedButtonWide(
                text = "Apply random saved preset",
                enabled = presets.isNotEmpty() && !anyBusy,
                onClick = {
                    val candidates = presets.filter { preset ->
                        planLightPreset(preset, device, points, state.manualDataPoints).writes.isNotEmpty()
                    }
                    if (candidates.isEmpty()) {
                        viewModel.notify("No saved preset is compatible with ${device.name} yet")
                    } else {
                        viewModel.applyLightPreset(candidates.random())
                    }
                }
            )
            OutlinedButtonWide(
                text = "Create & save random preset",
                enabled = !anyBusy,
                onClick = {
                    val current = loadLightPresets(context)
                    val generated = generateRandomLightPreset(nextRandomLightPresetName(current), device, points)
                    if (generated == null) {
                        viewModel.notify("${device.name} exposes no controllable light fields")
                    } else {
                        saveLightPresets(context, current + generated)
                        presets = loadLightPresets(context)
                        viewModel.notify("Saved random preset '${generated.name}'")
                    }
                }
            )
            Text(
                "Presets are shared across your lights: settings a model does not support are skipped when applied. Tap a preset to apply it; use its × to delete it. Random presets only use modes and DP ranges this light supports.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            state.dataPointsError?.let { InlineError(it) }
        }
    }

    if (showPresetDialog) {
        val trimmed = presetName.trim()
        val exists = presets.any { it.name.equals(trimmed, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { showPresetDialog = false },
            title = { Text("Save preset") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Saves the current power, mode, colour, brightness, colour temperature and extra light data points of ${device.name}.")
                    OutlinedTextField(
                        value = presetName,
                        onValueChange = { presetName = it },
                        label = { Text("Preset name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = trimmed.isNotEmpty(),
                    onClick = {
                        val preset = buildLightPreset(trimmed, state)
                        if (preset == null) {
                            viewModel.notify("No light state to save yet")
                        } else {
                            val updated = loadLightPresets(context).filterNot { it.name.equals(preset.name, ignoreCase = true) } + preset
                            saveLightPresets(context, updated)
                            presets = loadLightPresets(context)
                            showPresetDialog = false
                            viewModel.notify("Saved preset '${preset.name}'")
                        }
                    }
                ) { Text(if (exists) "Overwrite" else "Save") }
            },
            dismissButton = { TextButton(onClick = { showPresetDialog = false }) { Text("Cancel") } }
        )
    }
}

private fun Boolean?.orFalse(): Boolean = this == true

@Composable
private fun LightSlider(
    label: String,
    point: ManualDataPoint,
    range: IntRange,
    onSet: (Int) -> Unit,
    hintStart: String? = null,
    hintEnd: String? = null
) {
    val incoming = asInt(point.value, range.first)
    var local by remember(point.id) { mutableStateOf(incoming.coerceIn(range)) }
    LaunchedEffect(incoming) { if (!point.writing) local = incoming.coerceIn(range) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(
                if (point.value == null) "—" else "${local.coerceIn(range)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Slider(
            value = local.toFloat(),
            onValueChange = { local = it.roundToInt().coerceIn(range) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            enabled = !point.writing,
            onValueChangeFinished = { onSet(local) }
        )
        if (hintStart != null || hintEnd != null) {
            Row(Modifier.fillMaxWidth()) {
                Text(hintStart.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(Modifier.weight(1f))
                Text(hintEnd.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun inferColourFormat(schema: TuyaDataPointSchema, current: Any?): String {
    val text = current?.toString()?.trim().orEmpty()
    if (Regex("[0-9a-fA-F]{12}").matches(text)) return "hex12"
    if (text.startsWith("{")) {
        val rawSat = runCatching { JSON.parseObject(text)?.getFloat("s") }.getOrNull()
        return if (rawSat != null && rawSat > 255f) "json_v2" else if (schema.code.endsWith("_v2")) "json_v2" else "json_v1"
    }
    val prop = runCatching { JSON.parseObject(schema.propertyJson) }.getOrNull()
    val ptype = prop?.getString("type")?.lowercase().orEmpty()
    if (ptype == "json") return if (schema.code.endsWith("_v2")) "json_v2" else "json_v1"
    if (ptype == "string" || prop?.containsKey("maxlen") == true) return "hex12"
    return if (schema.code.endsWith("_v2")) "json_v2" else "hex12"
}

internal fun parseColour(value: Any?, format: String): Triple<Int, Int, Int>? {
    val text = value?.toString()?.trim().orEmpty()
    if (format == "hex12" && Regex("[0-9a-fA-F]{12}").matches(text)) {
        val hue = text.substring(0, 4).toInt(16).coerceIn(0, 360)
        val sat = (text.substring(4, 8).toInt(16) / 10f).roundToInt().coerceIn(0, 100)
        val level = (text.substring(8, 12).toInt(16) / 10f).roundToInt().coerceIn(0, 100)
        return Triple(hue, sat, level)
    }
    val json = when (value) {
        is String -> runCatching { JSON.parseObject(value) }.getOrNull()
        is Map<*, *> -> runCatching { JSON.parseObject(JSON.toJSONString(value)) }.getOrNull()
        else -> null
    } ?: return null
    val hue = json.getFloat("h")?.roundToInt()?.coerceIn(0, 360) ?: return null
    val rawSat = json.getFloat("s") ?: return null
    val rawVal = json.getFloat("v") ?: return null
    val sat = if (format == "json_v2") (rawSat / 10f).roundToInt() else (rawSat * 100f / 255f).roundToInt()
    val level = if (format == "json_v2") (rawVal / 10f).roundToInt() else (rawVal * 100f / 255f).roundToInt()
    return Triple(hue, sat.coerceIn(0, 100), level.coerceIn(0, 100))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColorControls(
    dps: LightDps,
    colourPoint: ManualDataPoint,
    modePoint: ManualDataPoint?,
    currentMode: String?,
    onSetColour: (String) -> Unit
) {
    val colourFormat = remember(colourPoint.value, dps.colourSchema) {
        dps.colourSchema?.let { inferColourFormat(it, colourPoint.value) } ?: "hex12"
    }
    val incoming = remember(colourPoint.value, colourFormat) { parseColour(colourPoint.value, colourFormat) }
    var hue by remember(colourPoint.id) { mutableStateOf(incoming?.first ?: 0) }
    var sat by remember(colourPoint.id) { mutableStateOf(incoming?.second ?: 100) }
    var level by remember(colourPoint.id) { mutableStateOf(incoming?.third ?: 100) }
    // Colour-only lights (like LSC Monitor Strip) have no brightness DP; dimming is the HSV value component.
    val showLevel = dps.brightId == null
    LaunchedEffect(incoming) {
        if (incoming != null && !colourPoint.writing) {
            hue = incoming.first
            sat = incoming.second
            if (showLevel) level = incoming.third
        }
    }
    fun payloadFor(h: Int, s: Int, v: Int = if (showLevel) level else 100): String {
        val hh = h.coerceIn(0, 360)
        val ss = s.coerceIn(0, 100)
        val vv = v.coerceIn(0, 100)
        return when (colourFormat) {
            // Newer Tuya lights (e.g. LSC Monitor Strip) expect a 12-hex-digit string: hhhhssssvvvv.
            "hex12" -> "%04x%04x%04x".format(hh, ss * 10, vv * 10)
            "json_v2" -> "{\"h\":$hh,\"s\":${ss * 10},\"v\":${vv * 10}}"
            else -> "{\"h\":$hh,\"s\":${ss * 255 / 100},\"v\":${vv * 255 / 100}}"
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(android.graphics.Color.HSVToColor(floatArrayOf(hue.toFloat().coerceIn(0f, 360f), sat / 100f, 1f))))
            )
            Column(Modifier.weight(1f)) {
                Text("Colour", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    if (colourPoint.value == null) "No colour reported yet" else "Hue $hue° · Saturation $sat%" + (if (showLevel) " · Level $level%" else ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "Red" to (0 to 100),
                "Green" to (120 to 100),
                "Blue" to (240 to 100),
                "Warm" to (30 to 85),
                "Pink" to (325 to 85)
            ).forEach { (name, pair) ->
                val selected = incoming != null && incoming.first == pair.first && incoming.second == pair.second
                FilterChip(
                    selected = selected,
                    enabled = !colourPoint.writing && !modePoint?.writing.orFalse(),
                    onClick = {
                        hue = pair.first
                        sat = pair.second
                        onSetColour(payloadFor(pair.first, pair.second))
                    },
                    label = { Text(name) }
                )
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Hue", style = MaterialTheme.typography.labelMedium, modifier = Modifier.size(width = 64.dp, height = 20.dp))
            Slider(
                value = hue.toFloat(),
                onValueChange = { hue = it.roundToInt().coerceIn(0, 360) },
                valueRange = 0f..360f,
                enabled = !colourPoint.writing,
                modifier = Modifier.weight(1f)
            )
            Text("$hue°", style = MaterialTheme.typography.labelMedium)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Sat", style = MaterialTheme.typography.labelMedium, modifier = Modifier.size(width = 64.dp, height = 20.dp))
            Slider(
                value = sat.toFloat(),
                onValueChange = { sat = it.roundToInt().coerceIn(0, 100) },
                valueRange = 0f..100f,
                enabled = !colourPoint.writing,
                modifier = Modifier.weight(1f)
            )
            Text("$sat%", style = MaterialTheme.typography.labelMedium)
        }
        if (showLevel) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Level", style = MaterialTheme.typography.labelMedium, modifier = Modifier.size(width = 64.dp, height = 20.dp))
                Slider(
                    value = level.toFloat(),
                    onValueChange = { level = it.roundToInt().coerceIn(0, 100) },
                    valueRange = 0f..100f,
                    enabled = !colourPoint.writing,
                    modifier = Modifier.weight(1f)
                )
                Text("$level%", style = MaterialTheme.typography.labelMedium)
            }
        }
        OutlinedButtonWide(
            text = if (currentMode == "scene") "Switch to colour mode & apply" else "Apply colour",
            enabled = !colourPoint.writing && !modePoint?.writing.orFalse(),
            onClick = { onSetColour(payloadFor(hue, sat)) }
        )
    }
}

@Composable
private fun OutlinedButtonWide(text: String, enabled: Boolean, onClick: () -> Unit) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(44.dp)
    ) { Text(text) }
}
