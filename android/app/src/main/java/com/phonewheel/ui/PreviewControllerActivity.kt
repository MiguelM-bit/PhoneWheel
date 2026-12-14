package com.phonewheel.ui

import android.graphics.Color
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import com.phonewheel.R
import com.phonewheel.databinding.ActivityControllerBinding
import com.phonewheel.input.GamepadController
import com.phonewheel.model.StickId
import com.phonewheel.sensor.GyroscopeManager
import com.phonewheel.sensor.SensorNotAvailableException
import com.phonewheel.settings.SettingsManager
import com.phonewheel.steering.SteeringPipeline
import com.phonewheel.ui.controls.SettingsOverlayView
import com.phonewheel.ui.controls.VirtualButton
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Controller Screen em modo prévia offline.
 *
 * Reutiliza a mesma interface visual da [ControllerActivity] mas sem
 * dependência de conexão UDP. Todos os controles funcionam localmente
 * apenas para demonstração visual.
 *
 * Diferenças em relação à [ControllerActivity]:
 * - Não requer conexão com o servidor;
 * - Senders são null (nenhum pacote UDP é enviado);
 * - Indicador "PRÉVIA" na barra de status;
 * - Botão "Voltar" em vez de "Desconectar";
 * - Mantém configurações reais (inversões, sensibilidade).
 */
class PreviewControllerActivity : AppCompatActivity(), SettingsOverlayView.Callback {

    private companion object {
        const val VISUAL_WHEEL_MAX_ROTATION_DEG = 450f
        const val DEFAULT_STEERING_RANGE_DEG = 60f
        const val BATTERY_FILL_MAX_DP = 13f
    }

    private lateinit var binding: ActivityControllerBinding
    private lateinit var settings: SettingsManager

    // wheel mode (same as ControllerActivity)
    private var wheelModeEnabled = false
    private var isWheelLayoutActive = false
    private var wheelInverted = false
    private var gyroscopeManager: GyroscopeManager? = null
    private var steeringPipeline: SteeringPipeline? = null

    // lifecycle guard — evita releases duplicados
    private var controlsReleased = false

    // settings overlay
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
        GamepadController(this, { binding })
    }

    /**
     * Ativa modo imersivo: esconde status bar e navigation bar.
     * Usa WindowInsetsControllerCompat para compatibilidade.
     * O usuário pode acessar as barras fazendo swipe das bordas.
     */
    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
        windowInsetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityControllerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Ativa modo imersivo para tela cheia
        enableImmersiveMode()

        settings = SettingsManager(this)

        deviceStatusMonitor = DeviceStatusMonitor(
            this,
            onBatteryChanged = { percent -> renderWheelBattery(percent) },
            onWifiChanged = { active, _ -> renderWheelWifi(active) }
        )

        // Aplica configurações salvas
        applySavedSettings()

        setupControls()
        applyGamepadButtonShapes()
        setupWheelMode()
        setupGearButton()
        gamepadController.start()

        // Show preview indicator
        showPreviewIndicator()
    }

    // -------------------------------------------------------------------------
    // Indicador de prévia
    // -------------------------------------------------------------------------

    private fun showPreviewIndicator() {
        // Change status text to "PRÉVIA" with a distinct color
        binding.textViewConnectionStatus.text = "PRÉVIA"
        binding.textViewConnectionStatus.setTextColor(
            ContextCompat.getColor(this, R.color.accent_red)
        )
        // Change status dot to amber/yellow to indicate preview mode
        binding.statusDot.background.setTint(
            Color.rgb(255, 193, 7) // Amber for preview
        )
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
    // Controles — todos com sender null (preview only)
    // -------------------------------------------------------------------------

    private fun setupControls() {
        // DPad — sender null (nenhum pacote UDP)
        binding.dpad.sender = null

        // Analog sticks — axisSender null (nenhum pacote UDP)
        binding.leftStick.stickId = StickId.LEFT
        binding.leftStick.axisSender = null
        binding.rightStick.stickId = StickId.RIGHT
        binding.rightStick.axisSender = null

        // All buttons — sender null (nenhum pacote UDP)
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
        button.sender = null  // No network — preview only
    }

    /**
     * Formatos visuais do layout gamepad (mesmo critério da [ControllerActivity]):
     * L2/R2 cápsulas com glow cyan/violet, L1/R1 cápsulas metálicas, Back/Start
     * retângulos arredondados. Somente visual; senders continuam nulos.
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
    // Controles no layout volante — todos com sender null (preview only)
    // -------------------------------------------------------------------------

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

    private fun renderWheelWifi(active: Boolean) {
        val icon = wheelWifiIcon ?: return
        val colorRes = if (active) R.color.accent_cyan else R.color.text_muted
        icon.imageTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun setupRecenterButton() {
        binding.buttonRecenter.setOnClickListener {
            recenterWheel()
        }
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

        gamepadController.pauseCapture()

        val overlay = SettingsOverlayView(this).apply {
            callback = this@PreviewControllerActivity
            // Sincroniza estado atual
            invertWheel = this@PreviewControllerActivity.wheelInverted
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
    // SettingsOverlayView.Callback — configurações afetam apenas estado local
    // -------------------------------------------------------------------------

    override fun onSettingsClose() {
        hideSettingsOverlay()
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

    override fun onDisconnectRequested() {
        finish()
    }

    override fun onTogglePlayStationLabels(enabled: Boolean) {
        settings.playStationLabels = enabled
        setupControls()
    }

    override fun onToggleConfirmDisconnect(enabled: Boolean) {
        settings.confirmDisconnect = enabled
    }

    // -------------------------------------------------------------------------
    // Modo Volante — funciona localmente, sem envio UDP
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
        }
    }

    /**
     * Troca o content view para o layout volante e re-configura os controles.
     * Utiliza [ActivityControllerBinding.bind] para reutilizar a mesma classe de binding,
     * desde que o layout volante tenha todos os mesmos IDs de view.
     */
    private fun switchToWheelLayout() {
        hideSettingsOverlay()

        val wheelRoot = layoutInflater.inflate(R.layout.activity_controller_wheel, null)
        binding = ActivityControllerBinding.bind(wheelRoot)
        setContentView(binding.root)
        isWheelLayoutActive = true
        bindWheelHeader()

        applySavedSettings()
        setupWheelControls()
        setupGearButton()
        setupRecenterButton()
        setupWheelModeSwitch()
        showPreviewIndicator()
        gamepadController.refresh()
    }

    /**
     * Troca o content view para o layout gamepad e re-configura os controles.
     */
    private fun switchToGamepadLayout() {
        hideSettingsOverlay()

        binding = ActivityControllerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        isWheelLayoutActive = false
        clearWheelHeader()

        applySavedSettings()
        setupControls()
        applyGamepadButtonShapes()
        setupGearButton()
        setupWheelModeSwitch()
        showPreviewIndicator()
        gamepadController.refresh()
    }

    /**
     * Configura o switch de modo volante para o layout atual.
     * Remove listeners antigos, define o estado visual e re-adiciona o listener.
     */
    private fun setupWheelModeSwitch() {
        binding.switchWheelMode.setOnCheckedChangeListener(null)
        binding.switchWheelMode.isChecked = wheelModeEnabled
        binding.leftStick.wheelMode = wheelModeEnabled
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
        }

        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
    }

    private fun recenterWheel() {
        val pipeline = steeringPipeline ?: return
        pipeline.recenter()
        updateWheelUi(0f)
    }

    /**
     * Atualiza a interface do volante localmente.
     *
     * Diferente da [ControllerActivity], NÃO chama axisSender.send() —
     * este método apenas atualiza os elementos visuais para demonstração.
     */
    private fun updateWheelUi(normalizedValue: Float) {
        val clamped = normalizedValue.coerceIn(-1f, 1f)
        val output = if (wheelInverted) -clamped else clamped
        if (wheelModeEnabled) {
            binding.leftStick.setWheelValue(output)
            // NO axisSender.send() — preview only (no network)
        }
        binding.steeringWheel.setAngle(output * VISUAL_WHEEL_MAX_ROTATION_DEG)
        binding.steeringIndicator.setValue(output)

        val hundredths = (output * 100f).roundToInt()
        if (hundredths != lastWheelValueShown) {
            lastWheelValueShown = hundredths
            binding.textWheelValue.text = String.format(Locale.US, "%.2f", output)
        }
        updateWheelReadouts(output)
    }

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
    // Release — libera todos os controles visuais e o giroscópio
    // -------------------------------------------------------------------------

    /**
     * Libera todos os controles visuais: zera botões, centraliza analógicos,
     * para o giroscópio e reseta o DPad.
     *
     * Diferente da [ControllerActivity], NÃO há senders de rede —
     * aqui apenas limpamos o estado visual para evitar "botões presos"
     * quando a Activity retorna do background.
     */
    private fun releaseAllControls() {
        if (controlsReleased) return
        controlsReleased = true

        if (wheelModeEnabled) {
            gyroscopeManager?.stopListening()
        }

        // Zera todos os botões visualmente (senders são null, nada para enviar)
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

        // Centraliza analógicos
        binding.leftStick.reset()
        binding.rightStick.reset()

        // Libera DPad
        binding.dpad.releaseAll()
        gamepadController.pauseCapture()
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        // Reseta o flag para permitir releases futuros
        controlsReleased = false
        // Restaura modo imersivo quando a Activity retorna do background
        enableImmersiveMode()
        if (settingsOverlay == null) {
            gamepadController.resumeCapture()
        }

        if (wheelModeEnabled) {
            val gyro = gyroscopeManager
            if (gyro != null && gyro.hasGyroscope()) {
                try {
                    gyro.startListening()
                } catch (e: SensorNotAvailableException) {
                    // Ignora
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        deviceStatusMonitor?.start()
    }

    override fun onStop() {
        deviceStatusMonitor?.stop()
        super.onStop()
        releaseAllControls()
    }

    override fun onPause() {
        super.onPause()
        gyroscopeManager?.stopListening()
    }

    override fun onDestroy() {
        super.onDestroy()
        hideSettingsOverlay()
        deviceStatusMonitor?.stop()
        gyroscopeManager?.cleanup()
        releaseAllControls()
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
}
