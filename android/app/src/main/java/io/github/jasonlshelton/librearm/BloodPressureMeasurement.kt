package io.github.jasonlshelton.librearm

import kotlin.math.pow

// Ported from Core/BloodPressureMeasurement.swift in LibreArm for iOS.

data class BpReading(
    val sys: Double,
    val dia: Double,
    val map: Double? = null,
    val hr: Double? = null,
    val irregularPulseDetected: Boolean = false,
) {
    val isComplete: Boolean
        get() = sys.isFinite() && dia.isFinite() && sys > 0 && dia > 0

    val isStructurallyValid: Boolean
        get() = isComplete && sys > dia

    val isWithinSupportedSaveRange: Boolean
        get() = isStructurallyValid &&
            sys in 40.0..260.0 &&
            dia in 20.0..200.0 &&
            (hr == null || (hr.isFinite() && hr in 20.0..220.0))

    companion object {
        fun average(readings: List<BpReading>): BpReading? {
            if (readings.isEmpty() || !readings.all { it.isStructurallyValid }) return null
            val maps = readings.mapNotNull { it.map }.filter { it.isFinite() }
            val heartRates = readings.mapNotNull { it.hr }.filter { it.isFinite() }
            return BpReading(
                sys = readings.map { it.sys }.average(),
                dia = readings.map { it.dia }.average(),
                map = if (maps.isEmpty()) null else maps.average(),
                hr = if (heartRates.isEmpty()) null else heartRates.average(),
                irregularPulseDetected = readings.any { it.irregularPulseDetected },
            )
        }
    }
}

enum class ParseError { TooShort, TruncatedOptionalField, UnsupportedReservedFlags, UnavailablePressure }

class BloodPressureParseException(val error: ParseError) : Exception(error.name)

object BloodPressureMeasurementParser {
    private const val KPA_TO_MMHG = 7.500_615_758_456_563

    fun parse(data: ByteArray): BpReading {
        val bytes = IntArray(data.size) { data[it].toInt() and 0xFF }
        fun need(count: Int) {
            if (bytes.size < count) throw BloodPressureParseException(ParseError.TruncatedOptionalField)
        }
        if (bytes.size < 7) throw BloodPressureParseException(ParseError.TooShort)

        val flags = bytes[0]
        if (flags and 0b1110_0000 != 0) throw BloodPressureParseException(ParseError.UnsupportedReservedFlags)

        val systolic = decodeSFloat(bytes[1], bytes[2])
        val diastolic = decodeSFloat(bytes[3], bytes[4])
        if (systolic == null || diastolic == null) throw BloodPressureParseException(ParseError.UnavailablePressure)
        val map = decodeSFloat(bytes[5], bytes[6])
        val multiplier = if (flags and 0x01 == 0) 1.0 else KPA_TO_MMHG

        var index = 7
        if (flags and 0x02 != 0) { // timestamp
            need(index + 7)
            index += 7
        }
        var heartRate: Double? = null
        if (flags and 0x04 != 0) {
            need(index + 2)
            heartRate = decodeSFloat(bytes[index], bytes[index + 1])
            index += 2
        }
        if (flags and 0x08 != 0) { // user ID
            need(index + 1)
            index += 1
        }
        var irregularPulse = false
        if (flags and 0x10 != 0) { // measurement status
            need(index + 2)
            irregularPulse = (bytes[index] or (bytes[index + 1] shl 8)) and 0x0004 != 0
            index += 2
        }
        if (index != bytes.size) throw BloodPressureParseException(ParseError.TruncatedOptionalField)

        return BpReading(
            sys = systolic * multiplier,
            dia = diastolic * multiplier,
            map = map?.let { it * multiplier },
            hr = heartRate,
            irregularPulseDetected = irregularPulse,
        )
    }

    fun decodeSFloat(lowByte: Int, highByte: Int): Double? {
        val raw = lowByte or (highByte shl 8)
        val mantissaBits = raw and 0x0FFF
        // IEEE 11073-20601 reserved special values: +Inf, NaN, NRes, Reserved, -Inf.
        if (mantissaBits in 0x07FE..0x0802) return null
        val mantissa = if (mantissaBits >= 0x0800) mantissaBits - 0x1000 else mantissaBits
        val exponentBits = raw shr 12
        val exponent = if (exponentBits >= 8) exponentBits - 16 else exponentBits
        return mantissa * 10.0.pow(exponent)
    }
}

enum class HomeBloodPressureGuide(val label: String, val symbol: String) {
    BelowThreshold("Below raised threshold", "✓"),
    Raised("Raised", "△"),
    High("High", "!"),
    Severe("Severe range", "⚠");

    companion object {
        fun classify(systolic: Double, diastolic: Double): HomeBloodPressureGuide = when {
            systolic >= 180 || diastolic >= 120 -> Severe
            systolic >= 150 || diastolic >= 95 -> High
            systolic >= 135 || diastolic >= 85 -> Raised
            else -> BelowThreshold
        }
    }
}
