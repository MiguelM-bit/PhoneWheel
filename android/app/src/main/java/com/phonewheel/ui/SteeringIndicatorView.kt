package com.phonewheel.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.phonewheel.R
import kotlin.math.roundToInt

/**
 * Indicador horizontal do eixo do giroscópio (Modo Volante).
 *
 * Representa o valor normalizado do steering em [-1.0, +1.0]:
 * - trilho com marcas graduadas e zero central;
 * - rótulos de curso (-60°, 0°, +60° — faixa real do SteeringPipeline);
 * - marcador circular ciano com brilho que acompanha o valor.
 *
 * Desempenho: [Paint], [RectF] e shaders são criados uma vez (em
 * [onSizeChanged]); [onDraw] não aloca objetos.
 */
class SteeringIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density

    private val trackStroke = ContextCompat.getColor(context, R.color.stroke_metal)
    private val trackFillTop = ContextCompat.getColor(context, R.color.input_surface)
    private val trackFillBottom = ContextCompat.getColor(context, R.color.bg_dark_navy)
    private val tickColor = ContextCompat.getColor(context, R.color.text_muted)
    private val markerColor = ContextCompat.getColor(context, R.color.accent_cyan)
    private val markerCore = ContextCompat.getColor(context, R.color.accent_cyan_light)
    private val labelColor = ContextCompat.getColor(context, R.color.text_secondary)
    private val cyan = ContextCompat.getColor(context, R.color.accent_cyan)
    private val violet = ContextCompat.getColor(context, R.color.accent_violet)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = trackStroke
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = tickColor
    }
    private val centerTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        color = labelColor
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = cyan
    }
    private val markerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = markerColor
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = markerCore
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = labelColor
        textSize = 9f * density
        typeface = Typeface.DEFAULT
    }

    private val trackRect = RectF()

    private val tickXs = FloatArray(TICK_COUNT)
    private val labelTexts = arrayOf("-60°", "0°", "+60°")
    private val labelXs = FloatArray(labelTexts.size)
    private var trackCenterY = 0f
    private var trackHeight = 0f
    private var labelBaseline = 0f
    private var markerRadius = 0f
    private var trackLeft = 0f
    private var trackWidth = 0f

    private var value = 0f

    /**
     * Define o valor normalizado do volante em [-1.0, +1.0].
     */
    fun setValue(newValue: Float) {
        val clamped = newValue.coerceIn(-1f, 1f)
        if (clamped != value) {
            value = clamped
            invalidate()
        }
    }

    /**
     * Define os rótulos de curso a partir da faixa real do pipeline
     * (ex.: [-60°, +60°]). Não altera a escala; apenas o texto exibido.
     */
    fun setRange(minAngle: Float, maxAngle: Float) {
        val left = formatAngle(minAngle)
        val right = formatAngle(maxAngle)
        if (labelTexts[0] != left || labelTexts[2] != right) {
            labelTexts[0] = left
            labelTexts[2] = right
            invalidate()
        }
    }

    private fun formatAngle(angle: Float): String {
        val rounded = angle.roundToInt()
        return if (rounded > 0) "+$rounded°" else "$rounded°"
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val wf = w.toFloat()
        val hf = h.toFloat()

        trackLeft = wf * 0.07f
        val trackRight = wf * 0.93f
        trackWidth = trackRight - trackLeft
        trackHeight = (5.5f * density).coerceAtMost(hf * 0.20f)
        trackCenterY = hf * 0.40f
        markerRadius = trackHeight * 0.95f

        trackRect.set(
            trackLeft, trackCenterY - trackHeight / 2f,
            trackRight, trackCenterY + trackHeight / 2f
        )

        for (i in 0 until TICK_COUNT) {
            tickXs[i] = trackLeft + trackWidth * i / (TICK_COUNT - 1f)
        }

        labelXs[0] = trackLeft
        labelXs[1] = trackLeft + trackWidth / 2f
        labelXs[2] = trackLeft + trackWidth
        labelBaseline = hf - 2f * density

        // Trilho rebaixado: gradiente vertical metálico.
        trackPaint.shader = LinearGradient(
            0f, trackCenterY - trackHeight / 2f, 0f, trackCenterY + trackHeight / 2f,
            intArrayOf(trackFillBottom, trackFillTop, trackFillBottom),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        activePaint.strokeWidth = trackHeight * 0.55f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (trackWidth <= 0f) return

        // 1) Trilho.
        canvas.drawRoundRect(trackRect, trackHeight / 2f, trackHeight / 2f, trackPaint)
        canvas.drawRoundRect(trackRect, trackHeight / 2f, trackHeight / 2f, trackEdgePaint)

        // 2) Marcas graduadas.
        for (i in 0 until TICK_COUNT) {
            val x = tickXs[i]
            val isCenter = i == TICK_COUNT / 2
            val half = if (isCenter) trackHeight * 0.95f else trackHeight * 0.55f
            val paint = if (isCenter) centerTickPaint else tickPaint
            canvas.drawLine(x, trackCenterY - half, x, trackCenterY + half, paint)
        }

        // 3) Trecho ativo (do centro até o marcador).
        val centerX = trackLeft + trackWidth / 2f
        val markerX = trackLeft + (value + 1f) / 2f * trackWidth
        if (markerX != centerX) {
            canvas.drawLine(centerX, trackCenterY, markerX, trackCenterY, activePaint)
        }

        // 4) Marcador com brilho (camadas concêntricas).
        markerGlowPaint.color = ColorUtils.setAlphaComponent(markerColor, 38)
        canvas.drawCircle(markerX, trackCenterY, markerRadius * 2.15f, markerGlowPaint)

        markerGlowPaint.color = ColorUtils.setAlphaComponent(markerColor, 90)
        canvas.drawCircle(markerX, trackCenterY, markerRadius * 1.55f, markerGlowPaint)

        markerGlowPaint.color = markerColor
        canvas.drawCircle(markerX, trackCenterY, markerRadius, markerGlowPaint)

        canvas.drawCircle(markerX, trackCenterY, markerRadius * 0.45f, markerPaint)

        // 5) Rótulos de curso.
        for (i in labelTexts.indices) {
            canvas.drawText(labelTexts[i], labelXs[i], labelBaseline, labelPaint)
        }
    }

    private companion object {
        const val TICK_COUNT = 9
    }
}
