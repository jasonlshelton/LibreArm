package io.github.jasonlshelton.librearm

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val link = AndroidCuffLink(app)
    private var connectRequested = false

    val healthStore = HealthConnectStore(app)
    val health = Health(healthStore)
    val bp = BpClient(link) { delayMs, block ->
        val task = Runnable { block() }
        handler.postDelayed(task, delayMs)
        val cancel = { handler.removeCallbacks(task) }
        cancel
    }

    var saveToHealth by mutableStateOf(prefs.getBoolean("autoSaveToHealth", true))
        private set
    var readingCount by mutableIntStateOf(prefs.getInt("readingCount", 1).coerceIn(1, 3))
        private set
    var delayBetweenRuns by mutableIntStateOf(prefs.getInt("delayBetweenRuns", 30).coerceIn(15, 60))
        private set
    var nextIsGuest by mutableStateOf(false)
        private set

    /** Shown when a permission is missing. */
    var permissionMessage by mutableStateOf<String?>(null)

    init {
        bp.readingCount = readingCount
        bp.delayBetweenRuns = delayBetweenRuns
        bp.onFinalReading = { reading, wasGuest ->
            if (wasGuest) nextIsGuest = false
            viewModelScope.launch { health.record(reading, guest = wasGuest, enabled = saveToHealth) }
        }
    }

    /** Connects the first time the screen opens. Later attempts come from Retry Connection. */
    fun connectOnce() {
        if (connectRequested) return
        connectRequested = true
        bp.startConnect()
    }

    fun changeSaveToHealth(value: Boolean) {
        saveToHealth = value
        prefs.edit().putBoolean("autoSaveToHealth", value).apply()
    }

    fun changeReadingCount(value: Int) {
        readingCount = value
        bp.readingCount = value
        prefs.edit().putInt("readingCount", value).apply()
    }

    fun changeDelay(value: Int) {
        delayBetweenRuns = value
        bp.delayBetweenRuns = value
        prefs.edit().putInt("delayBetweenRuns", value).apply()
    }

    fun changeGuest(value: Boolean) {
        nextIsGuest = value
        health.resetSaveState()
    }

    fun startOrStop() {
        if (bp.state.value.isMeasuring) {
            bp.cancelMeasurement()
        } else {
            health.resetSaveState()
            bp.startMeasurement(guest = nextIsGuest)
        }
    }

    override fun onCleared() {
        // Leaving mid-measurement must stop the cuff, so give the command time to reach it.
        val wasMeasuring = bp.state.value.isMeasuring
        bp.cancelMeasurement()
        handler.postDelayed({ link.destroy() }, if (wasMeasuring) 1_000 else 0)
    }
}
