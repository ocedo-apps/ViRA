package com.dinatid.arbetslogg.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.sync.Mutex

internal sealed interface WifiState {
    data class Connected(val ssid: String, val workplace: String?) : WifiState
    object ConnectedUnknownSsid : WifiState
    object Disconnected : WifiState
}

internal object WifiTracking {
    const val GRACE_PERIOD_MS = 5 * 60 * 1000L
    private const val PENDING_DISCONNECT = "pendingDisconnectTimestamp"
    val mutex = Mutex()

    private fun prefs(context: Context) =
        context.getSharedPreferences("arbetslogg_prefs", Context.MODE_PRIVATE)

    fun pendingDisconnect(context: Context): Long = prefs(context).getLong(PENDING_DISCONNECT, 0)

    fun savePendingDisconnect(context: Context, timestamp: Long) {
        val editor = prefs(context).edit()
        if (timestamp == 0L) editor.remove(PENDING_DISCONNECT) else editor.putLong(PENDING_DISCONNECT, timestamp)
        editor.apply()
    }

    private fun workplaces(context: Context): Map<String, String> = buildMap {
        val structure = prefs(context).getString("workplaces_structure", "").orEmpty()
        for (block in structure.split('|')) {
            val parts = block.split(':')
            if (parts.size != 2 || parts[0].isBlank()) continue
            for (ssid in parts[1].split(',')) {
                ssid.trim().takeIf { it.isNotEmpty() }?.let { putIfAbsent(it, parts[0]) }
            }
        }
    }

    fun hasWorkplaces(context: Context): Boolean = workplaces(context).isNotEmpty()

    fun hasFineLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocation(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(context: Context): Boolean =
        LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java))

    fun isManualOther(ssid: String): Boolean = ssid.contains("Övrigt", ignoreCase = true)

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun readWifiState(
        context: Context,
        callbackCapabilities: Map<Network, NetworkCapabilities> = emptyMap()
    ): WifiState {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val networks = connectivity.allNetworks.toSet() + callbackCapabilities.keys
        val wifiCapabilities = networks.mapNotNull { network ->
            (callbackCapabilities[network] ?: connectivity.getNetworkCapabilities(network))
                ?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) }
        }
        val fallback = wifi.connectionInfo
        val fallbackConnected = fallback?.supplicantState == SupplicantState.COMPLETED
        if (wifiCapabilities.isEmpty() && !fallbackConnected) return WifiState.Disconnected

        val ssids = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                wifiCapabilities.mapNotNullTo(this) { readSsid(it.transportInfo as? WifiInfo) }
            }
            if (fallbackConnected) readSsid(fallback)?.let(::add)
        }
        val workplaces = workplaces(context)
        val knownNetworks = ssids.map { ssid ->
            WifiState.Connected(ssid, workplaces.entries.firstOrNull { it.key.equals(ssid, ignoreCase = true) }?.value)
        }
        return knownNetworks.firstOrNull { it.workplace != null }
            ?: knownNetworks.firstOrNull()
            ?: WifiState.ConnectedUnknownSsid
    }

    private fun readSsid(info: WifiInfo?): String? =
        info?.ssid?.removeSurrounding("\"")?.trim()
            ?.takeUnless { it.isEmpty() || it.equals("<unknown ssid>", ignoreCase = true) }
}
