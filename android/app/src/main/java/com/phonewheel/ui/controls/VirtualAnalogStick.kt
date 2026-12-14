package com.phonewheel.ui.controls

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.phonewheel.R
import com.phonewheel.model.StickId
import com.phonewheel.network.AxisSender
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Analógico virtual reutilizável, independente da tela.
 *
 * Responsabilidades:
 * - Área circular com knob móvel controlado por toque;
 * - Produzir valores normalizados X/Y em [-1.0, +1.0];
 * - Retorno automático ao centro ao soltar;
 * - Enviar apenas mudanças relevantes via [AxisSender] (opcional/nullable);
 * - Não conhece detalhes do Windows: apenas produz eventos
 *   LeftStickX/LeftStickY/RightStickX/RightStickY (via [StickId]).
 *
 * Configuração:
 * - [stickId]: qual analógico este componente representa (LEFT ou RIGHT);
 * - [axisSender]: camada de envio (pode ser `null` para uso sem rede).
 *
 * Visual: base metálica com anéis concêntricos, marcas de orientação,
 * crosshair sutil e knob tridimensional (gradiente radial, sombra e reflexo).
 * O reflexo do knob acompanha a posição dele via translate do canvas, sem
 * recriar shaders por frame.
 *
 * Desempenho: Paints, Paths e shaders são criados em [onSizeChanged]/campos;
 * [onDraw] não aloca objetos.
 */
class VirtualAnalogStick @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var stickId: StickId = StickId.LEFT
    var axisSender: AxisSender? = null

    /**
     * Modo Volante: quando ativado, o toque não altera o valor (o giroscópio
     * controla o eixo X via [setWheelValue]) e o visual fica destacado.
     */
    var wheelMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * Inversão de eixos: quando ativado, inverte o sinal do eixo correspondente.
     * X invertido transforma esquerda ↔ direita.
     * Y invertido transforma cima ↔ baixo.
     */
    var invertX: Boolean = false
    var invertY: Boolean = false

    private val model = AnalogStickModel()

    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private var baseRadius = 0f
    private var knobRadius = 0f

    private val density = context.resources.displayMetrics.density

    // --- Cores (de res/values/colors.xml) ---
    private val colorAccentCyan = ContextCompat.getColor(context, R.color.accent_cyan)
    private val colorAccentViolet = ContextCompat.getColor(context, R.color.accent_violet)
    private val colorSurfaceCyan = ContextCompat.getColor(context, R.color.surface_cyan)
    private val colorElevated = ContextCompat.getColor(context, R.color.elevated_surface)
    private val colorBgNavy = ContextCompat.getColor(context, R.color.bg_dark_navy)
    private val colorStrokeMetal = ContextCompat.getColor(context, R.color.stroke_metal)
    private val colorTextSecondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val colorAccentCyanLight = ContextCompat.getColor(context, R.color.accent_cyan_light)

    private val colorActiveHalo = ColorUtils.setAlphaComponent(colorAccentCyan, 0xB0)
    private val colorRingIdle = ColorUtils.setAlphaComponent(colorStrokeMetal, 150)
    private val colorTickIdle = ColorUtils.setAlphaComponent(colorTextSecondary, 140)
    private val colorCrossIdle = ColorUtils.setAlphaComponent(colorStrokeMetal, 90)
    private val colorKnobActiveTop = ColorUtils.blendARGB(colorElevated, colorAccentCyan, 0.35f)
    private val colorKnobActiveMid = ColorUtils.blendARGB(colorSurfaceCyan, colorAccentCyan, 0.20f)

    // --- Dimensões (px) ---
    private val ringStrokePx = 1f * density
    private val bezelStrokePx = 2f * density
    private val knobRimStrokePx = 1.5f * density
    private val knobRimActiveStrokePx = 2f * density
    private val shadowOffsetPx = 3f * density
    private val centerDotPx = 3f * density
    private val activeRingGapPx = 3f * density

    // --- Paints (criados uma vez) ---
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringStrokePx
        color = colorRingIdle
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        color = colorTickIdle
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringStrokePx
        color = colorCrossIdle
    }
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = bezelStrokePx
    }
    private val activeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        maskFilter = BlurMaskFilter(3f * density, BlurMaskFilter.Blur.NORMAL)
    }
    private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val knobShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(120, 0, 0, 0)
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val knobRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val knobHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(60, 255, 255, 255)
    }

    // --- Geometria/shaders/paths (recalculados em onSizeChanged) ---
    private var baseShader: Shader? = null
    private var knobNormalShader: Shader? = null
    private var knobActiveShader: Shader? = null
    private var ringOuterRadius = 0f
    private var ringMidRadius = 0f
    private val ticksPath = Path()
    private val crossPath = Path()

    /**
     * Valores normalizados atuais (para leitura externa, ex.: testes).
     */
    val stickX: Float
        get() = model.x

    val stickY: Float
        get() = model.y

    /**
     * True enquanto um toque controla o stick. O gamepad não envia este
     * eixo enquanto o toque estiver ativo.
     */
    val isTouched: Boolean
        get() = activePointerId != MotionEvent.INVALID_POINTER_ID

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        baseRadius = min(w, h) / 2f * 0.92f
        knobRadius = baseRadius * 0.32f
        // O knob percorre a base sem ultrapassar a borda.
        model.radius = baseRadius - knobRadius
        layoutVisuals(w / 2f, h / 2f)
    }

    /**
     * Recalcula shaders, anéis, marcas e crosshair. Só roda quando o tamanho muda.
     */
    private fun layoutVisuals(cx: Float, cy: Float) {
        if (baseRadius <= 0f) return

        baseShader = RadialGradient(
            cx, cy, baseRadius,
            intArrayOf(colorSurfaceCyan, colorBgNavy),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )

        // Knob desenhado na origem: o canvas é transladado até a posição do knob.
        val kr = knobRadius
        val knobColors = intArrayOf(colorElevated, colorSurfaceCyan, colorBgNavy)
        val knobStops = floatArrayOf(0f, 0.6f, 1f)
        knobNormalShader = RadialGradient(
            -kr * 0.3f, -kr * 0.3f, kr * 1.25f, knobColors, knobStops, Shader.TileMode.CLAMP
        )
        knobActiveShader = RadialGradient(
            -kr * 0.3f, -kr * 0.3f, kr * 1.25f,
            intArrayOf(colorKnobActiveTop, colorKnobActiveMid, colorBgNavy),
            knobStops,
            Shader.TileMode.CLAMP
        )

        ringOuterRadius = baseRadius * 0.66f
        ringMidRadius = baseRadius * 0.34f

        // Marcas de orientação: 8 posições (cardeais mais longas).
        ticksPath.reset()
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0)
            val dirX = cos(angle).toFloat()
            val dirY = sin(angle).toFloat()
            val isCardinal = i % 2 == 0
            val rInner = baseRadius * (if (isCardinal) 0.80f else 0.87f)
            val rOuter = baseRadius * 0.93f
            ticksPath.moveTo(cx + dirX * rInner, cy + dirY * rInner)
            ticksPath.lineTo(cx + dirX * rOuter, cy + dirY * rOuter)
        }

        // Crosshair central sutil (linhas finas, não cruzam o centro).
        crossPath.reset()
        val arm = baseRadius * 0.55f
        val gap = baseRadius * 0.08f
        crossPath.moveTo(cx - arm, cy)
        crossPath.lineTo(cx - gap, cy)
        crossPath.moveTo(cx + gap, cy)
        crossPath.lineTo(cx + arm, cy)
        crossPath.moveTo(cx, cy - arm)
        crossPath.lineTo(cx, cy - gap)
        crossPath.moveTo(cx, cy + gap)
        crossPath.lineTo(cx, cy + arm)
    }

    /**
     * Define o valor do volante (Modo Volante): atualiza apenas o eixo X
     * normalizado em [-1.0, +1.0] e centraliza Y. Não envia eixos pela rede.
     */
    fun setWheelValue(normalizedX: Float) {
        val clamped = normalizedX.coerceIn(-1f, 1f)
        if (model.update(clamped * model.radius, 0f)) {
            invalidate()
        }
    }

    /**
     * Posição visual de uma fonte externa (gamepad físico).
     * Não envia UDP. Ignora se o toque ou o modo volante controlam o stick.
     */
    fun applyExternalPosition(normalizedX: Float, normalizedY: Float) {
        if (wheelMode) return
        if (activePointerId != MotionEvent.INVALID_POINTER_ID) return
        if (model.radius <= 0f) return
        val dx = normalizedX.coerceIn(-1f, 1f) * model.radius
        val dy = normalizedY.coerceIn(-1f, 1f) * model.radius
        if (model.update(dx, dy)) {
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // No Modo Volante o toque não altera o valor: o giroscópio controla o volante.
        if (wheelMode) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    activePointerId = event.getPointerId(0)
                    updateStick(event.getX(0), event.getY(0))
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Primeiro ponteiro vence; ponteiros adicionais são ignorados.
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) {
                    updateStick(event.getX(index), event.getY(index))
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                if (pointerId == activePointerId) {
                    centerStick()
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    centerStick()
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateStick(touchX: Float, touchY: Float) {
        val cx = width / 2f
        val cy = height / 2f
        if (model.update(touchX - cx, touchY - cy)) {
            val sendX = if (invertX) -model.x else model.x
            val sendY = if (invertY) -model.y else model.y
            axisSender?.send(stickId.xAxis, sendX)
            axisSender?.send(stickId.yAxis, sendY)
            invalidate()
        }
    }

    private fun centerStick() {
        model.center()
        axisSender?.sendCenter(stickId.xAxis)
        axisSender?.sendCenter(stickId.yAxis)
        invalidate()
    }

    /**
     * Centraliza o analógico e limpa o ponteiro ativo.
     * Usado ao sair da tela/desconectar para não deixar o eixo "preso".
     *
     * Envia pacotes de centro independentemente do estado atual do modelo,
     * garantindo que o [AxisSender] resete o filtro e que o servidor receba
     * o valor centralizado (importante ao sair do Modo Volante, por exemplo).
     */
    fun reset() {
        model.center()
        axisSender?.sendCenter(stickId.xAxis)
        axisSender?.sendCenter(stickId.yAxis)
        activePointerId = MotionEvent.INVALID_POINTER_ID
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val cx = width / 2f
        val cy = height / 2f
        if (baseRadius <= 0f) return

        val active = isTouched
        val highlighted = active || wheelMode

        // 1) Halo do aro quando o dedo controla o stick.
        if (active) {
            activeRingPaint.color = colorActiveHalo
            canvas.drawCircle(cx, cy, baseRadius + activeRingGapPx, activeRingPaint)
        }

        // 2) Base circular com gradiente radial.
        basePaint.shader = baseShader
        canvas.drawCircle(cx, cy, baseRadius, basePaint)

        // 3) Anéis concêntricos, marcas e crosshair.
        canvas.drawCircle(cx, cy, ringOuterRadius, ringPaint)
        canvas.drawCircle(cx, cy, ringMidRadius, ringPaint)
        canvas.drawPath(ticksPath, tickPaint)
        canvas.drawPath(crossPath, crossPaint)

        // 4) Bezel (violeta no Modo Volante).
        bezelPaint.color = if (wheelMode) colorAccentViolet else colorStrokeMetal
        canvas.drawCircle(cx, cy, baseRadius, bezelPaint)

        // 5) Knob tridimensional: sombra, corpo, aro e reflexo, desenhados na origem.
        val knobX = cx + model.x * model.radius
        val knobY = cy + model.y * model.radius

        canvas.save()
        canvas.translate(knobX, knobY)
        canvas.drawCircle(0f, shadowOffsetPx, knobRadius, knobShadowPaint)

        knobPaint.shader = if (highlighted) knobActiveShader else knobNormalShader
        canvas.drawCircle(0f, 0f, knobRadius, knobPaint)

        knobRimPaint.strokeWidth = if (active) knobRimActiveStrokePx else knobRimStrokePx
        knobRimPaint.color = when {
            active -> colorAccentCyanLight
            wheelMode -> colorAccentViolet
            else -> colorStrokeMetal
        }
        canvas.drawCircle(0f, 0f, knobRadius - knobRimStrokePx / 2f, knobRimPaint)

        // Reflexo que acompanha o knob (topo-esquerda).
        canvas.drawCircle(-knobRadius * 0.35f, -knobRadius * 0.40f, knobRadius * 0.25f, knobHighlightPaint)
        canvas.restore()

        // 6) Ponto central.
        centerDotPaint.color = if (highlighted) colorAccentCyan else colorStrokeMetal
        canvas.drawCircle(cx, cy, centerDotPx, centerDotPaint)
    }
}
