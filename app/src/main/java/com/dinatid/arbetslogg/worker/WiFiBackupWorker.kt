package com.dinatid.arbetslogg.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.dinatid.arbetslogg.WorkLog
import com.dinatid.arbetslogg.data.AppEvent
import com.dinatid.arbetslogg.data.TimeRepository
import com.dinatid.arbetslogg.service.WiFiService
import com.dinatid.arbetslogg.service.WifiState
import com.dinatid.arbetslogg.service.WifiTracking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

class WiFiBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val repository = TimeRepository.getInstance(context)

    override suspend fun doWork(): Result {
        return try {
            WifiTracking.mutex.withLock { checkAndSyncStatus() }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("WiFiBackupWorker", "Fel vid bakgrundskontroll", e)
            Result.retry()
        }
    }

    private suspend fun checkAndSyncStatus() {
        val wifi = WifiTracking.readWifiState(applicationContext)
        if (wifi == WifiState.ConnectedUnknownSsid) {
            Log.i("WiFiBackupWorker", "Ansluten med <unknown ssid>; hoppar över kontrollen")
            return
        }
        if (WiFiService.isRunning) return

        val workplace = (wifi as? WifiState.Connected)?.workplace
        val lastLog = repository.getLastLog()
        val pendingDisconnect = WifiTracking.pendingDisconnect(applicationContext)
        val now = System.currentTimeMillis()
        Log.d("WiFiBackupWorker", "Wi-Fi: $wifi | Senaste loggtyp: ${lastLog?.type}")

        if (workplace != null) {
            WifiTracking.savePendingDisconnect(applicationContext, 0L)
            if (lastLog?.type != WorkLog.TYPE_IN && !repository.isManualOverride()) {
                repository.insertLog(WorkLog(type = WorkLog.TYPE_IN, timestamp = now, ssid = workplace))
                Log.i("WiFiBackupWorker", "Automatisk incheckning: $workplace")
                repository.emitEvent(AppEvent.RefreshData)
            }
        } else if (lastLog?.type == WorkLog.TYPE_IN && !WifiTracking.isManualOther(lastLog.ssid)) {
            val confirmedDisconnect = pendingDisconnect.takeIf { it >= lastLog.timestamp && it <= now }
            if (confirmedDisconnect != null && now - confirmedDisconnect < WifiTracking.GRACE_PERIOD_MS) return

            repository.insertLogoutWithMidnightSplit(lastLog.timestamp, confirmedDisconnect ?: now, lastLog.ssid, false)
            WifiTracking.savePendingDisconnect(applicationContext, 0L)
            Log.i("WiFiBackupWorker", "Automatisk utcheckning: ${lastLog.ssid}")
            repository.emitEvent(AppEvent.RefreshData)
        } else {
            WifiTracking.savePendingDisconnect(applicationContext, 0L)
        }
    }
}
