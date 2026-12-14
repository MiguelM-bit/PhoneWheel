package com.phonewheel.ui

import android.app.AlertDialog
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.phonewheel.R
import com.phonewheel.connection.ConnectionHolder
import com.phonewheel.databinding.ActivityControllerBinding
import com.phonewheel.input.GamepadController
import com.phonewheel.model.StickId
import com.phonewheel.network.ConnectionState
import com.phonewheel.sensor.GyroscopeManager
import com.phonewheel.sensor.SensorNotAvailableException
import com.phonewheel.settings.SettingsManager
import com.phonewheel.steering.SteeringPipeline
import com.phonewheel.ui.controls.SettingsOverlayView
import com.phonewheel.ui.controls.VirtualAnalogStick
import com.phonewheel.ui.controls.VirtualButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Controller Screen: gamepad virtual completo.
 *
 * Reutiliza a conexão estabelecida na [ConnectionActivity] (via [ConnectionHolder]),
 * sem criar uma segunda conexão. Os controles virtuais enviam os comandos
 * pelos senders existentes.
 *
 * Responsabilidades:
 * - Reutilizar a conexão existente (sem criar uma segunda conexão);
 * - Refletir o estado real da conexão;
 * - Retornar para a [ConnectionActivity] quando a conexão for perdida/desconectada;
 * - Liberar botões/analógicos antes de sair da tela;
 * - Permitir desconectar explicitamente;
 * - Gerenciar configurações via [SettingsManager].
 */
class ControllerActivity : AppCompatActivity(), SettingsOverlayView.Callback {

    private companion object {
        /**
         * Rotação visual máxima do volante (graus de desenho) para o curso
         * completo do eixo. É escala de animação, não o ângulo do protocolo.
         */
        const val VISUAL_WHEEL_MAX_ROTATION_DEG = 450f

        /** Faixa do SteeringPipeline usada se o pipeline ainda não existir. */
        const val DEFAULT_STEERING_RANGE_DEG = 60f

        /** Largura máxima (dp) do preenchimento do ícone de bateria. */
        const val BATTERY_FILL_MAX_DP = 13f
    }

    private lateinit var binding: ActivityControllerBinding
    private lateinit var settings: SettingsManager

    private val buttonSender get() = ConnectionHolder.buttonSender
    private val axisSender get() = ConnectionHolder.axisSender

    private var controlsReleased = false

    // Modo Volante
    private var wheelModeEnabled = false
    private var wheelInverted = false
    private var gyroscopeManager: GyroscopeManager? = null
    private var steeringPipeline: SteeringPipeline? = null

    // Rastreamento de layout
    private var isWheelLayoutActive = false

    // Settings overlay
    private var settingsOverlay: SettingsOverlayView? = null

    // --- Modo Volante: views e estado do cabeçalho/leituras ---
    private var wheelBackButton: View? = null
    private var wheelWifiIcon: ImageView? = null
    private var wheelBatteryFill: View? = null
    private var wheelAngleText: TextView? = null
    private var wheelGiroText: TextView? = null
    private var wheelSensitivityText: TextView? = null

    private var lastAngleShown = Int.MIN_VALUE
    private var lastGiroShown = Int.MIN_VALUE
    private var lastWheelValueShown = Int.MIN_VALUE

    private var deviceStatusMonitor: DeviceStatusMonitor? = null

    private val gamepadController by lazy {
        GamepadController(
            this,
            { binding },
            ConnectionHolder.buttonSender,
            ConnectionHolder.axisSender
        )
    }

    /**
     * Aplica a política de janela do modo controle: landscape travado,
     * tela cheia de jogo, recorte e exclusão de gestos nas bordas.
     * Não esconde as barras enquanto o menu de configurações está aberto.
     */
    private fun applyControllerWindow() {
        ControllerWindowHelper.lockCurrentLandscape(this)
        if (settingsOverlay == null) {
            ControllerWindowHelper.applyImmersiveMode(window)
        }
        ControllerWindowHelper.applyCutoutPadding(binding.root)
        ControllerWindowHelper.applySystemGestureExclusion(binding.root)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityControllerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyControllerWindow()

        settings = SettingsManager(this)

        deviceStatusMonitor = DeviceStatusMonitor(
            this,
            onBatteryChanged = { percent -> renderWheelBattery(percent) },
            onWifiChanged = { active, _ -> renderWheelWifi(active) }
        )

        val connectionManager = ConnectionHolder.connectionManager

        if (!connectionManager.isConnected()) {
            finish()
            return
        }

        // Aplica configurações salvas
        applySavedSettings()

        setupControls()
        applyGamepadButtonShapes()
        setupWheelMode()
        setupGearButton()
        gamepadController.start()

        lifecycleScope.launch {
            connectionManager.connectionState.collect { state ->
                updateConnectionUi(state)
                if (state == ConnectionState.DISCONNECTED || state == ConnectionState.CONNECTION_LOST) {
                    releaseAllControls()
                    finish()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Configurações salvas
    // -------------------------------------------------------------------------

    private fun applySavedSettings() {
        // Inversão do volante (a partir das configurações)
        wheelInverted = settings.invertWheel

        // Inversão dos analógicos
        binding.leftStick.invertX = settings.invertLeftX
        binding.leftStick.invertY = settings.invertLeftY
        binding.rightStick.invertX = settings.invertRightX
        binding.rightStick.invertY = settings.invertRightY

        // Sensibilidade do volante
        applyWheelSensitivity()
    }

    private fun applyWheelSensitivity() {
        val sensitivityValue = settings.getWheelSensitivityValue()
        steeringPipeline?.setSensitivity(sensitivityValue)
        updateSensitivityLabel()
    }

    // -------------------------------------------------------------------------
    // Controles
    // -------------------------------------------------------------------------

    private fun setupControls() {
        binding.dpad.sender = buttonSender

        binding.leftStick.stickId = StickId.LEFT
        binding.leftStick.axisSender = axisSender
        binding.rightStick.stickId = StickId.RIGHT
        binding.rightStick.axisSender = axisSender

        val playStation = settings.playStationLabels
        configureButton(binding.buttonA, 0, ControllerButton.A.label(this, playStation))
        configureButton(binding.buttonB, 1, ControllerButton.B.label(this, playStation))
        configureButton(binding.buttonX, 2, ControllerButton.X.label(this, playStation))
        configureButton(binding.buttonY, 3, ControllerButton.Y.label(this, playStation))
        configureButton(binding.buttonLB, 4, ControllerButton.LB.label(this, playStation))
        configureButton(binding.buttonRB, 5, ControllerButton.RB.label(this, playStation))
        configureButton(binding.buttonLS, 6, getString(R.string.button_ls))
        configureButton(binding.buttonRS, 7, getString(R.string.button_rs))
        configureButton(binding.buttonBack, 8, getString(R.string.button_back))
        configureButton(binding.buttonStart, 9, getString(R.string.button_start))
        configureButton(binding.buttonLT, 14, ControllerButton.LT.label(this, playStation))
        configureButton(binding.buttonRT, 15, ControllerButton.RT.label(this, playStation))
    }

    private fun configureButton(button: VirtualButton, id: Int, label: String) {
        button.buttonId = id
        button.label = label
        button.sender = buttonSender
    }

    /**
     * Formatos visuais do layout gamepad: L2/R2 são cápsulas com glow cyan/violet
     * (digitais: só pressionado/solto), L1/R1 cápsulas metálicas e Back/Start
     * retângulos arredondados. Não altera IDs, eventos nem senders.
     * Aplicado somente ao layout gamepad (não ao layout volante).
     */
    private fun applyGamepadButtonShapes() {
        binding.buttonLT.shape = VirtualButton.Shape.CAPSULE
        binding.buttonLT.side = VirtualButton.Side.LEFT
        binding.buttonRT.shape = VirtualButton.Shape.CAPSULE
        binding.buttonRT.side = VirtualButton.Side.RIGHT
        binding.buttonLB.shape = VirtualButton.Shape.CAPSULE
        binding.buttonRB.shape = VirtualButton.Shape.CAPSULE
        binding.buttonBack.shape = VirtualButton.Shape.ROUNDED_RECT
        binding.buttonStart.shape = VirtualButton.Shape.ROUNDED_RECT
        binding.buttonLS.shape = VirtualButton.Shape.CAPSULE
        binding.buttonRS.shape = VirtualButton.Shape.CAPSULE
    }

    // -------------------------------------------------------------------------
    // Botão de desconexão (com confirmação opcional)
    // -------------------------------------------------------------------------

    override fun onDisconnectRequested() {
        if (settings.confirmDisconnect) {
            showDisconnectConfirmation()
        } else {
            disconnectAndFinish()
        }
    }

    private fun showDisconnectConfirmation() {
        AlertDialog.Builder(this, R.style.Theme_PhoneWheel_Dialog)
            .setTitle("Desconectar")
            .setMessage("Deseja realmente desconectar?")
            .setPositiveButton("Desconectar") { _, _ ->
                disconnectAndFinish()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun disconnectAndFinish() {
        releaseAllControls()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            ConnectionHolder.connectionManager.disconnect()
        }
        finish()
    }

    // -------------------------------------------------------------------------
    // Botão de engrenagem (Configurações)
    // -------------------------------------------------------------------------

    private fun setupGearButton() {
        binding.buttonSettings.setOnClickListener {
            showSettingsOverlay()
        }
    }

    private fun showSettingsOverlay() {
        if (settingsOverlay != null) return

        pauseControllerInputs()

        val overlay = SettingsOverlayView(this).apply {
            callback = this@ControllerActivity
            // Sincroniza estado atual
            invertWheel = this@ControllerActivity.wheelInverted
            invertLeftX = binding.leftStick.invertX
            invertLeftY = binding.leftStick.invertY
            invertRightX = binding.rightStick.invertX
            invertRightY = binding.rightStick.invertY
            sensitivityValue = settings.getWheelSensitivityValue()
            confirmDisconnect = settings.confirmDisconnect
            playStationLabels = settings.playStationLabels
        }

        val root = binding.root as? FrameLayout ?: return
        root.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        settingsOverlay = overlay
    }

    private fun hideSettingsOverlay() {
        settingsOverlay?.let { overlay ->
            val root = binding.root as? FrameLayout ?: return
            root.removeView(overlay)
            overlay.callback = null
        }
        settingsOverlay = null
    }

    // -------------------------------------------------------------------------
    // SettingsOverlayView.Callback
    // -------------------------------------------------------------------------

    override fun onSettingsClose() {
        hideSettingsOverlay()
        controlsReleased = false
        applyControllerWindow()
        resumeWheelSensorIfNeeded()
        gamepadController.resumeCapture()
    }

    override fun onRecenterWheel() {
        recenterWheel()
    }

    override fun onToggleInvertWheel(enabled: Boolean) {
        wheelInverted = enabled
        settings.invertWheel = enabled
        updateWheelUi(steeringPipeline?.getNormalizedValue() ?: 0f)
    }

    override fun onToggleInvertLeftX(enabled: Boolean) {
        binding.leftStick.invertX = enabled
        settings.invertLeftX = enabled
    }

    override fun onToggleInvertLeftY(enabled: Boolean) {
        binding.leftStick.invertY = enabled
        settings.invertLeftY = enabled
    }

    override fun onToggleInvertRightX(enabled: Boolean) {
        binding.rightStick.invertX = enabled
        settings.invertRightX = enabled
    }

    override fun onToggleInvertRightY(enabled: Boolean) {
        binding.rightStick.invertY = enabled
        settings.invertRightY = enabled
    }

    override fun onSensitivityChanged(value: Float) {
        settings.wheelSensitivity = value
        applyWheelSensitivity()
    }

    override fun onToggleConfirmDisconnect(enabled: Boolean) {
        settings.confirmDisconnect = enabled
    }

    override fun onTogglePlayStationLabels(enabled: Boolean) {
        settings.playStationLabels = enabled
        setupControls()
    }

    // -------------------------------------------------------------------------
    // Modo Volante
    // -------------------------------------------------------------------------

    private fun setupWheelMode() {
        binding.switchWheelMode.setOnCheckedChangeListener { _, isChecked ->
            setWheelModeEnabled(isChecked)
        }
        binding.buttonRecenter.setOnClickListener {
            recenterWheel()
        }
        setWheelModeEnabled(false)
    }

    /**
     * Alterna entre o layout gamepad e o layout volante.
     *
     * Quando [enabled] = true e ainda estamos no layout gamepad:
     *   - Troca para o layout volante (activity_controller_wheel)
     *   - Re-configura todos os controles no novo layout
     *   - Inicia o giroscópio
     *
     * Quando [enabled] = false e estamos no layout volante:
     *   - Volta para o layout gamepad (activity_controller)
     *   - Re-configura todos os controles no layout original
     *   - Para o giroscópio
     */
    private fun setWheelModeEnabled(enabled: Boolean) {
        wheelModeEnabled = enabled

        if (enabled && !isWheelLayoutActive) {
            // Troca para layout volante
            switchToWheelLayout()
            startWheelMode()

        } else if (!enabled && isWheelLayoutActive) {
            // Volta para layout gamepad
            switchToGamepadLayout()
            stopWheelMode()

        } else {
            // Mesmo layout, apenas atualiza o estado visual
            binding.leftStick.wheelMode = enabled
            binding.steeringPanel.visibility = if (enabled) View.VISIBLE else View.GONE
            binding.textWheelModeState.text = getString(
                if (enabled) R.string.wheel_mode_on else R.string.wheel_mode_off
            )
        }
    }

    /**
     * Troca o content view para o layout volante e re-configura os controles.
     * Utiliza [ActivityControllerBinding.bind] para reutilizar a mesma classe de binding,
     * desde que o layout volante tenha todos os mesmos IDs de view.
     */
    private fun switchToWheelLayout() {
        // Esconde o overlay de configurações se estiver visível
        hideSettingsOverlay()

        // Infla o layout volante e vincula ao binding existente
        val wheelRoot = layoutInflater.inflate(R.layout.activity_controller_wheel, null)
        binding = ActivityControllerBinding.bind(wheelRoot)
        setContentView(binding.root)
        isWheelLayoutActive = true
        controlsReleased = false
        applyControllerWindow()
        bindWheelHeader()

        // Re-configura tudo para o novo layout
        applySavedSettings()
        setupWheelControls()
        setupGearButton()
        setupRecenterButton()
        setupWheelModeSwitch()
        updateConnectionUi(ConnectionHolder.connectionManager.getConnectionState())
        gamepadController.refresh()
    }

    /**
     * Troca o content view para o layout gamepad e re-configura os controles.
     */
    private fun switchToGamepadLayout() {
        // Esconde o overlay de configurações se estiver visível
        hideSettingsOverlay()

        // Infla o layout gamepad
        binding = ActivityControllerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        isWheelLayoutActive = false
        controlsReleased = false
        applyControllerWindow()
        clearWheelHeader()

        // Re-configura tudo para o layout original
        applySavedSettings()
        setupControls()
        applyGamepadButtonShapes()
        setupGearButton()
        setupWheelModeSwitch()
        updateConnectionUi(ConnectionHolder.connectionManager.getConnectionState())
        gamepadController.refresh()
    }

    /**
     * Configura os controles específicos do layout volante.
     * Chama [setupControls] para configurar todos os controles comuns
     * e então ativa o modo volante no leftStick.
     */
    private fun setupWheelControls() {
        setupControls()
        binding.leftStick.wheelMode = true
        applyWheelButtonShapes()
    }

    /**
     * Formatos visuais do layout volante: L1/R1 e L2/R2 são cápsulas com
     * iluminação ciano (esquerda) e violeta (direita). L2/R2 continuam
     * digitais: apenas pressionado/solto.
     */
    private fun applyWheelButtonShapes() {
        binding.buttonLB.shape = VirtualButton.Shape.CAPSULE
        binding.buttonLB.side = VirtualButton.Side.LEFT
        binding.buttonLT.shape = VirtualButton.Shape.CAPSULE
        binding.buttonLT.side = VirtualButton.Side.LEFT
        binding.buttonRB.shape = VirtualButton.Shape.CAPSULE
        binding.buttonRB.side = VirtualButton.Side.RIGHT
        binding.buttonRT.shape = VirtualButton.Shape.CAPSULE
        binding.buttonRT.side = VirtualButton.Side.RIGHT

        binding.buttonA.shape = VirtualButton.Shape.CIRCLE
        binding.buttonB.shape = VirtualButton.Shape.CIRCLE
        binding.buttonX.shape = VirtualButton.Shape.CIRCLE
        binding.buttonY.shape = VirtualButton.Shape.CIRCLE
    }

    // -------------------------------------------------------------------------
    // Modo Volante: cabeçalho e sensores da tela
    // -------------------------------------------------------------------------

    /** Liga as views exclusivas do layout volante (cabeçalho, leituras, bateria). */
    private fun bindWheelHeader() {
        val root = binding.root
        wheelBackButton = root.findViewById<View?>(R.id.buttonWheelBack)?.apply {
            setOnClickListener { setWheelModeEnabled(false) }
        }
        wheelWifiIcon = root.findViewById(R.id.imageWheelWifi)
        wheelBatteryFill = root.findViewById(R.id.viewWheelBatteryFill)
        wheelAngleText = root.findViewById(R.id.textWheelAngleValue)
        wheelGiroText = root.findViewById(R.id.textWheelGiroValue)
        wheelSensitivityText = root.findViewById(R.id.textWheelSensitivity)

        lastAngleShown = Int.MIN_VALUE
        lastGiroShown = Int.MIN_VALUE
        lastWheelValueShown = Int.MIN_VALUE

        syncSteeringRange()
        updateSensitivityLabel()
    }

    /** Ajusta os rótulos do eixo à faixa real do SteeringProcessor. */
    private fun syncSteeringRange() {
        val range = steeringPipeline?.steeringProcessor?.getAngleRange()
            ?: (-DEFAULT_STEERING_RANGE_DEG to DEFAULT_STEERING_RANGE_DEG)
        binding.steeringIndicator.setRange(range.first, range.second)
    }

    /** Esquece as views exclusivas do volante ao voltar ao layout gamepad. */
    private fun clearWheelHeader() {
        wheelBackButton = null
        wheelWifiIcon = null
        wheelBatteryFill = null
        wheelAngleText = null
        wheelGiroText = null
        wheelSensitivityText = null
    }

    private fun updateSensitivityLabel() {
        val text = wheelSensitivityText ?: return
        val percent = (settings.getWheelSensitivityValue() / 2.0f * 100f).roundToInt()
        text.text = getString(R.string.wheel_sensitivity_format, percent)
    }

    /** Preenchimento proporcional do ícone de bateria do cabeçalho. */
    private fun renderWheelBattery(percent: Int) {
        val fill = wheelBatteryFill ?: return
        val maxPx = BATTERY_FILL_MAX_DP * resources.displayMetrics.density
        fill.updateLayoutParams<FrameLayout.LayoutParams> {
            width = (maxPx * percent.coerceIn(0, 100) / 100f).roundToInt()
        }
        val colorRes = when {
            percent >= 50 -> R.color.state_success
            percent >= 20 -> R.color.state_warning
            else -> R.color.state_error
        }
        fill.setBackgroundColor(ContextCompat.getColor(this, colorRes))
    }

    /** Wi-Fi do cabeçalho: ciano quando ativo, cinza quando inativo. */
    private fun renderWheelWifi(active: Boolean) {
        val icon = wheelWifiIcon ?: return
        val colorRes = if (active) R.color.accent_cyan else R.color.text_muted
        icon.imageTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    /**
     * Configura o botão de recenter no layout volante.
     */
    private fun setupRecenterButton() {
        binding.buttonRecenter.setOnClickListener {
            recenterWheel()
        }
    }

    /**
     * Configura o switch de modo volante para o layout atual.
     * Remove listeners antigos, define o estado visual e re-adiciona o listener.
     */
    private fun setupWheelModeSwitch() {
        // Remove listener anterior para evitar chamadas indesejadas
        binding.switchWheelMode.setOnCheckedChangeListener(null)

        // Define o estado visual sem disparar o listener
        binding.switchWheelMode.isChecked = wheelModeEnabled

        // Atualiza o texto de estado
        binding.textWheelModeState.text = getString(
            if (wheelModeEnabled) R.string.wheel_mode_on else R.string.wheel_mode_off
        )

        // Define o estado do leftStick
        binding.leftStick.wheelMode = wheelModeEnabled

        // Visibilidade do steering panel (apenas no layout gamepad)
        if (!isWheelLayoutActive) {
            binding.steeringPanel.visibility = if (wheelModeEnabled) View.VISIBLE else View.GONE
        }

        // Re-adiciona o listener
        binding.switchWheelMode.setOnCheckedChangeListener { _, isChecked ->
            setWheelModeEnabled(isChecked)
        }
    }

    private fun startWheelMode() {
        if (gyroscopeManager == null) {
            gyroscopeManager = GyroscopeManager(this)
        }
        if (steeringPipeline == null) {
            steeringPipeline = SteeringPipeline()
            // Aplica sensibilidade salva ao pipeline recém-criado
            applyWheelSensitivity()
            syncSteeringRange()
        }
        val gyro = gyroscopeManager ?: return
        val pipeline = steeringPipeline ?: return

        if (!gyro.hasGyroscope()) {
            disableWheelModeWithMessage(R.string.wheel_mode_no_gyro)
            return
        }

        pipeline.recenter()
        updateWheelUi(0f)

        gyro.setOnSensorDataChangedListener { x, y, z ->
            pipeline.processGyroscopeData(x, y, z)
            updateWheelUi(pipeline.getNormalizedValue())
        }
        try {
            gyro.startListening()
        } catch (e: SensorNotAvailableException) {
            disableWheelModeWithMessage(R.string.wheel_mode_no_gyro)
        }
    }

    private fun stopWheelMode() {
        gyroscopeManager?.stopListening()
        gyroscopeManager?.removeOnSensorDataChangedListener()
        binding.leftStick.reset()
        updateWheelUi(0f)
    }

    /**
     * Desativa o modo volante e exibe uma mensagem de erro.
     * Se estiver no layout volante, volta para o layout gamepad.
     */
    private fun disableWheelModeWithMessage(messageRes: Int) {
        wheelModeEnabled = false
        gyroscopeManager?.stopListening()
        gyroscopeManager?.removeOnSensorDataChangedListener()

        if (isWheelLayoutActive) {
            // Volta para o layout gamepad
            switchToGamepadLayout()
        } else {
            // Já estamos no layout gamepad, apenas atualiza a UI
            binding.switchWheelMode.setOnCheckedChangeListener(null)
            binding.switchWheelMode.isChecked = false
            binding.switchWheelMode.setOnCheckedChangeListener { _, isChecked ->
                setWheelModeEnabled(isChecked)
            }
            binding.leftStick.wheelMode = false
            binding.steeringPanel.visibility = View.GONE
            binding.textWheelModeState.text = getString(R.string.wheel_mode_off)
        }

        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
    }

    private fun recenterWheel() {
        val pipeline = steeringPipeline ?: return
        pipeline.recenter()
        updateWheelUi(0f)
    }

    private fun updateWheelUi(normalizedValue: Float) {
        val clamped = normalizedValue.coerceIn(-1f, 1f)
        val output = if (wheelInverted) -clamped else clamped
        if (wheelModeEnabled) {
            binding.leftStick.setWheelValue(output)
            axisSender.send(StickId.LEFT.xAxis, output)
        }
        binding.steeringWheel.setAngle(output * VISUAL_WHEEL_MAX_ROTATION_DEG)
        binding.steeringIndicator.setValue(output)

        // Atualizações de texto apenas quando o valor exibido muda (~50 Hz de entrada).
        val hundredths = (output * 100f).roundToInt()
        if (hundredths != lastWheelValueShown) {
            lastWheelValueShown = hundredths
            binding.textWheelValue.text = String.format(Locale.US, "%.2f", output)
        }
        updateWheelReadouts(output)
    }

    /**
     * Atualiza os valores de ÂNGULO (graus) e GIRO (percentual) ao redor do volante.
     * Ângulo: leitura real do SteeringPipeline (sinal aplicado conforme a inversão).
     * Giro: valor normalizado já suavizado, exibido como percentual do curso.
     */
    private fun updateWheelReadouts(output: Float) {
        val pipeline = steeringPipeline
        val range = pipeline?.steeringProcessor?.getAngleRange()?.second
            ?: DEFAULT_STEERING_RANGE_DEG
        val rawAngle = pipeline?.getCurrentAngle() ?: (output * range)
        val shownAngle = (if (wheelInverted) -rawAngle else rawAngle).roundToInt()

        if (shownAngle != lastAngleShown) {
            lastAngleShown = shownAngle
            wheelAngleText?.text = formatSigned(shownAngle, "°")
        }

        val giro = (output * 100f).roundToInt()
        if (giro != lastGiroShown) {
            lastGiroShown = giro
            wheelGiroText?.text = formatSigned(giro, "%")
        }
    }

    private fun formatSigned(value: Int, suffix: String): String =
        if (value > 0) "+$value$suffix" else "$value$suffix"

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Libera toques ativos e pausa o giroscópio sem desligar o modo volante.
     * Idempotente. Não desconecta.
     */
    private fun pauseControllerInputs() {
        if (controlsReleased) return
        controlsReleased = true

        gyroscopeManager?.stopListening()

        binding.buttonA.release()
        binding.buttonB.release()
        binding.buttonX.release()
        binding.buttonY.release()
        binding.buttonLB.release()
        binding.buttonRB.release()
        binding.buttonLS.release()
        binding.buttonRS.release()
        binding.buttonBack.release()
        binding.buttonStart.release()
        binding.buttonLT.release()
        binding.buttonRT.release()

        binding.leftStick.reset()
        binding.rightStick.reset()
        binding.dpad.releaseAll()

        val buttonSender = ConnectionHolder.buttonSender
        for (buttonId in 0..15) {
            buttonSender.release(buttonId)
        }

        val axisSender = ConnectionHolder.axisSender
        axisSender.sendCenter(StickId.LEFT.xAxis)
        axisSender.sendCenter(StickId.LEFT.yAxis)
        axisSender.sendCenter(StickId.RIGHT.xAxis)
        axisSender.sendCenter(StickId.RIGHT.yAxis)

        gamepadController.pauseCapture()
    }

    private fun releaseAllControls() {
        pauseControllerInputs()
    }

    private fun resumeWheelSensorIfNeeded() {
        if (!wheelModeEnabled || settingsOverlay != null) return
        val gyro = gyroscopeManager ?: return
        if (!gyro.hasGyroscope()) return
        try {
            gyro.startListening()
        } catch (_: SensorNotAvailableException) {
            // Mantém o modo volante; tenta de novo no próximo resume.
        }
    }

    override fun onResume() {
        super.onResume()
        controlsReleased = false
        applyControllerWindow()
        resumeWheelSensorIfNeeded()
        if (settingsOverlay == null) {
            gamepadController.resumeCapture()
        }
    }

    override fun onStart() {
        super.onStart()
        deviceStatusMonitor?.start()
    }

    override fun onPause() {
        super.onPause()
        pauseControllerInputs()
    }

    override fun onStop() {
        deviceStatusMonitor?.stop()
        super.onStop()
        pauseControllerInputs()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyControllerWindow()
            resumeWheelSensorIfNeeded()
            if (settingsOverlay == null) {
                gamepadController.resumeCapture()
            }
        } else {
            pauseControllerInputs()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        hideSettingsOverlay()
        deviceStatusMonitor?.stop()
        gyroscopeManager?.cleanup()
        pauseControllerInputs()
        gamepadController.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (gamepadController.handleKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (gamepadController.handleMotionEvent(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (settingsOverlay != null) {
            onSettingsClose()
        } else {
            super.onBackPressed()
        }
    }

    // -------------------------------------------------------------------------
    // UI de conexão
    // -------------------------------------------------------------------------

    private fun updateConnectionUi(state: ConnectionState) {
        val (statusText, statusColor) = when (state) {
            ConnectionState.CONNECTED ->
                getString(R.string.status_connected) to ContextCompat.getColor(this, R.color.status_connected)
            ConnectionState.CONNECTING ->
                getString(R.string.status_connecting) to ContextCompat.getColor(this, R.color.status_connecting)
            ConnectionState.CONNECTION_LOST ->
                getString(R.string.status_lost) to ContextCompat.getColor(this, R.color.status_lost)
            ConnectionState.DISCONNECTED ->
                getString(R.string.status_disconnected) to ContextCompat.getColor(this, R.color.status_disconnected)
        }

        binding.textViewConnectionStatus.text = statusText
        binding.statusDot.background.setTint(statusColor)
    }
}
