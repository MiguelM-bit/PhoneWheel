package com.phonewheel.ui.controls

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.phonewheel.R
import com.phonewheel.network.ButtonSender
import kotlin.math.max
import kotlin.math.min

/**
 * D-pad virtual reutilizável, independente da tela.
 *
 * Responsabilidades:
 * - Quatro direções (Up/Down/Left/Right) com zonas por quadrante;
 * - Pressionar e liberar cada direção corretamente (via [ButtonSender],
 *   usando o [ButtonPacket] existente);
 * - Suporte a múltiplos toques simultâneos (um ponteiro por direção);
 * - Evitar eventos duplicados (via [ButtonStateTracker]).
 *
 * Visual: base circular metálica com bezel, quatro segmentos independentes
 * elevados (com gap em torno de um hub central), setas desenhadas como
 * [Path] pré-calculados. O segmento pressionado acende em cyan e afunda
 * levemente na direção do centro.
 *
 * Configuração:
 * - [sender]: camada de envio (pode ser `null` para uso sem rede).
 *
 * Desempenho: Paints, Paths, RectF e shaders são criados em [onSizeChanged];
 * [onDraw] não aloca objetos.
 */
class VirtualDPad @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var sender: ButtonSender? = null

    private val density = context.resources.displayMetrics.density
    private val pointerTracker = DPadPointerTracker()
    private val buttonTracker = ButtonStateTracker()
    private val externalDirections = mutableSetOf<DPadDirection>()

    // --- Cores (de res/values/colors.xml) ---
    private val colorAccentCyan = ContextCompat.getColor(context, R.color.accent_cyan)
    private val colorAccentCyanLight = ContextCompat.getColor(context, R.color.accent_cyan_light)
    private val colorElevated = ContextCompat.getColor(context, R.color.elevated_surface)
    private val colorSurfaceCyan = ContextCompat.getColor(context, R.color.surface_cyan)
    private val colorBgNavy = ContextCompat.getColor(context, R.color.bg_dark_navy)
    private val colorStrokeMetal = ContextCompat.getColor(context, R.color.stroke_metal)
    private val colorTextSecondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val colorTextPrimary = ContextCompat.getColor(context, R.color.text_primary)

    // Estado pressionado: cyan misturado às superfícies (derivado uma vez).
    private val colorArmPressedTop = ColorUtils.blendARGB(colorElevated, colorAccentCyan, 0.45f)
    private val colorArmPressedBottom = ColorUtils.blendARGB(colorSurfaceCyan, colorAccentCyan, 0.25f)
    private val colorGlow = ColorUtils.setAlphaComponent(colorAccentCyan, 0xB0)
    private val colorRingInner = ColorUtils.setAlphaComponent(colorStrokeMetal, 70)

    // --- Dimensões (px) ---
    private val shadowOffsetPx = 2f * density
    private val depthPx = 1.5f * density
    private val rimStrokePx = 1.5f * density
    private val rimStrokePressedPx = 2.5f * density
    private val bezelStrokePx = 2f * density
    private val glowSpreadPx = 3f * density
    private val hubGapFraction = 0.05f
    private val hubFraction = 0.20f

    // --- Paints (criados uma vez) ---
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = bezelStrokePx
        color = colorStrokeMetal
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = colorRingInner
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorGlow
        maskFilter = BlurMaskFilter(4f * density, BlurMaskFilter.Blur.NORMAL)
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(110, 0, 0, 0)
    }
    private val armPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val armRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorTextSecondary
    }
    private val hubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hubRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimStrokePx
        color = colorStrokeMetal
    }

    // --- Geometria por direção (índice = DPadDirection.ordinal: UP, DOWN, LEFT, RIGHT) ---
    // Vetor para fora de cada braço (sentido da seta).
    private val outwardX = floatArrayOf(0f, 0f, -1f, 1f)
    private val outwardY = floatArrayOf(-1f, 1f, 0f, 0f)
    private val armRects = Array(4) { RectF() }
    private val armRimRects = Array(4) { RectF() }
    private val armGlowRects = Array(4) { RectF() }
    private val armNormalShaders = arrayOfNulls<Shader>(4)
    private val armPressedShaders = arrayOfNulls<Shader>(4)
    private val arrowPaths = Array(4) { Path() }
    private var armCorner = 0f
    private var armRimCorner = 0f
    private var armGlowCorner = 0f

    private var baseShader: Shader? = null
    private var hubShader: Shader? = null
    private var baseRadiusPx = 0f
    private var hubRadiusPx = 0f
    private var centerX = 0f
    private var centerY = 0f

    /**
     * Direções atualmente pressionadas (para leitura externa, ex.: testes).
     */
    val pressedDirections: Set<DPadDirection>
        get() = DPadDirection.entries.filter { isVisuallyPressed(it) }.toSet()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handlePointerDown(event, 0)
                performClick()
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handlePointerDown(event, event.actionIndex)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(i)
                    val direction = directionAt(event.getX(i), event.getY(i))
                    val result = pointerTracker.onPointerMove(pointerId, direction)
                    result.released?.let { releaseDirection(it) }
                    result.pressed?.let { pressDirection(it) }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                pointerTracker.onPointerUp(pointerId)?.let { releaseDirection(it) }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                releaseAll()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handlePointerDown(event: MotionEvent, index: Int) {
        val pointerId = event.getPointerId(index)
        val direction = directionAt(event.getX(index), event.getY(index)) ?: return
        pointerTracker.onPointerDown(pointerId, direction)?.let { pressDirection(it) }
    }

    private fun directionAt(x: Float, y: Float): DPadDirection? {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f
        return DPadGeometry.directionAt(x - cx, y - cy, radius)
    }

    private fun pressDirection(direction: DPadDirection) {
        if (buttonTracker.press(direction.buttonId)) {
            sender?.press(direction.buttonId)
            invalidate()
        }
    }

    private fun releaseDirection(direction: DPadDirection) {
        if (buttonTracker.release(direction.buttonId)) {
            sender?.release(direction.buttonId)
            invalidate()
        }
    }

    /**
     * Libera todas as direções pressionadas (usado ao desconectar).
     */
    fun releaseAll() {
        for (direction in pointerTracker.releaseAll()) {
            releaseDirection(direction)
        }
        clearExternalDirections()
    }

    /**
     * Feedback visual de uma fonte externa (gamepad físico).
     * Não envia UDP e não interfere no toque.
     */
    fun applyExternalDirection(direction: DPadDirection, pressed: Boolean) {
        val changed = if (pressed) {
            externalDirections.add(direction)
        } else {
            externalDirections.remove(direction)
        }
        if (changed) invalidate()
    }

    fun clearExternalDirections() {
        if (externalDirections.isEmpty()) return
        externalDirections.clear()
        invalidate()
    }

    private fun isVisuallyPressed(direction: DPadDirection): Boolean =
        buttonTracker.isPressed(direction.buttonId) || direction in externalDirections

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutDPad(w, h)
    }

    /**
     * Recalcula base, hub, braços, shaders, sombras e setas. Só roda quando o
     * tamanho muda; [onDraw] apenas usa os valores prontos.
     */
    private fun layoutDPad(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val cx = w / 2f
        val cy = h / 2f
        centerX = cx
        centerY = cy
        val radius = min(w, h) / 2f
        baseRadiusPx = radius - bezelStrokePx
        hubRadiusPx = radius * hubFraction

        // Base circular externa (bezel + gradiente radial).
        baseShader = RadialGradient(
            cx, cy, baseRadiusPx,
            intArrayOf(colorSurfaceCyan, colorBgNavy),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )

        // Hub central metálico (pivô entre os quatro segmentos).
        hubShader = RadialGradient(
            cx - hubRadiusPx * 0.3f, cy - hubRadiusPx * 0.3f, hubRadiusPx * 1.4f,
            intArrayOf(colorElevated, colorSurfaceCyan, colorBgNavy),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )

        // Braços: começam após o hub + gap e terminam perto da borda.
        val gap = radius * hubGapFraction
        val inner = hubRadiusPx + gap
        val outer = radius * 0.94f
        val armWidth = radius * 0.42f
        armCorner = armWidth * 0.28f
        armRimCorner = (armCorner - rimStrokePx / 2f).coerceAtLeast(0f)
        armGlowCorner = armCorner + glowSpreadPx
        val arrowSize = armWidth * 0.24f

        for (i in 0 until 4) {
            val ox = outwardX[i]
            val oy = outwardY[i]
            val x1 = cx + ox * inner
            val y1 = cy + oy * inner
            val x2 = cx + ox * outer
            val y2 = cy + oy * outer

            val rect = armRects[i]
            if (ox == 0f) {
                rect.set(cx - armWidth / 2f, min(y1, y2), cx + armWidth / 2f, max(y1, y2))
            } else {
                rect.set(min(x1, x2), cy - armWidth / 2f, max(x1, x2), cy + armWidth / 2f)
            }

            armRimRects[i].set(rect)
            armRimRects[i].inset(rimStrokePx / 2f, rimStrokePx / 2f)
            armGlowRects[i].set(rect)
            armGlowRects[i].inset(-glowSpreadPx, -glowSpreadPx)

            // Gradiente ao longo do eixo do braço: topo (ponta externa) mais iluminado.
            armNormalShaders[i] = LinearGradient(
                x2, y2, x1, y1,
                intArrayOf(colorElevated, colorSurfaceCyan),
                null,
                Shader.TileMode.CLAMP
            )
            armPressedShaders[i] = LinearGradient(
                x2, y2, x1, y1,
                intArrayOf(colorArmPressedTop, colorArmPressedBottom),
                null,
                Shader.TileMode.CLAMP
            )

            // Seta: triângulo apontando para fora, centrado no braço.
            val mx = cx + ox * (inner + outer) / 2f
            val my = cy + oy * (inner + outer) / 2f
            val path = arrowPaths[i]
            path.reset()
            val tipX = mx + ox * arrowSize
            val tipY = my + oy * arrowSize
            val baseX = mx - ox * arrowSize * 0.6f
            val baseY = my - oy * arrowSize * 0.6f
            // Perpendicular ao eixo: (-oy, ox)
            val perpX = -oy * arrowSize * 0.9f
            val perpY = ox * arrowSize * 0.9f
            path.moveTo(tipX, tipY)
            path.lineTo(baseX + perpX, baseY + perpY)
            path.lineTo(baseX - perpX, baseY - perpY)
            path.close()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (baseRadiusPx <= 0f) return

        val cx = centerX
        val cy = centerY

        // 1) Base circular e anel interno sutil.
        basePaint.shader = baseShader
        canvas.drawCircle(cx, cy, baseRadiusPx, basePaint)
        canvas.drawCircle(cx, cy, baseRadiusPx * 0.90f, innerRingPaint)
        canvas.drawCircle(cx, cy, baseRadiusPx, bezelPaint)

        // 2) Halo dos braços pressionados.
        for (dir in DPadDirection.entries) {
            if (isVisuallyPressed(dir)) {
                val r = armGlowRects[dir.ordinal]
                canvas.drawRoundRect(r, armGlowCorner, armGlowCorner, glowPaint)
            }
        }

        // 3) Sombras dos quatro segmentos (um translate para todos).
        canvas.save()
        canvas.translate(0f, shadowOffsetPx)
        for (i in 0 until 4) {
            canvas.drawRoundRect(armRects[i], armCorner, armCorner, shadowPaint)
        }
        canvas.restore()

        // 4) Segmentos independentes: afundam na direção do centro quando pressionados.
        for (dir in DPadDirection.entries) {
            val i = dir.ordinal
            val pressed = isVisuallyPressed(dir)
            val sink = if (pressed) depthPx else 0f

            canvas.save()
            // Afundar = mover contra o vetor "para fora".
            canvas.translate(-outwardX[i] * sink, -outwardY[i] * sink)

            armPaint.shader = if (pressed) armPressedShaders[i] else armNormalShaders[i]
            canvas.drawRoundRect(armRects[i], armCorner, armCorner, armPaint)

            armRimPaint.strokeWidth = if (pressed) rimStrokePressedPx else rimStrokePx
            armRimPaint.color = if (pressed) colorAccentCyanLight else colorStrokeMetal
            canvas.drawRoundRect(armRimRects[i], armRimCorner, armRimCorner, armRimPaint)

            arrowPaint.color = if (pressed) colorTextPrimary else colorTextSecondary
            canvas.drawPath(arrowPaths[i], arrowPaint)
            canvas.restore()
        }

        // 5) Hub central (cobre a junção e reforça o aspecto de hardware).
        canvas.drawCircle(cx, cy + shadowOffsetPx, hubRadiusPx, shadowPaint)
        hubPaint.shader = hubShader
        canvas.drawCircle(cx, cy, hubRadiusPx, hubPaint)
        canvas.drawCircle(cx, cy, hubRadiusPx, hubRimPaint)
    }
}
