package com.dinatid.arbetslogg.service

import android.annotation.SuppressLint
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dinatid.arbetslogg.R
import com.dinatid.arbetslogg.WorkLog
import com.dinatid.arbetslogg.data.AppEvent
import com.dinatid.arbetslogg.data.DailyPattern
import com.dinatid.arbetslogg.data.TimeRepository
import com.dinatid.arbetslogg.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.util.*
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission", "NewApi")
class WiFiService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val disconnectTimestamp: Long
        get() = WifiTracking.pendingDisconnect(this)
    private var countdownVisible = false
    private var warnedAboutUnknownSsid = false
    private val wifiCapabilities = ConcurrentHashMap<Network, NetworkCapabilities>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val connectivityManager by lazy { getSystemService(ConnectivityManager::class.java) }
    private val prefs by lazy { getSharedPreferences("arbetslogg_prefs", MODE_PRIVATE) }
    private var hasNotifiedOvertime = false
    private val OVERTIME_LIMIT_HOURS = 10.0
    private var lastLunchReminderDay = -1
    private var lastManualResetDay = -1
    private var lastLoginReminderDay = -1
    private var lastLogoutReminderDay = -1
    private var lastAskedGapTimestamp: Long = 0
    private var lastShownNotificationText: String? = null

    private lateinit var repository: TimeRepository

    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val observedDisconnect = intent.getLongExtra(EXTRA_DISCONNECT_TIME, 0L)
            launchWifiCheck {
                when (action) {
                    ACTION_LOGOUT_NOW, ACTION_START_LUNCH -> {
                        performLogout(System.currentTimeMillis())
                        terminateLogoutSequence()
                    }
                    ACTION_LOGOUT_LUNCH, ACTION_LOGOUT_DONE -> {
                        val comment = if (action == ACTION_LOGOUT_LUNCH) getString(R.string.calendar_lunch) else null
                        completePendingLogout(observedDisconnect, comment)
                    }
                }
            }
        }
    }

    private fun launchWifiCheck(block: suspend () -> Unit) {
        serviceScope.launch {
            try {
                WifiTracking.mutex.withLock { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ViRA_WIFI", "Fel vid Wi-Fi-kontroll", e)
            }
        }
    }

    private fun setPendingDisconnect(timestamp: Long) {
        if (disconnectTimestamp == timestamp) return
        WifiTracking.savePendingDisconnect(this, timestamp)
    }

    private suspend fun hideCountdown() {
        countdownVisible = false
        sendCountdownUpdate(-1)
        getSystemService(NotificationManager::class.java).cancel(PROACTIVE_NOTIFICATION_ID)
        repository.emitEvent(AppEvent.DismissProactiveDialog)
        updateNotification("ViRA Wi-Fi-vakt")
    }

    private suspend fun terminateLogoutSequence() {
        setPendingDisconnect(0L)
        hideCountdown()
        val manager = getSystemService(NotificationManager::class.java)
        for (id in 3..5) manager.cancel(id)
    }

    private suspend fun completePendingLogout(observedDisconnect: Long, comment: String?) {
        if (!countdownVisible || observedDisconnect == 0L || observedDisconnect != disconnectTimestamp) return
        performLogout(observedDisconnect, comment)
        terminateLogoutSequence()
    }

    override fun onCreate() {
        super.onCreate()
        repository = TimeRepository.getInstance(applicationContext)

        val filter = IntentFilter().apply {
            addAction(ACTION_LOGOUT_NOW)
            addAction(ACTION_START_LUNCH)
            addAction(ACTION_LOGOUT_LUNCH)
            addAction(ACTION_LOGOUT_DONE)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            actionReceiver,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )

        createNotificationChannel()
        try {
            startForeground(1, createNotification("ViRA Wi-Fi-vakt"))
        } catch (e: SecurityException) {
            Log.w("ViRA_WIFI", "Kan inte starta platstjänsten", e)
            stopSelf()
            return
        }
        isRunning = true
        setupWifiMonitoring()
        startBackupCheckLoop()

        Log.d("ViRA_WIFI", "Tjänsten startad - Kör initial koll")
        if (disconnectTimestamp != 0L) Log.i("ViRA_WIFI", "Återställde väntande Wi-Fi-utcheckning: $disconnectTimestamp")
        launchWifiCheck { checkCurrentWifi() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) return START_NOT_STICKY
        launchWifiCheck {
            when (intent?.action) {
                ACTION_FORCE_CHECK -> checkCurrentWifi()
                "CANCEL_COUNTDOWN", "TERMINATE_LOGOUT_SEQUENCE" -> terminateLogoutSequence()
                ACTION_COMPLETE_PENDING_LOGOUT -> completePendingLogout(
                    intent.getLongExtra(EXTRA_DISCONNECT_TIME, 0L),
                    intent.getStringExtra(EXTRA_LOGOUT_COMMENT)
                )
            }
        }
        return START_STICKY
    }

    private fun setupWifiMonitoring() {
        val networkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        // The flag belongs to the NetworkCallback constructor; registration uses the same overload.
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            WifiNetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        } else {
            WifiNetworkCallback()
        }
        connectivityManager.registerNetworkCallback(networkRequest, callback)
        networkCallback = callback
    }

    private inner class WifiNetworkCallback : ConnectivityManager.NetworkCallback {
        constructor() : super()
        constructor(flags: Int) : super(flags)

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            wifiCapabilities[network] = capabilities
            launchWifiCheck { checkCurrentWifi() }
        }

        override fun onLost(network: Network) {
            wifiCapabilities.remove(network)
            Log.d("ViRA_WIFI", "CALLBACK: onLost $network")
            launchWifiCheck { checkCurrentWifi() }
        }
    }

    private suspend fun checkCurrentWifi() {
        val wifi = WifiTracking.readWifiState(this, wifiCapabilities.toMap())
        val connected = wifi as? WifiState.Connected
        val workplace = connected?.workplace
        val smartHelpMode = prefs.getInt("smart_help_mode", 1)
        val lastLog = repository.getLastLog()
        val openLog = lastLog?.takeIf { it.type == WorkLog.TYPE_IN }
        val today = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)

        Log.d("ViRA_WIFI", "Wi-Fi: $wifi | SmartMode: $smartHelpMode")

        if (lastManualResetDay != today) {
            lastManualResetDay = today
            repository.setManualOverride(false)
            repository.setManualOverrideSsid(null)
        }

        // A persisted countdown belongs to the shift that was open when Wi-Fi was lost.
        if (disconnectTimestamp != 0L && (openLog == null || disconnectTimestamp < openLog.timestamp ||
                WifiTracking.isManualOther(openLog.ssid))
        ) terminateLogoutSequence()

        if (wifi == WifiState.ConnectedUnknownSsid) {
            if (!warnedAboutUnknownSsid) {
                warnedAboutUnknownSsid = true
                Log.w("ViRA_WIFI", "Ansluten till Wi-Fi med okänt SSID; väntar med automatisk utcheckning")
            }
            if (countdownVisible) hideCountdown()
            return
        }
        warnedAboutUnknownSsid = false
        repository.setCurrentSsid(connected?.ssid)
        repository.setWifiConnected(workplace != null)

        if (workplace != null) {
            if (disconnectTimestamp != 0L) {
                val previousWorkplace = openLog?.ssid
                if (smartHelpMode == 2 && previousWorkplace != null && previousWorkplace != workplace &&
                    !previousWorkplace.startsWith("Manuell", ignoreCase = true)
                ) {
                    performLogout(disconnectTimestamp)
                    performLogin(workplace)
                }
                terminateLogoutSequence()
                return
            }

            if (repository.isManualOverride() && connected?.ssid == repository.getManualOverrideSsid()) return
            repository.setManualOverride(false)
            repository.setManualOverrideSsid(null)
            if (openLog != null) return

            val now = System.currentTimeMillis()
            if (smartHelpMode == 1 && lastLog != null && lastLog.type.startsWith(WorkLog.TYPE_OUT) &&
                (now - lastLog.timestamp) / 60000 in 20..720
            ) {
                if (lastLog.timestamp != lastAskedGapTimestamp) {
                    lastAskedGapTimestamp = lastLog.timestamp
                    askGapQuestion(workplace, lastLog.timestamp, now)
                }
                return
            }
            performLogin(workplace)
        } else {
            repository.setManualOverride(false)
            repository.setManualOverrideSsid(null)
            if (openLog != null && !WifiTracking.isManualOther(openLog.ssid)) handleWifiLost(smartHelpMode)
        }
    }

    private suspend fun handleWifiLost(smartHelpMode: Int) {
        val now = System.currentTimeMillis()
        if (disconnectTimestamp == 0L) {
            setPendingDisconnect(now)
            Log.i("ViRA_WIFI", "Startade nedräkning för Wi-Fi-utcheckning: $now")
            notifyDataChanged()
        }
        val remaining = WifiTracking.GRACE_PERIOD_MS - (now - disconnectTimestamp)
        if (remaining <= 0L) {
            performLogout(disconnectTimestamp)
            terminateLogoutSequence()
            return
        }
        if (!countdownVisible) {
            countdownVisible = true
            updateNotification("Loggar ut automatiskt om 5 min...")
            if (smartHelpMode == 1) showProactiveGapDialog()
        }
        sendCountdownUpdate(((remaining + 999) / 1000).toInt())
    }

    private fun showProactiveGapDialog() {
        val dialogIntent = proactiveDialogIntent()
        val builder = NotificationCompat.Builder(this, "smarthelpchannel")
            .setContentTitle("Wi-Fi på jobbet kopplades från")
            .setContentText("Tryck för att välja hur du vill checka ut.")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(dialogIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
        addLogoutActions(builder, dialogIntent)
        getSystemService(NotificationManager::class.java).notify(PROACTIVE_NOTIFICATION_ID, builder.build())
    }

    private fun startBackupCheckLoop() {
        serviceScope.launch {
            var lastDbCheckTime = 0L
            while (isActive) {
                var pollInterval = 10_000L
                try {
                    WifiTracking.mutex.withLock {
                        val now = System.currentTimeMillis()
                        val runPeriodicCheck = now - lastDbCheckTime >= 60_000L
                        if (runPeriodicCheck || disconnectTimestamp != 0L) checkCurrentWifi()
                        if (runPeriodicCheck) {
                            lastDbCheckTime = now
                            checkReminders(now)
                        }
                        if (countdownVisible) pollInterval = 1_000L
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("ViRA_WIFI", "Fel vid periodisk Wi-Fi-kontroll", e)
                }
                delay(pollInterval)
            }
        }
    }

    private suspend fun checkReminders(now: Long) {
        val lastLog = repository.getLastLog()
        val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val currentMin = Calendar.getInstance().get(Calendar.MINUTE)
        val currentTimeMins = currentHour * 60 + currentMin
        val currentDay = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)

        // Hämta mönster för IDAG
        val fullPattern = repository.getUserPattern()
        val todayWeekday = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        val pattern = fullPattern.weekdayPatterns[todayWeekday] ?: DailyPattern(null, null, null, null, 0f)

        if (lastLog?.type == WorkLog.TYPE_IN) {
            val durationHrs = (now - lastLog.timestamp) / 3600000.0
            if (durationHrs >= OVERTIME_LIMIT_HOURS && !hasNotifiedOvertime) {
                hasNotifiedOvertime = true
                askOvertimeQuestion(lastLog.ssid, lastLog.timestamp)
            }

            // Smart Lunchpåminnare
            val lunchStart = pattern.avgLunchStartMins ?: (12 * 60)
            val isAtLunchTime = currentTimeMins in (lunchStart - 10)..(lunchStart + 60)
            val hasWorkedLongEnough = durationHrs >= 4.5

            if (isAtLunchTime && hasWorkedLongEnough && lastLunchReminderDay != currentDay) {
                lastLunchReminderDay = currentDay
                sendFriendlyLunchNudge(pattern.avgLunchStartMins != null)
            }

            // Smart Hemgångspåminnare
            if (pattern.avgDepartureMins != null && currentTimeMins > (pattern.avgDepartureMins + 45) && lastLogoutReminderDay != currentDay) {
                lastLogoutReminderDay = currentDay
                sendReminderNotification(
                    getString(R.string.reminder_logout_title),
                    getString(R.string.reminder_logout_msg),
                    5
                )
            }
        } else {
            hasNotifiedOvertime = false

            // Smart Inloggningspåminnare
            // Endast om vi faktiskt brukar jobba denna veckodag
            if (pattern.workProbability > 0.5f && pattern.avgArrivalMins != null &&
                currentTimeMins > (pattern.avgArrivalMins + 20) && currentTimeMins < (pattern.avgArrivalMins + 120)) {
                 if (lastLoginReminderDay != currentDay) {
                     lastLoginReminderDay = currentDay
                     val timeStr = String.format(Locale.getDefault(), "%02d:%02d", pattern.avgArrivalMins / 60, pattern.avgArrivalMins % 60)
                     sendReminderNotification(
                         getString(R.string.reminder_login_title),
                         getString(R.string.reminder_login_msg, timeStr),
                         6
                     )
                 }
            }
        }
    }

    private fun askGapQuestion(workplace: String, outTime: Long, inTime: Long) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra("show_gap_dialog", true)
            putExtra("workplace", workplace)
            putExtra("out_time", outTime)
            putExtra("in_time", inTime)
        }
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val outCal = Calendar.getInstance().apply { timeInMillis = outTime }
        val timeOfDay = outCal.get(Calendar.HOUR_OF_DAY) + (outCal.get(Calendar.MINUTE) / 60.0)
        val isLunchTime = timeOfDay in 10.5..13.5

        val title = if (isLunchTime) "Lunchrast? 🍔" else "Frånvaro detekterad ⏱️"
        val text = if (isLunchTime) "Klicka här för att registrera lunch." else "Du var borta en stund. Klicka för att ange orsak."

        val notif = NotificationCompat.Builder(this, "smarthelpchannel")
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pi).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(2, notif)
    }

    private fun askOvertimeQuestion(workplace: String, inTime: Long) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra("show_overtime_dialog", true)
            putExtra("workplace", workplace)
            putExtra("in_time", inTime)
        }
        val pi = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val logoutIntent = Intent(ACTION_LOGOUT_NOW).setPackage(packageName)
        val logoutPi = PendingIntent.getBroadcast(this, 10, logoutIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notif = NotificationCompat.Builder(this, "smarthelpchannel")
            .setContentTitle("Glömt stämpla ut? ⏰")
            .setContentText("Du har varit inloggad i över 10 timmar.")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "CHECK UT NU", logoutPi)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(3, notif)
    }

    private fun sendFriendlyLunchNudge(isLearned: Boolean) {
        val activityIntent = Intent(this, com.dinatid.arbetslogg.ui.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(this, 2, activityIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val lunchIntent = Intent(ACTION_START_LUNCH).setPackage(packageName)
        val lunchPi = PendingIntent.getBroadcast(this, 11, lunchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val msg = if (isLearned) getString(R.string.reminder_lunch_msg) else getString(R.string.pepp_lunch)

        val notification = NotificationCompat.Builder(this, "smarthelpchannel")
            .setContentTitle("Dags för lunch? 🥪")
            .setContentText(msg)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "STARTA LUNCH", lunchPi)
            .build()

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(4, notification)
    }

    private fun sendReminderNotification(title: String, message: String, id: Int) {
        val activityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(this, id, activityIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val builder = NotificationCompat.Builder(this, "smarthelpchannel")
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)

        if (id == 5) { // Logout reminder
            val logoutIntent = Intent(ACTION_LOGOUT_NOW).setPackage(packageName)
            val logoutPi = PendingIntent.getBroadcast(this, 12, logoutIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, "CHECK UT NU", logoutPi)
        }

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(id, builder.build())
    }

    private suspend fun performLogin(workplaceName: String) {
        if (repository.getLastLog()?.type == WorkLog.TYPE_IN) return
        repository.insertLog(WorkLog(type = WorkLog.TYPE_IN, timestamp = System.currentTimeMillis(), ssid = workplaceName))
        Log.i("ViRA_WIFI", "Automatisk incheckning: $workplaceName")
        updateNotification("Incheckad på $workplaceName (Auto)")
        notifyDataChanged()
    }

    private suspend fun performLogout(effectiveTime: Long, comment: String? = null) {
        val lastLog = repository.getLastLog() ?: return
        if (lastLog.type != WorkLog.TYPE_IN || effectiveTime < lastLog.timestamp) return
        if (comment == null) {
            repository.insertLogoutWithMidnightSplit(lastLog.timestamp, effectiveTime, lastLog.ssid, false)
        } else {
            repository.insertLog(WorkLog(type = WorkLog.TYPE_OUT_AUTO, timestamp = effectiveTime, ssid = lastLog.ssid, comment = comment))
        }
        Log.i("ViRA_WIFI", "Automatisk utcheckning: ${lastLog.ssid}, tid: $effectiveTime")
        updateNotification("Utcheckad (Auto)")
        notifyDataChanged()
    }

    private suspend fun notifyDataChanged() = repository.emitEvent(AppEvent.RefreshData)

    private suspend fun sendCountdownUpdate(secondsLeft: Int) =
        repository.emitEvent(AppEvent.CountdownUpdate(secondsLeft))

    private fun proactiveDialogIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("show_proactive_gap", true)
            putExtra(EXTRA_DISCONNECT_TIME, disconnectTimestamp)
        }
        return PendingIntent.getActivity(this, 22, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun addLogoutActions(builder: NotificationCompat.Builder, dialogIntent: PendingIntent) {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val lunch = hour in 10..14
        val action = if (lunch) ACTION_LOGOUT_LUNCH else ACTION_LOGOUT_DONE
        val label = if (lunch) R.string.proactive_btn_lunch else R.string.proactive_btn_done
        val actionIntent = Intent(action).setPackage(packageName)
            .putExtra(EXTRA_DISCONNECT_TIME, disconnectTimestamp)
        val pendingAction = PendingIntent.getBroadcast(
            this, if (lunch) 20 else 21, actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, getString(label), pendingAction)
        builder.addAction(0, "ANNAT", dialogIntent)
    }

    private fun createNotification(content: String): Notification {
        val builder = NotificationCompat.Builder(this, "wifimonitorchannel")
            .setContentTitle("ViRA").setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)

        if (countdownVisible) addLogoutActions(builder, proactiveDialogIntent())
        return builder.build()
    }

    private fun updateNotification(content: String) {
        if (content == lastShownNotificationText && disconnectTimestamp == 0L) return
        lastShownNotificationText = content
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(1, createNotification(content))
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        // Sänk till IMPORTANCE_MIN för att dölja ikonen från statusfältet om möjligt
        manager.createNotificationChannel(NotificationChannel("wifimonitorchannel", "Wi-Fi", NotificationManager.IMPORTANCE_MIN))
        manager.createNotificationChannel(NotificationChannel("smarthelpchannel", "SmartHelp", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        networkCallback?.let { callback ->
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        }
        unregisterReceiver(actionReceiver)
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_FORCE_CHECK = "FORCE_CHECK"
        const val ACTION_COMPLETE_PENDING_LOGOUT = "COMPLETE_PENDING_LOGOUT"
        const val EXTRA_DISCONNECT_TIME = "disconnect_time"
        const val EXTRA_LOGOUT_COMMENT = "logout_comment"
        private const val PROACTIVE_NOTIFICATION_ID = 7

        @Volatile
        var isRunning = false
            private set

        private const val ACTION_LOGOUT_NOW = "com.dinatid.arbetslogg.ACTION_LOGOUT_NOW"
        private const val ACTION_START_LUNCH = "com.dinatid.arbetslogg.ACTION_START_LUNCH"
        private const val ACTION_LOGOUT_LUNCH = "com.dinatid.arbetslogg.ACTION_LOGOUT_LUNCH"
        private const val ACTION_LOGOUT_DONE = "com.dinatid.arbetslogg.ACTION_LOGOUT_DONE"
    }
}