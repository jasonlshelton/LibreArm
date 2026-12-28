package io.github.jasonlshelton.librearm

import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeStore(val pressureError: Exception? = null, val heartError: Exception? = null) : HealthStore {
    val saved = mutableListOf<String>()
    override suspend fun saveBloodPressure(reading: BpReading, time: Instant) {
        pressureError?.let { throw it }
        saved += "bp"
    }
    override suspend fun saveHeartRate(bpm: Double, time: Instant) {
        heartError?.let { throw it }
        saved += "hr"
    }
}

class HealthTest {
    private val reading = BpReading(120.0, 80.0, hr = 72.0)

    private fun record(store: FakeStore, reading: BpReading = this.reading, guest: Boolean = false, enabled: Boolean = true) =
        runBlocking { Health(store).apply { record(reading, guest, enabled) }.saveState.value }

    private fun message(state: HealthSaveState) = (state as HealthSaveState.Problem).message

    @Test fun savesPressureAndHeartRate() {
        val store = FakeStore()
        assertEquals(HealthSaveState.Saved, record(store))
        assertEquals(listOf("bp", "hr"), store.saved)
    }

    @Test fun guestAndDisabledReadingsAreNeverSaved() {
        val store = FakeStore()
        assertTrue(message(record(store, guest = true)).contains("Guest"))
        assertTrue(message(record(store, enabled = false)).contains("off"))
        assertTrue(store.saved.isEmpty())
    }

    @Test fun heartRateFailureKeepsBloodPressure() {
        val store = FakeStore(heartError = SecurityException())
        assertTrue(message(record(store)).startsWith("Blood pressure saved"))
        assertEquals(listOf("bp"), store.saved)
    }

    @Test fun explainsLimitsAndMissingPermission() {
        val high = BpReading(230.0, 120.0)
        assertTrue(message(record(FakeStore(IllegalArgumentException()), high)).contains("still stands"))
        assertTrue(message(record(FakeStore(SecurityException()))).contains("App permissions"))
    }
}
