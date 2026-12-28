package io.github.jasonlshelton.librearm

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Pressure
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Ported from Core/Health.swift in LibreArm for iOS, saving to Health Connect instead of Apple Health.

interface HealthStore {
    suspend fun saveBloodPressure(reading: BpReading, time: Instant)
    suspend fun saveHeartRate(bpm: Double, time: Instant)
}

sealed interface HealthSaveState {
    data object Idle : HealthSaveState
    data object Saving : HealthSaveState
    data object Saved : HealthSaveState

    /** Not saved, or only partly saved. [message] says which. */
    data class Problem(val message: String) : HealthSaveState
}

class Health(private val store: HealthStore) {
    private val _saveState = MutableStateFlow<HealthSaveState>(HealthSaveState.Idle)
    val saveState: StateFlow<HealthSaveState> = _saveState.asStateFlow()

    fun resetSaveState() {
        _saveState.value = HealthSaveState.Idle
    }

    suspend fun record(reading: BpReading, guest: Boolean, enabled: Boolean, time: Instant = Instant.now()) {
        _saveState.value = when {
            guest -> HealthSaveState.Problem("Guest measurement complete — not saved")
            !enabled -> HealthSaveState.Problem("Measurement complete — Health Connect saving is off")
            !reading.isWithinSupportedSaveRange -> HealthSaveState.Problem(
                "Not saved: this result is outside LibreArm's supported save range. Please repeat the measurement."
            )
            else -> {
                _saveState.value = HealthSaveState.Saving
                save(reading, time)
            }
        }
    }

    private suspend fun save(reading: BpReading, time: Instant): HealthSaveState {
        try {
            store.saveBloodPressure(reading, time)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            // Health Connect has its own limits and rejects some real, very high readings.
            return HealthSaveState.Problem(
                "Not saved: Health Connect doesn't accept a value this high or low. The reading above still stands, so write it down."
            )
        } catch (_: Exception) {
            return HealthSaveState.Problem(
                "Blood pressure was not saved. In Health Connect, open App permissions, LibreArm, then allow Blood pressure."
            )
        }
        val bpm = reading.hr ?: return HealthSaveState.Saved
        return try {
            store.saveHeartRate(bpm, time)
            HealthSaveState.Saved
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            HealthSaveState.Problem(
                "Blood pressure saved; heart rate was not saved. Check LibreArm's Heart rate access in Health Connect."
            )
        }
    }
}

class HealthConnectStore(private val context: Context) : HealthStore {
    val isAvailable: Boolean
        get() = HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    // Created only when needed, because this throws on phones without Health Connect.
    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    private val cuff = Device(type = Device.TYPE_UNKNOWN, manufacturer = "Qardio", model = "QardioArm")

    suspend fun hasPermissions(): Boolean =
        client.permissionController.getGrantedPermissions().containsAll(PERMISSIONS)

    override suspend fun saveBloodPressure(reading: BpReading, time: Instant) {
        client.insertRecords(
            listOf(
                BloodPressureRecord(
                    time = time,
                    zoneOffset = ZoneId.systemDefault().rules.getOffset(time),
                    metadata = Metadata.activelyRecorded(cuff),
                    systolic = Pressure.millimetersOfMercury(reading.sys),
                    diastolic = Pressure.millimetersOfMercury(reading.dia),
                )
            )
        )
    }

    override suspend fun saveHeartRate(bpm: Double, time: Instant) {
        // Heart rate is stored as a series, which needs a start before its end.
        val start = time.minusSeconds(1)
        val offset = ZoneId.systemDefault().rules.getOffset(time)
        client.insertRecords(
            listOf(
                HeartRateRecord(
                    startTime = start,
                    startZoneOffset = offset,
                    endTime = time,
                    endZoneOffset = offset,
                    samples = listOf(HeartRateRecord.Sample(start, bpm.roundToLong())),
                    metadata = Metadata.activelyRecorded(cuff),
                )
            )
        )
    }

    companion object {
        val PERMISSIONS = setOf(
            HealthPermission.getWritePermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(HeartRateRecord::class),
        )
    }
}
