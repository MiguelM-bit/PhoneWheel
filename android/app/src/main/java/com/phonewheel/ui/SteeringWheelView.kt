package com.phonewheel.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.phonewheel.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Volante tridimensional desenhado em Canvas.
 *
 * Aparência: aro espesso com acabamento metálico, reflexos, raios, cubo
 * circular e iluminação neon controlada — ciano no lado esquerdo e violeta
 * no lado direito — conforme a referência visual do Modo Volante.
 *
 * O volante gira conforme o ângulo de direção recebido em [setAngle]
 * (graus, positivo = direita).
 *
 * Desempenho: [Paint], [RectF] e shaders são criados uma vez (em
 * [onSizeChanged]); [onDraw] não aloca objetos.
 */
class SteeringWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density

    // --- Tokens de cor (resolvidos uma vez) ---
    private val colorMetalDark = ContextCompat.getColor(context, R.color.surface_cyan)
    private val colorMetalMid = ContextCompat.getColor(context, R.color.elevated_surface)
    private val colorMetalLight = ContextCompat.getColor(context, R.color.stroke_metal)
    private val colorHubInner = ColorUtils.blendARGB(
        ContextCompat.getColor(context, R.color.bg_dark_navy),
        Color.BLACK,
        0.30f
    )
    private val colorCyan = ContextCompat.getColor(context, R.color.accent_cyan)
    private val colorCyanLight = ContextCompat.getColor(context, R.color.accent_cyan_light)
    private val colorViolet = ContextCompat.getColor(context, R.color.accent_violet)
    private val colorVioletLight = ContextCompat.getColor(context, R.color.accent_violet_light)

    // --- Paints (criados uma vez) ---
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val rimEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(150, 0, 0, 0)
    }
    private val rimHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(38, 255, 255, 255)
    }
    private val glowCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowVioletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cyanArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = colorCyanLight
    }
    private val violetArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = colorVioletLight
    }
    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = colorMetalMid
    }
    private val spokeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(170, 0, 0, 0)
    }
    private val spokeHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(46, 255, 255, 255)
    }
    private val hubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val hubRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = colorMetalLight
    }
    private val hubInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorHubInner
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = colorCyan
    }
    private val capRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = colorCyan
    }

    // --- Geometria ---
    private val rimRect = RectF()
    private val accentRect = RectF()
    private val glowRect = RectF()
    private val highlightRect = RectF()

    private var cx = 0f
    private var cy = 0f
    private var radius = 0f
    private var rimThickness = 0f
    private var rimCenterRadius = 0f
    private var hubRadius = 0f
    private var spokeWidth = 0f
    private var markerLength = 0f

    private var hubShader: Shader? = null

    /** Ângulos (canvas, 0° = 3h) dos três raios: esquerda, direita e baixo. */
    private val spokeAngles = floatArrayOf(160f, 20f, 90f)

    private var angle = 0f

    /**
     * Define o ângulo de rotação do volante em graus.
     */
    fun setAngle(newAngle: Float) {
        if (angle != newAngle) {
            angle = newAngle
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        cx = w / 2f
        cy = h / 2f
        radius = min(w.toFloat(), h.toFloat()) / 2f - 5f * density
        rimThickness = radius * 0.19f
        rimCenterRadius = radius - rimThickness / 2f
        hubRadius = radius * 0.295f
        spokeWidth = rimThickness * 0.82f
        markerLength = rimThickness * 0.55f

        setCircle(rimRect, rimCenterRadius)
        setCircle(accentRect, rimCenterRadius - rimThickness * 0.40f)
        setCircle(glowRect, rimCenterRadius - rimThickness * 0.28f)
        setCircle(highlightRect, rimCenterRadius + rimThickness * 0.26f)

        // Acabamento metálico vertical do aro (luz de cima).
        rimPaint.strokeWidth = rimThickness
        rimPaint.shader = LinearGradient(
            0f, cy - radius, 0f, cy + radius,
            intArrayOf(colorMetalLight, colorMetalMid, colorMetalDark, colorMetalMid, colorMetalLight),
            floatArrayOf(0f, 0.28f, 0.52f, 0.76f, 1f),
            Shader.TileMode.CLAMP
        )

        hubShader = RadialGradient(
            cx, cy - hubRadius * 0.32f, hubRadius * 1.45f,
            intArrayOf(colorMetalLight, colorMetalMid, colorMetalDark),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        rimEdgePaint.strokeWidth = rimThickness * 0.10f
        rimHighlightPaint.strokeWidth = rimThickness * 0.12f
        cyanArcPaint.strokeWidth = rimThickness * 0.16f
        violetArcPaint.strokeWidth = rimThickness * 0.16f
        spokePaint.strokeWidth = spokeWidth
        spokeShadowPaint.strokeWidth = spokeWidth + 2f * density
        spokeHighlightPaint.strokeWidth = spokeWidth * 0.30f
        hubRingPaint.strokeWidth = 1.5f * density
        capRingPaint.strokeWidth = 1.6f * density
        markerPaint.strokeWidth = 3f * density
    }

    private fun setCircle(rect: RectF, r: Float) {
        rect.set(cx - r, cy - r, cx + r, cy + r)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (radius <= 0f) return

        // 1) Aro metálico (fixo: a iluminação da cena não gira com o volante).
        canvas.drawCircle(cx, cy, rimCenterRadius, rimPaint)

        // 2) Borda interna escura (profundidade).
        canvas.drawCircle(cx, cy, rimCenterRadius - rimThickness * 0.45f, rimEdgePaint)

        // 3) Iluminação neon: lado esquerdo ciano, lado direito violeta.
        //    Várias camadas de alpha para simular glow sem blur (hardware).
        drawSideGlow(
            canvas,
            100f, 160f,
            glowCyanPaint, colorCyan, cyanArcPaint
        )
        drawSideGlow(
            canvas,
            -80f, 160f,
            glowVioletPaint, colorViolet, violetArcPaint
        )

        // 4) Reflexo na borda superior do aro.
        canvas.drawArc(highlightRect, 200f, 140f, false, rimHighlightPaint)

        // 5) Partes móveis: raios, cubo e marcador giram com o ângulo.
        canvas.save()
        canvas.rotate(angle, cx, cy)

        drawSpokes(canvas)

        canvas.drawCircle(cx, cy, hubRadius, hubPaint)
        canvas.drawCircle(cx, cy, hubRadius, hubRingPaint)
        canvas.drawCircle(cx, cy, hubRadius * 0.66f, hubInnerPaint)
        canvas.drawCircle(cx, cy, hubRadius * 0.34f, capRingPaint)

        // 7) Marcador de topo (referência de centro do volante).
        val markerRadius = rimCenterRadius
        canvas.drawLine(
            cx, cy - markerRadius + markerLength,
            cx, cy - markerRadius - markerLength,
            markerPaint
        )

        canvas.restore()
    }

    private fun drawSideGlow(
        canvas: Canvas,
        startAngle: Float,
        sweep: Float,
        glowPaint: Paint,
        glowColor: Int,
        crispPaint: Paint
    ) {
        glowPaint.strokeWidth = rimThickness * 0.62f
        glowPaint.color = ColorUtils.setAlphaComponent(glowColor, 34)
        canvas.drawArc(glowRect, startAngle, sweep, false, glowPaint)

        glowPaint.strokeWidth = rimThickness * 0.42f
        glowPaint.color = ColorUtils.setAlphaComponent(glowColor, 80)
        canvas.drawArc(glowRect, startAngle, sweep, false, glowPaint)

        glowPaint.strokeWidth = rimThickness * 0.24f
        glowPaint.color = ColorUtils.setAlphaComponent(glowColor, 150)
        canvas.drawArc(glowRect, startAngle, sweep, false, glowPaint)

        canvas.drawArc(accentRect, startAngle, sweep, false, crispPaint)
    }

    private fun drawSpokes(canvas: Canvas) {
        val endRadius = rimCenterRadius - rimThickness * 0.40f
        for (spokeAngle in spokeAngles) {
            val radians = Math.toRadians(spokeAngle.toDouble())
            val endX = cx + (cos(radians) * endRadius).toFloat()
            val endY = cy + (sin(radians) * endRadius).toFloat()

            // Sombra deslocada (volume).
            canvas.drawLine(
                cx, cy + 2f * density,
                endX, endY + 2f * density,
                spokeShadowPaint
            )
            // Corpo do raio.
            canvas.drawLine(cx, cy, endX, endY, spokePaint)
            // Reflexo superior fino.
            val offset = spokeWidth * 0.18f
            canvas.drawLine(
                cx, cy - offset,
                endX, endY - offset,
                spokeHighlightPaint
            )
        }
    }
}
