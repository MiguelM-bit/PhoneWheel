package com.phonewheel.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.phonewheel.R
import com.phonewheel.connection.ConnectionHolder
import com.phonewheel.databinding.ActivityConnectionBinding
import com.phonewheel.model.SteeringPacket
import com.phonewheel.network.ConnectionState
import com.phonewheel.network.DiscoveredServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Tela de conexão do PhoneWheel.
 *
 * Responsabilidades:
 * - Informar IP e porta do servidor (conexão manual) ou usar a descoberta automática;
 * - Listar os servidores encontrados na própria tela (cartões) e conectar ao tocar;
 * - Conectar/desconectar via [ConnectionHolder.connectionManager];
 * - Refletir o estado real da conexão (Desconectado, Conectando, Conectado, Conexão perdida);
 * - Exibir bateria (ACTION_BATTERY_CHANGED) e estado do Wi-Fi local (ConnectivityManager);
 * - Manter a conexão viva (keep-alive de steering) enquanto conectado;
 * - Navegar para a [ControllerActivity] quando conectado, reutilizando a mesma conexão.
 */
class ConnectionActivity : AppCompatActivity() {

    companion object {
        private const val SEND_INTERVAL_MS = 50L

        /**
         * Faixa de ângulo do pacote "steering" no protocolo (±450°).
         *
         * O servidor normaliza o ângulo por essa faixa e devolve um valor em
         * [-1.0, +1.0]. O ângulo enviado aqui é apenas a representação "em fios"
         * do valor atual do eixo esquerdo X — ver [startSendingSteeringUpdates].
         */
        private const val STEERING_WIRE_RANGE_DEG = 450f

        /** Largura máxima (dp) do preenchimento do ícone de bateria. */
        private const val BATTERY_FILL_MAX_DP = 13f

        /** RSSI inválido devolvido pelo WifiInfo quando não há leitura. */
        private const val WIFI_RSSI_INVALID = -127

        private val SIGNAL_BAR_IDS = intArrayOf(
            R.id.signalBar1,
            R.id.signalBar2,
            R.id.signalBar3,
            R.id.signalBar4
        )
    }

    private lateinit var binding: ActivityConnectionBinding
    private lateinit var connectionManager: com.phonewheel.connection.ConnectionManager
    private lateinit var serverDiscovery: com.phonewheel.network.ServerDiscovery
    private lateinit var connectivityManager: ConnectivityManager

    private var sendingJob: Job? = null

    /** Último estado conhecido; decide se os cartões de servidor podem iniciar conexão. */
    private var lastConnectionState = ConnectionState.DISCONNECTED

    /** Redes Wi-Fi locais ativas. Acessado apenas na thread principal. */
    private val wifiCapabilities = mutableMapOf<Network, NetworkCapabilities>()
    private var wifiCallbackRegistered = false

    /** Nível de sinal do Wi-Fi local (0 a 4). Zero quando o Wi-Fi não está ativo. */
    private var wifiSignalLevel = 0

    /**
     * Pede somente redes Wi-Fi. INTERNET é removido porque a conexão é na rede local:
     * um Wi-Fi sem acesso à internet também deve contar como ativo.
     */
    private val wifiRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            runOnUiThread {
                wifiCapabilities[network] = capabilities
                renderNetworkState()
            }
        }

        override fun onLost(network: Network) {
            runOnUiThread {
                wifiCapabilities.remove(network)
                renderNetworkState()
            }
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            renderBattery(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Tela cheia (como na tela de controle): barras escondidas, swipe para reaparecer,
        // conteúdo sob as barras e padding pelo recorte da tela.
        ControllerWindowHelper.applyImmersiveMode(window)
        ControllerWindowHelper.applyCutoutPadding(binding.root)

        connectivityManager = getSystemService(ConnectivityManager::class.java)

        setupNetwork()

        // Após recriação do processo com conexão ativa, retoma o envio de steering.
        // (Rotação não recria a tela: ver configChanges no manifesto.)
        if (connectionManager.isConnected()) {
            startSendingSteeringUpdates()
        }
    }

    override fun onStart() {
        super.onStart()
        // Sticky: já entrega o nível atual; depois atualiza enquanto a tela estiver visível.
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )?.let { renderBattery(it) }
        registerWifiCallback()
    }

    override fun onStop() {
        unregisterWifiCallback()
        runCatching { unregisterReceiver(batteryReceiver) }
        super.onStop()
    }

    private fun setupNetwork() {
        connectionManager = ConnectionHolder.connectionManager
        serverDiscovery = ConnectionHolder.serverDiscovery

        binding.buttonConnect.setOnClickListener { onConnectClicked() }
        binding.buttonDisconnect.setOnClickListener { onDisconnectClicked() }
        binding.buttonDiscover.setOnClickListener { onDiscoverClicked() }
        binding.buttonPreview.setOnClickListener {
            startActivity(Intent(this, PreviewControllerActivity::class.java))
        }

        lifecycleScope.launch {
            connectionManager.connectionState.collect { state ->
                updateConnectionUi(state)
            }
        }
    }

    // ===================== Descoberta de servidores =====================

    private fun onDiscoverClicked() {
        binding.buttonDiscover.isEnabled = false
        binding.textViewDiscoverStatus.visibility = View.VISIBLE
        binding.textViewDiscoverEmpty.visibility = View.GONE
        binding.serverListContainer.removeAllViews()

        lifecycleScope.launch {
            try {
                // A descoberta já deduplica por "ip:porta"; o distinct aqui é uma garantia extra da UI.
                val servers = serverDiscovery.discover()
                    .distinctBy { "${it.ip}:${it.port}" }

                showDiscoveredServers(servers)
            } finally {
                binding.textViewDiscoverStatus.visibility = View.GONE
                binding.buttonDiscover.isEnabled = true
            }
        }
    }

    /** Preenche a lista com um cartão por servidor realmente encontrado. */
    private fun showDiscoveredServers(servers: List<DiscoveredServer>) {
        binding.serverListContainer.removeAllViews()
        binding.textViewDiscoverEmpty.visibility = if (servers.isEmpty()) View.VISIBLE else View.GONE
        servers.forEach { server ->
            binding.serverListContainer.addView(createServerCard(server))
        }
    }

    private fun createServerCard(server: DiscoveredServer): View {
        val card = layoutInflater.inflate(R.layout.item_server_card, binding.serverListContainer, false)

        // O protocolo não envia nome do computador: o título é o próprio endereço.
        card.findViewById<TextView>(R.id.textServerName).text =
            getString(R.string.server_address_format, server.ip, server.port)

        // Bolinha de disponibilidade: o servidor respondeu à busca agora.
        card.findViewById<View>(R.id.viewServerAvailability).background.mutate()
            .setTint(ContextCompat.getColor(this, R.color.state_success))

        applySignalBars(card, wifiSignalLevel)
        applyCardEnabled(card, canConnect())

        card.setOnClickListener { onServerCardClicked(server) }
        return card
    }

    private fun onServerCardClicked(server: DiscoveredServer) {
        binding.editTextIp.setText(server.ip)
        binding.editTextPort.setText(server.port.toString())
        onConnectClicked()
    }

    private fun applyCardEnabled(card: View, enabled: Boolean) {
        card.isEnabled = enabled
        card.alpha = if (enabled) 1f else 0.5f
    }

    /** Cartões só podem iniciar conexão quando não há uma conexão em andamento ou ativa. */
    private fun canConnect(): Boolean =
        lastConnectionState == ConnectionState.DISCONNECTED ||
            lastConnectionState == ConnectionState.CONNECTION_LOST

    // ===================== Conexão =====================

    private fun onConnectClicked() {
        val ip = binding.editTextIp.text.toString().trim()
        val port = binding.editTextPort.text.toString().trim().toIntOrNull()

        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, R.string.toast_invalid_address, Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            val connected = connectionManager.connect(ip, port)
            if (connected) {
                Toast.makeText(this@ConnectionActivity, R.string.toast_connected, Toast.LENGTH_SHORT).show()
                startSendingSteeringUpdates()
                startActivity(Intent(this@ConnectionActivity, ControllerActivity::class.java))
            } else {
                Toast.makeText(
                    this@ConnectionActivity,
                    getString(R.string.toast_connect_failed, connectionManager.lastError),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun onDisconnectClicked() {
        stopSendingSteeringUpdates()
        // Escopo independente: garante que os releases e o disconnect() sejam
        // concluídos mesmo se a activity for finalizada logo em seguida.
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            ConnectionHolder.buttonSender.releaseAll()
            connectionManager.disconnect()
        }
    }

    /**
     * Keep-alive de steering: envia um pacote "steering" a cada 50 ms enquanto
     * conectado, para que o watchdog do servidor (500 ms) não derrube a sessão.
     *
     * O ângulo carrega o valor atual do eixo esquerdo X (espelho do AxisSender),
     * e não um ângulo de giroscópio próprio. Motivo: o servidor encaminha
     * "steering" e "left_x" para o MESMO eixo no backend Xbox 360 (LeftThumbX);
     * um ângulo congelado (giroscópio pausado quando a tela vai para segundo
     * plano) sobrescreveria o valor do volante/analog 20× por segundo e anularia
     * a direção. Com o espelho, os dois caminhos carregam o mesmo número.
     *
     * No vJoy, "steering" vai para o eixo Z (mapeado como volante nos jogos) e
     * "left_x" para o X; o espelho também faz o Z acompanhar o volante corretamente.
     */
    private fun startSendingSteeringUpdates() {
        stopSendingSteeringUpdates()
        sendingJob = lifecycleScope.launch {
            while (isActive && connectionManager.isConnected()) {
                val packet = SteeringPacket(
                    angle = ConnectionHolder.axisSender.lastLeftXValue * STEERING_WIRE_RANGE_DEG,
                    gyro = 0f
                )
                connectionManager.sendSteeringPacket(packet)
                delay(SEND_INTERVAL_MS)
            }
        }
    }

    private fun stopSendingSteeringUpdates() {
        sendingJob?.cancel()
        sendingJob = null
    }

    private suspend fun updateConnectionUi(state: ConnectionState) {
        lastConnectionState = state

        val (statusText, dotColorRes) = when (state) {
            ConnectionState.CONNECTED ->
                getString(R.string.status_connected) to R.color.state_success
            ConnectionState.CONNECTING ->
                getString(R.string.status_connecting) to R.color.state_warning
            ConnectionState.CONNECTION_LOST ->
                getString(R.string.status_lost) to R.color.state_error
            ConnectionState.DISCONNECTED ->
                getString(R.string.status_disconnected) to R.color.state_error
        }

        binding.textViewConnectionStatus.text = statusText
        binding.statusDot.background.mutate().setTint(ContextCompat.getColor(this, dotColorRes))

        val canConnectNow = canConnect()
        binding.serverListContainer.children.forEach { applyCardEnabled(it, canConnectNow) }

        when (state) {
            ConnectionState.CONNECTED -> {
                binding.buttonConnect.isEnabled = false
                binding.buttonDisconnect.isEnabled = true
                binding.editTextIp.isEnabled = false
                binding.editTextPort.isEnabled = false
            }
            ConnectionState.CONNECTING -> {
                binding.buttonConnect.isEnabled = false
                binding.buttonDisconnect.isEnabled = false
                binding.editTextIp.isEnabled = false
                binding.editTextPort.isEnabled = false
            }
            ConnectionState.DISCONNECTED -> {
                binding.buttonConnect.isEnabled = true
                binding.buttonDisconnect.isEnabled = false
                binding.editTextIp.isEnabled = true
                binding.editTextPort.isEnabled = true
                stopSendingSteeringUpdates()
                ConnectionHolder.buttonSender.releaseAll()
            }
            ConnectionState.CONNECTION_LOST -> {
                binding.buttonConnect.isEnabled = true
                binding.buttonDisconnect.isEnabled = false
                binding.editTextIp.isEnabled = true
                binding.editTextPort.isEnabled = true
                stopSendingSteeringUpdates()
                ConnectionHolder.buttonSender.releaseAll()
            }
        }
    }

    // ===================== Bateria =====================

    /** Lê nível e escala do Intent ACTION_BATTERY_CHANGED (sem permissão especial). */
    private fun renderBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)

        if (level < 0 || scale <= 0) {
            binding.textBatteryPercent.text = getString(R.string.battery_unknown)
            setBatteryFill(0, R.color.text_muted)
            return
        }

        val percent = (level * 100 / scale).coerceIn(0, 100)
        val colorRes = when {
            percent >= 50 -> R.color.state_success
            percent >= 20 -> R.color.state_warning
            else -> R.color.state_error
        }

        binding.textBatteryPercent.text = getString(R.string.battery_percent_format, percent)
        setBatteryFill(percent, colorRes)
    }

    /** Preenchimento proporcional dentro do ícone de bateria. */
    private fun setBatteryFill(percent: Int, colorRes: Int) {
        val maxPx = BATTERY_FILL_MAX_DP * resources.displayMetrics.density
        binding.batteryFill.updateLayoutParams<FrameLayout.LayoutParams> {
            width = (maxPx * percent / 100f).roundToInt()
        }
        binding.batteryFill.setBackgroundColor(ContextCompat.getColor(this, colorRes))
    }

    // ===================== Wi-Fi (rede local) =====================

    private fun registerWifiCallback() {
        if (wifiCallbackRegistered) return
        connectivityManager.registerNetworkCallback(wifiRequest, wifiCallback)
        wifiCallbackRegistered = true
    }

    private fun unregisterWifiCallback() {
        if (wifiCallbackRegistered) {
            runCatching { connectivityManager.unregisterNetworkCallback(wifiCallback) }
            wifiCallbackRegistered = false
        }
        wifiCapabilities.clear()
        renderNetworkState()
    }

    /** Atualiza texto, cor do ícone e barras de sinal a partir do Wi-Fi ativo (se houver). */
    private fun renderNetworkState() {
        val capabilities = wifiCapabilities.values.firstOrNull()
        val active = capabilities != null
        wifiSignalLevel = capabilities?.let { signalLevelFor(wifiRssi(it)) } ?: 0

        binding.textViewNetworkStatus.setText(
            if (active) R.string.wifi_active else R.string.wifi_inactive
        )
        val iconColorRes = if (active) R.color.accent_cyan else R.color.text_muted
        binding.imageWifi.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, iconColorRes))

        binding.serverListContainer.children.forEach { applySignalBars(it, wifiSignalLevel) }
    }

    /** Acende as barras até [level]; o restante fica apagado. */
    private fun applySignalBars(card: View, level: Int) {
        val lit = ContextCompat.getColor(this, R.color.accent_cyan)
        val unlit = ContextCompat.getColor(this, R.color.stroke_metal)
        SIGNAL_BAR_IDS.forEachIndexed { index, id ->
            card.findViewById<View>(id)?.setBackgroundColor(if (index < level) lit else unlit)
        }
    }

    /**
     * RSSI do Wi-Fi em dBm, ou null se indisponível.
     * Android 10+ (API 29): NetworkCapabilities.signalStrength (sem API deprecada).
     * Fallback: WifiManager.connectionInfo (deprecada em 31+), com try/catch.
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
        val wifi = getSystemService(WifiManager::class.java)
        wifi?.connectionInfo?.rssi?.takeIf { it > WIFI_RSSI_INVALID }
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

    override fun onDestroy() {
        super.onDestroy()
        stopSendingSteeringUpdates()
        if (isFinishing) {
            connectionManager.disconnect()
        }
    }
}
