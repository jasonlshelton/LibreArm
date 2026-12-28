package io.github.jasonlshelton.librearm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

// Ported from LibreArmTests/BloodPressureMeasurementTests.swift.
class BloodPressureMeasurementTest {
    private fun errorFor(data: ByteArray) =
        assertThrows(BloodPressureParseException::class.java) { BloodPressureMeasurementParser.parse(data) }.error

    @Test fun parsesPulseAndIrregularStatus() {
        val reading = BloodPressureMeasurementParser.parse(bytes(0x14, 0x78, 0, 0x50, 0, 0x5D, 0, 0x48, 0, 0x04, 0))
        assertEquals(BpReading(120.0, 80.0, 93.0, 72.0, irregularPulseDetected = true), reading)
    }

    @Test fun convertsKPaToMmHg() {
        val reading = BloodPressureMeasurementParser.parse(bytes(0x01, 0xA0, 0xF0, 0x2B, 0xE4, 0x7C, 0xF0))
        assertEquals(120.01, reading.sys, 0.1)
        assertEquals(80.03, reading.dia, 0.1)
    }

    @Test fun rejectsEveryReservedPressureValue() {
        for (raw in 0x07FE..0x0802) {
            assertEquals(ParseError.UnavailablePressure, errorFor(bytes(0, raw and 0xFF, raw shr 8, 0x50, 0, 0x5D, 0)))
        }
    }

    @Test fun rejectsShortTruncatedAndReservedPackets() {
        assertEquals(ParseError.TooShort, errorFor(bytes(0, 0x78, 0)))
        assertEquals(ParseError.TruncatedOptionalField, errorFor(bytes(0x10, 0x78, 0, 0x50, 0, 0x5D, 0, 0x04)))
        assertEquals(ParseError.UnsupportedReservedFlags, errorFor(bytes(0x20, 0x78, 0, 0x50, 0, 0x5D, 0)))
    }

    @Test fun averagesAndPreservesIrregularFlag() {
        val result = BpReading.average(
            listOf(BpReading(120.0, 80.0, 93.0, 70.0), BpReading(130.0, 90.0, 103.0, 74.0, true))
        )
        assertEquals(BpReading(125.0, 85.0, 98.0, 72.0, true), result)
    }

    @Test fun averageAllowsMissingHeartRate() {
        assertEquals(70.0, BpReading.average(listOf(BpReading(120.0, 80.0, hr = 70.0), BpReading(130.0, 90.0)))!!.hr!!, 0.0)
    }

    @Test fun severeReadingRemainsValid() {
        val reading = BpReading(240.0, 130.0)
        assertTrue(reading.isStructurallyValid && reading.isWithinSupportedSaveRange)
        assertEquals(HomeBloodPressureGuide.Severe, HomeBloodPressureGuide.classify(240.0, 130.0))
    }

    @Test fun unsupportedReadingIsValidButNotSaved() {
        val reading = BpReading(280.0, 130.0)
        assertTrue(reading.isStructurallyValid)
        assertFalse(reading.isWithinSupportedSaveRange)
    }

    @Test fun rejectsSystolicNotAboveDiastolic() {
        assertFalse(BpReading(80.0, 90.0).isStructurallyValid)
        assertFalse(BpReading(90.0, 90.0).isWithinSupportedSaveRange)
    }

    @Test fun homeGuideBoundaries() {
        fun check(sys: Int, dia: Int, expected: HomeBloodPressureGuide) =
            assertEquals(expected, HomeBloodPressureGuide.classify(sys.toDouble(), dia.toDouble()))
        check(134, 84, HomeBloodPressureGuide.BelowThreshold)
        check(135, 84, HomeBloodPressureGuide.Raised)
        check(149, 95, HomeBloodPressureGuide.High)
        check(180, 80, HomeBloodPressureGuide.Severe)
        check(120, 120, HomeBloodPressureGuide.Severe)
    }
}
