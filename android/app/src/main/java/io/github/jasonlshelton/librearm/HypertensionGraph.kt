package io.github.jasonlshelton.librearm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

// Ported from App/HypertensionGraphView.swift in LibreArm for iOS.

private val SYSTOLIC_RANGE = 70.0..200.0
private val DIASTOLIC_RANGE = 40.0..130.0

// Highest systolic and diastolic of each zone, drawn largest first.
private val ZONES = listOf(
    Triple(200.0, 130.0, Color(0xFFFB7B7B)),
    Triple(180.0, 120.0, Color(0xFFFF8847)),
    Triple(150.0, 95.0, Color(0xFFFFB31A)),
    Triple(135.0, 85.0, Color(0xFF7DC242)),
)

private fun ClosedFloatingPointRange<Double>.fraction(value: Double) =
    ((value.coerceIn(this) - start) / (endInclusive - start)).toFloat()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HypertensionGraph(systolic: Double?, diastolic: Double?, showsClassification: Boolean) {
    var showGuidance by rememberSaveable { mutableStateOf(false) }
    val hasReading = systolic != null && diastolic != null
    val outside = hasReading && (systolic!! !in SYSTOLIC_RANGE || diastolic!! !in DIASTOLIC_RANGE)
    val outline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    val description =
        if (hasReading) "Blood pressure ${systolic!!.roundToInt()} over ${diastolic!!.roundToInt()} on the home reading chart"
        else "Home reading chart"

    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "SYS (up) and DIA (across), mmHg",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Canvas(Modifier.fillMaxWidth().height(142.dp).semantics { contentDescription = description }) {
            for ((maxSystolic, maxDiastolic, color) in ZONES) {
                val top = size.height * (1 - SYSTOLIC_RANGE.fraction(maxSystolic))
                drawRect(
                    color,
                    topLeft = Offset(0f, top),
                    size = Size(size.width * DIASTOLIC_RANGE.fraction(maxDiastolic), size.height - top),
                )
            }
            drawRect(outline, style = Stroke(1.dp.toPx()))
            if (hasReading) {
                val center = Offset(
                    size.width * DIASTOLIC_RANGE.fraction(diastolic!!),
                    size.height * (1 - SYSTOLIC_RANGE.fraction(systolic!!)),
                )
                drawCircle(Color.Black, 10.dp.toPx(), center)
                drawCircle(Color.White, 7.dp.toPx(), center)
            }
        }
        TextButton(onClick = { showGuidance = true }) {
            val label = when {
                showsClassification && hasReading ->
                    HomeBloodPressureGuide.classify(systolic!!, diastolic!!).let { "${it.symbol} ${it.label}" }
                hasReading -> "Measurement in progress"
                else -> "Home reading thresholds"
            }
            Text(
                label + (if (showsClassification && outside) " (outside chart)" else "") + "  ⓘ",
                fontWeight = FontWeight.Bold,
            )
        }
    }

    if (showGuidance) {
        ModalBottomSheet(onDismissRequest = { showGuidance = false }) {
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp), Arrangement.spacedBy(10.dp)) {
                Text("Blood Pressure Guide", style = MaterialTheme.typography.titleLarge)
                Text("✓ Below raised: under 135/85")
                Text("△ Raised: 135/85 or above")
                Text("! High: 150/95 or above")
                Text("⚠ Severe: 180/120 or above")
                Text(
                    "From NICE NG136 home-monitoring thresholds, updated February 2026. A single reading does not " +
                        "diagnose hypertension. A severe-range reading needs prompt medical advice.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
