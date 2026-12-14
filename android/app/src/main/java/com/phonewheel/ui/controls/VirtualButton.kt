package com.phonewheel.ui.controls

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.phonewheel.R
import com.phonewheel.network.ButtonSender
import kotlin.math.min

/**
 * Botão virtual reutilizável, independente da tela.
 *
 * Responsabilidades:
 * - Detectar pressionamento e liberação (primeiro ponteiro vence);
 * - Fornecer feedback visual (pressionado/solto);
 * - Enviar apenas mudanças de estado via [ButtonSender] (opcional/nullable,
 *   permitindo uso sem rede).
 *
 * Configuração:
 * - [buttonId]: identificador digital do protocolo (A=0, B=1, X=2, Y=3,
 *   LB=4, RB=5, LS=6, RS=7, Back=8, Start=9, ...);
 * - [label]: texto exibido no centro do botão;
 * - [sender]: camada de envio (pode ser `null` para uso sem rede);
 * - [shape]: formato visual ([Shape.CIRCLE] por padrão; use
 *   [Shape.ROUNDED_RECT] ou [Shape.CAPSULE] para L1/R1/L2/R2/Start/Select/Home);
 * - [side]: lado físico para a cor do glow ([Side.LEFT] = cyan,
 *   [Side.RIGHT] = violet).
 *
 * Visual: superfície metálica escura com aro, reflexo no topo e sombra.
 * Cores de ABXY vêm de `abxy_*` (A verde, B rosa, X azul, Y amarelo).
 * L2/R2 são digitais: apenas pressionado/solto, sem pressão analógica.
 *
 * Desempenho: todos os [Paint], [RectF] e shaders são criados uma vez
 * (em [onSizeChanged]/[init]); [onDraw] não aloca objetos.
 */
class VirtualButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Formato visual do botão. */
    enum class Shape { CIRCLE, ROUNDED_RECT, CAPSULE }

    /** Lado físico do botão (usado na cor do glow). */
    enum class Side { NONE, LEFT, RIGHT }

    var buttonId: Int = 0
        set(value) {
            field = value
            refreshColors()
            invalidate()
        }

    var label: String = ""
        set(value) {
            field = value
            invalidate()
        }

    var sender: ButtonSender? = null

    var shape: Shape = Shape.CIRCLE
        set(value) {
            if (field == value) return
            field = value
            layoutBody(width, height)
            invalidate()
        }

    var side: Side = Side.NONE
        set(value) {
            field = value
            refreshColors()
            invalidate()
        }

    private val density = context.resources.displayMetrics.density
    private val tracker = ButtonStateTracker()

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var externalPressed = false

    // --- Cores (resolvidas uma vez a partir de res/values/colors.xml) ---
    private val colorAccentCyan = ContextCompat.getColor(context, R.color.accent_cyan)
    private val colorAccentViolet = ContextCompat.getColor(context, R.color.accent_violet)
    private val colorAbxyA = ContextCompat.getColor(context, R.color.abxy_a)
    private val colorAbxyB = ContextCompat.getColor(context, R.color.abxy_b)
    private val colorAbxyX = ContextCompat.getColor(context, R.color.abxy_x)
    private val colorAbxyY = ContextCompat.getColor(context, R.color.abxy_y)
    private val colorElevated = ContextCompat.getColor(context, R.color.elevated_surface)
    private val colorSurfaceCyan = ContextCompat.getColor(context, R.color.surface_cyan)
    private val colorBgNavy = ContextCompat.getColor(context, R.color.bg_dark_navy)
    private val colorStrokeMetal = ContextCompat.getColor(context, R.color.stroke_metal)
    private val colorTextPrimary = ContextCompat.getColor(context, R.color.text_primary)

    // Cores derivadas (recalculadas em refreshColors quando buttonId/side mudam).
    private var accentColor = colorAccentCyan
    private var rimIdleColor = colorStrokeMetal
    private var glowColor = colorAccentCyan
    private var textPressedColor = colorTextPrimary

    // Faces escurecidas para o estado pressionado (derivadas uma vez).
    private val faceTopPressed = ColorUtils.blendARGB(colorSurfaceCyan, Color.BLACK, 0.25f)
    private val faceMidPressed = ColorUtils.blendARGB(colorBgNavy, Color.BLACK, 0.30f)
    private val faceEdgePressed = ColorUtils.blendARGB(colorBgNavy, Color.BLACK, 0.55f)

    // --- Dimensões (px), fixas por densidade ---
    private val insetPx = 4f * density
    private val rimWidthPx = 2f * density
    private val rimWidthPressedPx = 2.5f * density
    private val glowSpreadPx = 3f * density
    private val pressDepthPx = 1.5f * density
    private val shadowOffsetPx = 2f * density
    private val glossInsetPx = 3f * density

    // --- Paints (criados uma vez) ---
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(120, 0, 0, 0)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        maskFilter = BlurMaskFilter(4f * density, BlurMaskFilter.Blur.NORMAL)
    }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    // --- Geometria e shaders (recalculados em onSizeChanged / troca de shape) ---
    private val bodyRect = RectF()
    private val rimRect = RectF()
    private val glowRect = RectF()
    private val glossRect = RectF()
    private var bodyCorner = 0f
    private var rimCorner = 0f
    private var glowCorner = 0f
    private var glossCorner = 0f
    private var labelBaseline = 0f

    private var faceNormalShader: Shader? = null
    private var facePressedShader: Shader? = null
    private var glossShader: Shader? = null

    init {
        refreshColors()
    }

    /**
     * Estado atual do botão (para leitura externa, ex.: testes).
     */
    val pressed: Boolean
        get() = tracker.isPressed(buttonId) || externalPressed

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutBody(w, h)
    }

    /**
     * Recalcula geometria, shaders e tamanho de texto. Chamado apenas quando o
     * tamanho ou o formato mudam, nunca em onDraw.
     */
    private fun layoutBody(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val cx = wf / 2f
        val cy = hf / 2f

        when (shape) {
            Shape.CIRCLE -> {
                val s = min(wf, hf) - 2f * insetPx
                bodyRect.set(cx - s / 2f, cy - s / 2f, cx + s / 2f, cy + s / 2f)
                bodyCorner = s / 2f
            }
            Shape.CAPSULE -> {
                bodyRect.set(insetPx, insetPx, wf - insetPx, hf - insetPx)
                bodyCorner = min(bodyRect.width(), bodyRect.height()) / 2f
            }
            Shape.ROUNDED_RECT -> {
                bodyRect.set(insetPx, insetPx, wf - insetPx, hf - insetPx)
                bodyCorner = min(bodyRect.width(), bodyRect.height()) * 0.22f
            }
        }

        val half = rimWidthPx / 2f
        rimRect.set(bodyRect)
        rimRect.inset(half, half)
        rimCorner = (bodyCorner - half).coerceAtLeast(0f)

        glowRect.set(bodyRect)
        glowRect.inset(-glowSpreadPx, -glowSpreadPx)
        glowCorner = bodyCorner + glowSpreadPx

        glossRect.set(
            bodyRect.left + glossInsetPx,
            bodyRect.top + glossInsetPx,
            bodyRect.right - glossInsetPx,
            bodyRect.centerY()
        )
        glossCorner = min(min(glossRect.width(), glossRect.height()) / 2f, bodyCorner)

        val colors = intArrayOf(colorElevated, colorSurfaceCyan, colorBgNavy)
        val pressedColors = intArrayOf(faceTopPressed, faceMidPressed, faceEdgePressed)
        val stops = floatArrayOf(0f, 0.6f, 1f)
        if (shape == Shape.CIRCLE) {
            // Luz vinda de cima: centro do gradiente levemente deslocado para o topo.
            val focusY = bodyRect.centerY() - bodyRect.height() * 0.18f
            val radius = bodyRect.width() * 0.62f
            faceNormalShader = RadialGradient(
                bodyRect.centerX(), focusY, radius, colors, stops, Shader.TileMode.CLAMP
            )
            facePressedShader = RadialGradient(
                bodyRect.centerX(), focusY, radius, pressedColors, stops, Shader.TileMode.CLAMP
            )
        } else {
            faceNormalShader = LinearGradient(
                0f, bodyRect.top, 0f, bodyRect.bottom, colors, stops, Shader.TileMode.CLAMP
            )
            facePressedShader = LinearGradient(
                0f, bodyRect.top, 0f, bodyRect.bottom, pressedColors, stops, Shader.TileMode.CLAMP
            )
        }
        glossShader = LinearGradient(
            0f, glossRect.top, 0f, glossRect.bottom,
            intArrayOf(0x55FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP
        )

        textPaint.textSize = min(wf, hf) * 0.36f
        val fm = textPaint.fontMetrics
        labelBaseline = cy - (fm.ascent + fm.descent) / 2f
    }

    /**
     * Resolve a cor de destaque conforme [buttonId] e [side].
     * Lado físico (variante L/R) tem prioridade; ABXY usa a cor do próprio botão.
     */
    private fun refreshColors() {
        accentColor = when (side) {
            Side.LEFT -> colorAccentCyan
            Side.RIGHT -> colorAccentViolet
            Side.NONE -> when (buttonId) {
                0 -> colorAbxyA
                1 -> colorAbxyB
                2 -> colorAbxyX
                3 -> colorAbxyY
                else -> colorAccentCyan
            }
        }
        val isAbxy = side == Side.NONE && buttonId in 0..3
        rimIdleColor = if (isAbxy) accentColor else colorStrokeMetal
        glowColor = ColorUtils.setAlphaComponent(accentColor, 0xCC)
        textPressedColor = ColorUtils.blendARGB(accentColor, Color.WHITE, 0.55f)
    }

    /**
     * Libera o botão se estiver pressionado e limpa o ponteiro ativo.
     * Usado ao sair da tela/desconectar para não deixar o botão "preso".
     */
    fun release() {
        if (tracker.isPressed(buttonId)) {
            setPressedState(false)
        }
        applyExternalPressed(false)
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    /**
     * Feedback visual de uma fonte externa (gamepad físico).
     * Não envia UDP e não interfere no toque.
     */
    fun applyExternalPressed(pressed: Boolean) {
        if (externalPressed == pressed) return
        externalPressed = pressed
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    activePointerId = event.getPointerId(0)
                    setPressedState(true)
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Primeiro ponteiro vence; ponteiros adicionais são ignorados.
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // Mantém pressionado enquanto o ponteiro ativo estiver na tela.
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                if (pointerId == activePointerId) {
                    setPressedState(false)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    setPressedState(false)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun setPressedState(pressed: Boolean) {
        val changed = if (pressed) tracker.press(buttonId) else tracker.release(buttonId)
        if (changed) {
            if (pressed) sender?.press(buttonId) else sender?.release(buttonId)
            invalidate()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (bodyRect.isEmpty) return

        val isDown = pressed
        val sink = if (isDown) pressDepthPx else 0f
        val lift = if (isDown) 0f else shadowOffsetPx

        // 1) Glow de estado (apenas pressionado).
        if (isDown) {
            glowPaint.color = glowColor
            canvas.drawRoundRect(glowRect, glowCorner, glowCorner, glowPaint)
        }

        // 2) Sombra externa (some ao afundar).
        canvas.save()
        canvas.translate(0f, lift)
        canvas.drawRoundRect(bodyRect, bodyCorner, bodyCorner, shadowPaint)
        canvas.restore()

        canvas.save()
        canvas.translate(0f, sink)

        // 3) Corpo com gradiente (escurece quando pressionado).
        facePaint.shader = if (isDown) facePressedShader else faceNormalShader
        canvas.drawRoundRect(bodyRect, bodyCorner, bodyCorner, facePaint)

        // 4) Aro: cor individual (ABXY) ou metal; acende na cor do botão quando pressionado.
        rimPaint.strokeWidth = if (isDown) rimWidthPressedPx else rimWidthPx
        rimPaint.color = if (isDown) glowColor else rimIdleColor
        canvas.drawRoundRect(rimRect, rimCorner, rimCorner, rimPaint)

        // 5) Reflexo no topo (mais fraco quando pressionado).
        glossPaint.shader = glossShader
        glossPaint.alpha = if (isDown) 40 else 255
        canvas.drawRoundRect(glossRect, glossCorner, glossCorner, glossPaint)

        // 6) Rótulo.
        if (label.isNotEmpty()) {
            textPaint.color = if (isDown) textPressedColor else colorTextPrimary
            canvas.drawText(label, width / 2f, labelBaseline, textPaint)
        }
        canvas.restore()
    }
}
