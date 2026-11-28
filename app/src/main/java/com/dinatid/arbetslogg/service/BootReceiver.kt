package com.dinatid.arbetslogg.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        if (!WifiTracking.hasWorkplaces(context) || !WifiTracking.hasFineLocation(context) ||
            !WifiTracking.isLocationEnabled(context)
        ) return

        // A location foreground service launched from the background needs this on Android 14+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !WifiTracking.hasBackgroundLocation(context)
        ) {
            Log.w("ViRA_WIFI", "Kan inte starta Wi-Fi-vakten efter omstart utan platsbehörigheten Tillåt alltid")
            return
        }

        try {
            ContextCompat.startForegroundService(context, Intent(context, WiFiService::class.java))
        } catch (e: IllegalStateException) {
            Log.w("ViRA_WIFI", "Kunde inte starta Wi-Fi-vakten efter omstart", e)
        } catch (e: SecurityException) {
            Log.w("ViRA_WIFI", "Saknar platsbehörighet vid omstart", e)
        }
    }
}
