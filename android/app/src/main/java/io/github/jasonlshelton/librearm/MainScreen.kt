package io.github.jasonlshelton.librearm

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

private val Blue = Color(0xFF0A6FE8)
private val Warning = Color(0xFFC25E00)
private val Good = Color(0xFF1E8E3E)

@Composable
fun LibreArmTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(primary = Blue),
        content = content,
    )
}

@Composable
fun MainScreen(model: AppViewModel, onRetry: () -> Unit, onSaveToHealthChange: (Boolean) -> Unit) {
    val state by model.bp.state.collectAsStateWithLifecycle()
    val saveState by model.health.saveState.collectAsStateWithLifecycle()

    Scaffold(bottomBar = { Footer() }) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Header(state)
                // Recovery comes first so a pairing problem isn't hidden below the settings.
                Recovery(state, model.permissionMessage, onRetry)
                ReadingCard(state)
                // Kept next to the reading so a failed save is hard to miss.
                HealthStatus(saveState)
                MeasurementControls(model, state)
                Settings(model, state, onSaveToHealthChange)
            }
        }
    }
}

@Composable
private fun Header(state: BpState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("LibreArm: Blood Pressure", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Caption(state.batteryStatus)
        Text(state.status, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Recovery(state: BpState, permissionMessage: String?, onRetry: () -> Unit) {
    if (permissionMessage != null) Text(permissionMessage, color = Warning, style = MaterialTheme.typography.bodySmall)
    if (!state.canRetryConnection) return
    if (state.requiresReconnect) {
        Caption("Check that the cuff has stopped, then retry the connection before measuring again.")
    }
    OutlinedButton(onClick = onRetry) { Text("Retry Connection") }
}

@Composable
private fun ReadingCard(state: BpState) {
    val final = state.lastReading
    val reading = final ?: state.liveReading
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(14.dp))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            reading?.let { "${it.sys.roundToInt()}/${it.dia.roundToInt()} mmHg" } ?: "—/— mmHg",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        val map = reading?.map?.roundToInt()?.toString() ?: "—"
        val pulse = reading?.hr?.roundToInt()?.toString() ?: "—"
        Text("$map MAP  |  $pulse bpm", color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (final?.irregularPulseDetected == true) {
            Text(
                "Device-reported irregular pulse; this is not a diagnosis.",
                color = Warning, style = MaterialTheme.typography.bodySmall,
            )
        }
        if (final != null && !final.isWithinSupportedSaveRange) {
            Text(
                "Outside LibreArm's supported save range; visible but not saved.",
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            )
        }
        HypertensionGraph(reading?.sys, reading?.dia, showsClassification = final != null)
    }
}

@Composable
private fun MeasurementControls(model: AppViewModel, state: BpState) {
    val batteryCritical = (state.batteryLevel ?: 100) <= BpClient.CRITICAL_BATTERY
    Button(
        onClick = model::startOrStop,
        enabled = state.isMeasuring || (state.canMeasure && !batteryCritical),
        colors = if (state.isMeasuring) {
            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
        } else {
            ButtonDefaults.buttonColors()
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) {
        Text(
            when {
                state.isMeasuring -> "Stop Measurement"
                model.nextIsGuest -> "Start Guest Measurement"
                else -> "Start Measurement"
            },
            style = MaterialTheme.typography.titleMedium,
        )
    }
    LabeledSwitch(
        label = "Guest measurement",
        detail = "One run only; it will not be saved to Health Connect.",
        checked = model.nextIsGuest,
        enabled = !state.isMeasuring,
        onChange = model::changeGuest,
    )
}

@Composable
private fun Settings(model: AppViewModel, state: BpState, onSaveToHealthChange: (Boolean) -> Unit) {
    val enabled = !state.isMeasuring && !model.nextIsGuest
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.55f)
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(8.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Measurement settings", fontWeight = FontWeight.Bold)
        LabeledSwitch(
            label = "Save owner readings to Health Connect",
            checked = model.saveToHealth,
            enabled = enabled,
            onChange = onSaveToHealthChange,
        )
        Caption("Readings to average")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for (count in 1..3) {
                SegmentedButton(
                    selected = model.readingCount == count,
                    onClick = { model.changeReadingCount(count) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(count - 1, 3),
                ) { Text("$count") }
            }
        }
        if (model.readingCount > 1) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Delay", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = model.delayBetweenRuns.toFloat(),
                    onValueChange = { model.changeDelay((it / 15).roundToInt() * 15) },
                    valueRange = 15f..60f,
                    steps = 2,
                    enabled = enabled,
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Delay between readings" },
                )
                Text("${model.delayBetweenRuns}s", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun HealthStatus(state: HealthSaveState) {
    val (text, color) = when (state) {
        HealthSaveState.Idle -> return
        HealthSaveState.Saving -> "Saving to Health Connect…" to MaterialTheme.colorScheme.onSurfaceVariant
        HealthSaveState.Saved -> "✓ Saved to Health Connect" to Good
        is HealthSaveState.Problem -> state.message to Warning
    }
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun LabeledSwitch(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    detail: String? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label)
            if (detail != null) Caption(detail)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun Caption(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Footer() {
    Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainer).navigationBarsPadding()) {
        HorizontalDivider()
        Text(
            buildAnnotatedString {
                append("Android port of ")
                withLink(LinkAnnotation.Url("https://github.com/ptylr/LibreArm")) { append("LibreArm by Paul Taylor") }
                append(" • v${BuildConfig.VERSION_NAME}")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(12.dp),
        )
    }
}
