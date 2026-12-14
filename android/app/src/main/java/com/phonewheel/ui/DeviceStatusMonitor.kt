package com.phonewheel.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Monitor compartilhado de bateria e Wi-Fi local das telas de controle.
 *
 * - Bateria: recebe o sticky `ACTION_BATTERY_CHANGED` (sem permissão extra)
 *   e informa o percentual em 0..100.
 * - Wi-Fi: registra um callback para redes `TRANSPORT_WIFI` (sem exigir
 *   `NET_CAPABILITY_INTERNET`, já que a conexão é na rede local) e informa
 *   se há Wi-Fi ativo e o nível de sinal em 0..4 barras.
 *
 * O consumidor deve chamar [start] em `onStart` e [stop] em `onStop`.
 * Todos os callbacks são entregues na thread principal.
 */
class DeviceStatusMonitor(
    private val activity: Activity,
    private val onBatteryChanged: (percent: Int) -> Unit,
    private val onWifiChanged: (active: Boolean, level: Int) -> Unit
) {

    private val connectivityManager: ConnectivityManager? =
        activity.getSystemService(ConnectivityManager::class.java)

    /** Redes Wi-Fi locais ativas. Acessado apenas na thread principal. */
    private val wifiCapabilities = mutableMapOf<Network, NetworkCapabilities>()

    private var running = false

    private val wifiRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            activity.runOnUiThread {
                wifiCapabilities[network] = capabilities
                deliverWifi()
            }
        }

        override fun onLost(network: Network) {
            activity.runOnUiThread {
                wifiCapabilities.remove(network)
                deliverWifi()
            }
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            deliverBattery(intent)
        }
    }

    fun start() {
        if (running) return
        running = true

        ContextCompat.registerReceiver(
            activity,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )?.let(::deliverBattery)

        runCatching {
            connectivityManager?.registerNetworkCallback(wifiRequest, wifiCallback)
        }
    }

    fun stop() {
        if (!running) return
        running = false

        runCatching { activity.unregisterReceiver(batteryReceiver) }
        runCatching { connectivityManager?.unregisterNetworkCallback(wifiCallback) }

        wifiCapabilities.clear()
        deliverWifi()
    }

    private fun deliverBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        onBatteryChanged((level * 100 / scale).coerceIn(0, 100))
    }

    private fun deliverWifi() {
        val capabilities = wifiCapabilities.values.firstOrNull()
        val level = capabilities?.let { signalLevelFor(wifiRssi(it)) } ?: 0
        onWifiChanged(capabilities != null, level)
    }

    /**
     * RSSI em dBm, ou null se indisponível.
     * Android 10+ (API 29): `NetworkCapabilities.signalStrength`.
     * Fallback: `WifiManager.connectionInfo` (deprecada em 31+), com proteção.
     */
    private fun wifiRssi(capabilities: NetworkCapabilities): Int? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val dbm = capabilities.signalStrength
            if (dbm != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) return dbm
        }
        return legacyWifiRssi()
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiRssi(): Int? = try {
        activity.getSystemService(WifiManager::class.java)
            ?.connectionInfo?.rssi?.takeIf { it > WIFI_RSSI_INVALID }
    } catch (e: SecurityException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** Converte dBm em 0..4 barras. Sem leitura, zero barras. */
    private fun signalLevelFor(rssiDbm: Int?): Int {
        if (rssiDbm == null) return 0
        return when {
            rssiDbm >= -55 -> 4
            rssiDbm >= -67 -> 3
            rssiDbm >= -75 -> 2
            else -> 1
        }
    }

    private companion object {
        /** RSSI inválido devolvido pelo WifiInfo quando não há leitura. */
        const val WIFI_RSSI_INVALID = -127
    }
}
