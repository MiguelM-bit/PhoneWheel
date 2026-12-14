package com.phonewheel.ui.controls

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.phonewheel.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Overlay de configurações do controller — tela cheia.
 *
 * Preenche toda a tela com fundo em gradiente escuro e exibe as configurações
 * em cartões (superfícies cyan/violet, cantos radius_l) com controles grandes:
 * toggles com trilho e knob metálico, slider com trilho em gradiente
 * cyan→violet e botão de recentrar em estilo metálico.
 *
 * Desenhado inteiramente via Canvas (sem inflação XML). Layout, shaders e
 * regiões de toque são calculados em [onSizeChanged]; [onDraw] não aloca.
 *
 * Toque: rastreia somente o primeiro ponteiro (o que iniciou o gesto).
 * Dedos adicionais são ignorados e não sequestram scroll/slider/taps.
 */
class SettingsOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Callback {
        fun onSettingsClose()
        fun onRecenterWheel()
        fun onToggleInvertWheel(enabled: Boolean)
        fun onToggleInvertLeftX(enabled: Boolean)
        fun onToggleInvertLeftY(enabled: Boolean)
        fun onToggleInvertRightX(enabled: Boolean)
        fun onToggleInvertRightY(enabled: Boolean)
        fun onSensitivityChanged(value: Float)
        fun onToggleConfirmDisconnect(enabled: Boolean)
        fun onDisconnectRequested()
        fun onTogglePlayStationLabels(enabled: Boolean)
    }

    var callback: Callback? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // --- State ---
    var invertWheel: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var invertLeftX: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var invertLeftY: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var invertRightX: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var invertRightY: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var sensitivityValue: Float = 2.0f
        set(value) {
            field = value
            sensitivityText = formatSensitivity(value)
            invalidate()
        }
    var confirmDisconnect: Boolean = true
        set(value) {
            field = value
            invalidate()
        }
    var playStationLabels: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    // Texto da sensibilidade, formatado só quando o valor muda (nunca em onDraw).
    private var sensitivityText: String = formatSensitivity(2.0f)

    // --- Gesto / scroll ---
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var scrollOffsetY: Float = 0f
    private var contentHeight: Float = 0f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downScrollY: Float = 0f
    private var dragging: Boolean = false
    private var moved: Boolean = false
    private var sliderDragging: Boolean = false

    // --- Cores (res/values/colors.xml) ---
    private val colorBgNavy = ContextCompat.getColor(context, R.color.bg_dark_navy)
    private val colorBgTeal = ContextCompat.getColor(context, R.color.bg_deep_teal)
    private val colorBgViolet = ContextCompat.getColor(context, R.color.bg_deep_violet)
    private val colorSurfaceCyan = ContextCompat.getColor(context, R.color.surface_cyan)
    private val colorSurfaceViolet = ContextCompat.getColor(context, R.color.surface_violet)
    private val colorElevated = ContextCompat.getColor(context, R.color.elevated_surface)
    private val colorStrokeMetal = ContextCompat.getColor(context, R.color.stroke_metal)
    private val colorAccentCyan = ContextCompat.getColor(context, R.color.accent_cyan)
    private val colorAccentCyanLight = ContextCompat.getColor(context, R.color.accent_cyan_light)
    private val colorAccentViolet = ContextCompat.getColor(context, R.color.accent_violet)
    private val colorTextPrimary = ContextCompat.getColor(context, R.color.text_primary)
    private val colorTextSecondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val colorTrackOff = ColorUtils.blendARGB(colorElevated, colorBgNavy, 0.4f)

    // --- Dimensões (px) ---
    private val marginPx = 20f * density
    private val cardPadPx = 16f * density
    private val cardVPadPx = 6f * density
    private val cardGapPx = 20f * density
    private val sectionBlockPx = 30f * density
    private val sectionLabelOffsetPx = 20f * density
    private val rowHeightPx = 56f * density
    private val recenterHeightPx = 48f * density
    private val toggleWidthPx = 52f * density
    private val toggleHeightPx = 30f * density
    private val knobInsetPx = 3f * density
    private val sliderBlockPx = 72f * density
    private val sliderTrackHeightPx = 6f * density
    private val sliderThumbRadiusPx = 11f * density
    private val radiusCardPx = 20f * density    // radius_l
    private val radiusInnerPx = 14f * density   // radius_m
    private val headerBaselineY = 44f * density
    private val headerBottomY = 80f * density
    private val titleOffsetPx = 112f * density
    private val bottomPadPx = 40f * density

    // --- Paints (criados uma vez) ---
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val headerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val cardCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorSurfaceCyan
    }
    private val cardVioletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorSurfaceViolet
    }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = ColorUtils.setAlphaComponent(colorStrokeMetal, 150)
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = ColorUtils.setAlphaComponent(colorStrokeMetal, 110)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorTextPrimary
        textSize = 22f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val backPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorAccentCyanLight
        textSize = 16f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorTextSecondary
        textSize = 12f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.12f
        textAlign = Paint.Align.LEFT
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorTextPrimary
        textSize = 16f * scaledDensity
        textAlign = Paint.Align.LEFT
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorAccentCyanLight
        textSize = 16f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.RIGHT
    }
    private val recenterFacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val recenterStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = colorAccentCyan
    }
    private val recenterTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorAccentCyanLight
        textSize = 16f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val colorStateError = ContextCompat.getColor(context, R.color.state_error)
    private val disconnectFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ColorUtils.setAlphaComponent(colorStateError, 46)
    }
    private val disconnectStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = colorStateError
    }
    private val disconnectTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorStateError
        textSize = 16f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val toggleOnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorAccentCyan
    }
    private val toggleOffPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorTrackOff
    }
    private val toggleOffStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = colorStrokeMetal
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorTextPrimary
    }
    private val knobShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(90, 0, 0, 0)
    }
    private val knobRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val knobHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(110, 255, 255, 255)
    }
    private val sliderTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorTrackOff
    }
    private val sliderFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // --- Regiões (coordenadas de conteúdo, sem o scroll), preenchidas em layout ---
    private val backRegion = RectF()
    private val recenterRegion = RectF()
    private val disconnectRegion = RectF()
    private val rowRegions = Array(ROW_COUNT) { RectF() }
    private val toggleRects = Array(ROW_COUNT) { RectF() }
    private val cardRects = Array(CARD_COUNT) { RectF() }
    private val sectionLabelY = FloatArray(CARD_COUNT)
    private val sliderRegion = RectF()
    private val sliderTrackRect = RectF()
    private val sliderFillRect = RectF()
    private var sliderLabelY = 0f
    private var cardLeft = 0f
    private var cardRight = 0f
    private var innerLeft = 0f
    private var innerRight = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        layoutOverlay(w.toFloat(), h.toFloat())
    }

    /**
     * Calcula cartões, linhas, regiões de toque e shaders. Regiões de toque têm
     * no mínimo 48dp de altura (linhas 56dp, recentrar 48dp, slider 72dp, voltar 48dp).
     */
    private fun layoutOverlay(w: Float, h: Float) {
        cardLeft = marginPx
        cardRight = w - marginPx
        innerLeft = cardLeft + cardPadPx
        innerRight = cardRight - cardPadPx

        backRegion.set(marginPx - 8f * density, 12f * density, marginPx + 100f * density, 60f * density)

        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(colorBgNavy, colorBgTeal, colorBgViolet),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        headerLinePaint.shader = LinearGradient(
            0f, 0f, w, 0f,
            intArrayOf(
                ColorUtils.setAlphaComponent(colorAccentCyan, 0),
                colorAccentCyan,
                colorAccentViolet,
                ColorUtils.setAlphaComponent(colorAccentViolet, 0)
            ),
            floatArrayOf(0f, 0.35f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )

        var y = headerBottomY + 12f * density

        // --- Cartão 0: SENSIBILIDADE DO VOLANTE (slider) ---
        sectionLabelY[0] = y + sectionLabelOffsetPx
        var cardTop = y + sectionBlockPx
        y = cardTop + cardVPadPx
        sliderRegion.set(cardLeft, y, cardRight, y + sliderBlockPx)
        sliderLabelY = y + 28f * density
        val trackCy = y + 50f * density
        sliderTrackRect.set(
            innerLeft,
            trackCy - sliderTrackHeightPx / 2f,
            innerRight,
            trackCy + sliderTrackHeightPx / 2f
        )
        sliderFillPaint.shader = LinearGradient(
            innerLeft, 0f, innerRight, 0f,
            intArrayOf(colorAccentCyan, colorAccentViolet),
            null,
            Shader.TileMode.CLAMP
        )
        y += sliderBlockPx
        cardRects[0].set(cardLeft, cardTop, cardRight, y + cardVPadPx)
        y = cardRects[0].bottom + cardGapPx

        // --- Cartão 1: ESTILO DO CONTROLE (PlayStation / Xbox) ---
        sectionLabelY[1] = y + sectionLabelOffsetPx
        cardTop = y + sectionBlockPx
        y = cardTop + cardVPadPx
        layoutRow(6, y)
        y += rowHeightPx
        cardRects[1].set(cardLeft, cardTop, cardRight, y + cardVPadPx)
        y = cardRects[1].bottom + cardGapPx

        // --- Cartão 2: VOLANTE (recentrar + inverter) ---
        sectionLabelY[2] = y + sectionLabelOffsetPx
        cardTop = y + sectionBlockPx
        y = cardTop + cardVPadPx
        recenterRegion.set(innerLeft, y, innerRight, y + recenterHeightPx)
        recenterFacePaint.shader = LinearGradient(
            0f, recenterRegion.top, 0f, recenterRegion.bottom,
            intArrayOf(colorElevated, colorSurfaceCyan),
            null,
            Shader.TileMode.CLAMP
        )
        y += recenterHeightPx + 8f * density
        layoutRow(0, y)
        y += rowHeightPx
        cardRects[2].set(cardLeft, cardTop, cardRight, y + cardVPadPx)
        y = cardRects[2].bottom + cardGapPx

        // --- Cartão 3: ANALÓGICOS (4 inversões) ---
        sectionLabelY[3] = y + sectionLabelOffsetPx
        cardTop = y + sectionBlockPx
        y = cardTop + cardVPadPx
        for (k in 1..4) {
            layoutRow(k, y)
            y += rowHeightPx
        }
        cardRects[3].set(cardLeft, cardTop, cardRight, y + cardVPadPx)
        y = cardRects[3].bottom + cardGapPx

        // --- Cartão 4: DESCONEXÃO (ação + confirmação) ---
        sectionLabelY[4] = y + sectionLabelOffsetPx
        cardTop = y + sectionBlockPx
        y = cardTop + cardVPadPx
        disconnectRegion.set(innerLeft, y, innerRight, y + recenterHeightPx)
        y += recenterHeightPx + 8f * density
        layoutRow(5, y)
        y += rowHeightPx
        cardRects[4].set(cardLeft, cardTop, cardRight, y + cardVPadPx)

        contentHeight = cardRects[4].bottom + bottomPadPx
        scrollOffsetY = scrollOffsetY.coerceIn(0f, maxScroll())
    }

    /** Define a linha [k] (região de toque de largura total) e a posição do toggle. */
    private fun layoutRow(k: Int, top: Float) {
        rowRegions[k].set(cardLeft, top, cardRight, top + rowHeightPx)
        val cy = top + rowHeightPx / 2f
        toggleRects[k].set(
            innerRight - toggleWidthPx,
            cy - toggleHeightPx / 2f,
            innerRight,
            cy + toggleHeightPx / 2f
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()

        // Fundo em gradiente (tela inteira, sem scroll).
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Cabeçalho fixo: ← Voltar | Configurações
        canvas.drawText(TXT_BACK, marginPx, headerBaselineY, backPaint)
        canvas.drawText(TXT_TITLE, marginPx + titleOffsetPx, headerBaselineY, titlePaint)
        canvas.drawLine(0f, headerBottomY, w, headerBottomY, headerLinePaint)

        canvas.save()
        canvas.clipRect(0f, headerBottomY, w, h)
        canvas.translate(0f, -scrollOffsetY)

        // Cartões
        for (i in 0 until CARD_COUNT) {
            val paint = if (i % 2 == 0) cardCyanPaint else cardVioletPaint
            canvas.drawRoundRect(cardRects[i], radiusCardPx, radiusCardPx, paint)
            canvas.drawRoundRect(cardRects[i], radiusCardPx, radiusCardPx, cardStrokePaint)
        }

        // Títulos das seções
        for (i in 0 until CARD_COUNT) {
            canvas.drawText(SECTION_TITLES[i], innerLeft, sectionLabelY[i], sectionPaint)
        }

        // Botão Recentrar (metálico)
        canvas.drawRoundRect(recenterRegion, radiusInnerPx, radiusInnerPx, recenterFacePaint)
        canvas.drawRoundRect(recenterRegion, radiusInnerPx, radiusInnerPx, recenterStrokePaint)
        canvas.drawText(
            TXT_RECENTER,
            recenterRegion.centerX(),
            recenterRegion.centerY() - (recenterTextPaint.ascent() + recenterTextPaint.descent()) / 2f,
            recenterTextPaint
        )

        // Botão Desconectar (ação destrutiva, contorno vermelho)
        canvas.drawRoundRect(disconnectRegion, radiusInnerPx, radiusInnerPx, disconnectFillPaint)
        canvas.drawRoundRect(disconnectRegion, radiusInnerPx, radiusInnerPx, disconnectStrokePaint)
        canvas.drawText(
            TXT_DISCONNECT,
            disconnectRegion.centerX(),
            disconnectRegion.centerY() - (disconnectTextPaint.ascent() + disconnectTextPaint.descent()) / 2f,
            disconnectTextPaint
        )

        // Divisórias entre linhas dentro dos cartões
        drawDivider(canvas, 0)
        drawDivider(canvas, 2)
        drawDivider(canvas, 3)
        drawDivider(canvas, 4)
        drawDivider(canvas, 5)

        // Linhas com toggles
        for (k in 0 until ROW_COUNT) {
            val row = rowRegions[k]
            canvas.drawText(
                ROW_LABELS[k],
                innerLeft,
                row.centerY() - (labelPaint.ascent() + labelPaint.descent()) / 2f,
                labelPaint
            )
            drawToggle(canvas, toggleRects[k], toggleValue(k))
        }

        // Slider de sensibilidade
        drawSlider(canvas)

        canvas.restore()
    }

    /** Divisória no topo da linha [k], dentro do cartão. */
    private fun drawDivider(canvas: Canvas, k: Int) {
        val y = rowRegions[k].top
        canvas.drawLine(innerLeft, y, innerRight, y, dividerPaint)
    }

    private fun drawSlider(canvas: Canvas) {
        val trackLeft = sliderTrackRect.left
        val trackRight = sliderTrackRect.right
        val trackRadius = sliderTrackRect.height() / 2f
        val fraction = ((sensitivityValue - SENSITIVITY_MIN) / (SENSITIVITY_MAX - SENSITIVITY_MIN)).coerceIn(0f, 1f)
        val valueX = trackLeft + fraction * (trackRight - trackLeft)

        canvas.drawRoundRect(sliderTrackRect, trackRadius, trackRadius, sliderTrackPaint)
        if (valueX > trackLeft) {
            sliderFillRect.set(trackLeft, sliderTrackRect.top, valueX, sliderTrackRect.bottom)
            canvas.drawRoundRect(sliderFillRect, trackRadius, trackRadius, sliderFillPaint)
        }
        drawKnob(canvas, valueX, sliderTrackRect.centerY(), sliderThumbRadiusPx, true)

        canvas.drawText(TXT_SENSITIVITY, innerLeft, sliderLabelY, labelPaint)
        canvas.drawText(sensitivityText, innerRight, sliderLabelY, valuePaint)
    }

    private fun drawToggle(canvas: Canvas, rect: RectF, isOn: Boolean) {
        val radius = rect.height() / 2f
        if (isOn) {
            canvas.drawRoundRect(rect, radius, radius, toggleOnPaint)
        } else {
            canvas.drawRoundRect(rect, radius, radius, toggleOffPaint)
            canvas.drawRoundRect(rect, radius, radius, toggleOffStrokePaint)
        }
        val knobRadius = radius - knobInsetPx
        val knobCx = if (isOn) rect.right - radius else rect.left + radius
        drawKnob(canvas, knobCx, rect.centerY(), knobRadius, isOn)
    }

    /** Knob metálico: sombra, corpo claro, aro (cyan quando ativo) e reflexo. */
    private fun drawKnob(canvas: Canvas, cx: Float, cy: Float, radius: Float, isOn: Boolean) {
        canvas.drawCircle(cx, cy + 1f * density, radius, knobShadowPaint)
        canvas.drawCircle(cx, cy, radius, knobPaint)
        knobRimPaint.color = if (isOn) colorAccentCyanLight else colorStrokeMetal
        canvas.drawCircle(cx, cy, radius - knobRimPaint.strokeWidth / 2f, knobRimPaint)
        canvas.drawCircle(cx - radius * 0.3f, cy - radius * 0.35f, radius * 0.35f, knobHighlightPaint)
    }

    private fun toggleValue(k: Int): Boolean = when (k) {
        0 -> invertWheel
        1 -> invertLeftX
        2 -> invertLeftY
        3 -> invertRightX
        4 -> invertRightY
        5 -> confirmDisconnect
        else -> playStationLabels
    }

    private fun maxScroll(): Float = (contentHeight - height).coerceAtLeast(0f)

    private fun updateSensitivityFromX(touchX: Float) {
        val left = sliderTrackRect.left
        val span = sliderTrackRect.width()
        if (span <= 0f) return

        val fraction = ((touchX - left) / span).coerceIn(0f, 1f)
        val raw = SENSITIVITY_MIN + fraction * (SENSITIVITY_MAX - SENSITIVITY_MIN)
        val value = ((raw * 10f).roundToInt() / 10f).coerceIn(SENSITIVITY_MIN, SENSITIVITY_MAX)

        if (value != sensitivityValue) {
            sensitivityValue = value
            callback?.onSensitivityChanged(value)
        }
    }

    private fun handleContentTap(x: Float, contentY: Float) {
        if (recenterRegion.contains(x, contentY)) {
            callback?.onRecenterWheel()
            return
        }
        if (disconnectRegion.contains(x, contentY)) {
            callback?.onDisconnectRequested()
            return
        }

        for (k in 0 until ROW_COUNT) {
            if (rowRegions[k].contains(x, contentY)) {
                toggleRow(k)
                return
            }
        }
    }

    private fun toggleRow(k: Int) {
        when (k) {
            0 -> {
                invertWheel = !invertWheel
                callback?.onToggleInvertWheel(invertWheel)
            }
            1 -> {
                invertLeftX = !invertLeftX
                callback?.onToggleInvertLeftX(invertLeftX)
            }
            2 -> {
                invertLeftY = !invertLeftY
                callback?.onToggleInvertLeftY(invertLeftY)
            }
            3 -> {
                invertRightX = !invertRightX
                callback?.onToggleInvertRightX(invertRightX)
            }
            4 -> {
                invertRightY = !invertRightY
                callback?.onToggleInvertRightY(invertRightY)
            }
            5 -> {
                confirmDisconnect = !confirmDisconnect
                callback?.onToggleConfirmDisconnect(confirmDisconnect)
            }
            6 -> {
                playStationLabels = !playStationLabels
                callback?.onTogglePlayStationLabels(playStationLabels)
            }
        }
    }

    /**
     * Toque com multitoque: o gesto é do primeiro ponteiro ([activePointerId]).
     * Eventos de outros ponteiros são ignorados; se o ponteiro ativo sair, o gesto
     * termina (sem sequestrar o restante para o scroll).
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetGesture()
                activePointerId = event.getPointerId(0)
                downX = event.getX(0)
                downY = event.getY(0)
                downScrollY = scrollOffsetY

                if (backRegion.contains(downX, downY)) {
                    callback?.onSettingsClose()
                    return true
                }

                val contentY = downY + scrollOffsetY
                if (downY >= headerBottomY && sliderRegion.contains(downX, contentY)) {
                    sliderDragging = true
                    updateSensitivityFromX(downX)
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Dedos extras são ignorados: não alteram o gesto em curso.
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return true
                val x = event.getX(index)
                val y = event.getY(index)
                val dx = x - downX
                val dy = y - downY

                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    moved = true
                }

                if (sliderDragging) {
                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        sliderDragging = false
                        dragging = true
                    } else {
                        updateSensitivityFromX(x)
                        return true
                    }
                }

                if (!dragging && abs(dy) > touchSlop) {
                    dragging = true
                }
                if (dragging) {
                    scrollOffsetY = (downScrollY - dy).coerceIn(0f, maxScroll())
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // Só encerra o gesto se o ponteiro que o iniciou foi levantado.
                val index = event.actionIndex
                if (event.getPointerId(index) == activePointerId) {
                    endGesture(event.getX(index), event.getY(index))
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) {
                    endGesture(event.getX(index), event.getY(index))
                } else {
                    resetGesture()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                resetGesture()
                return true
            }
        }
        return true
    }

    /** Finaliza o gesto do ponteiro ativo nas coordenadas [x]/[y] dele. */
    private fun endGesture(x: Float, y: Float) {
        if (!sliderDragging && !moved && y >= headerBottomY) {
            handleContentTap(x, y + scrollOffsetY)
        }
        resetGesture()
    }

    private fun resetGesture() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        dragging = false
        moved = false
        sliderDragging = false
    }

    private companion object {
        const val SENSITIVITY_MIN = 0.5f
        const val SENSITIVITY_MAX = 3.0f
        const val ROW_COUNT = 7
        const val CARD_COUNT = 5

        const val TXT_BACK = "← Voltar"
        const val TXT_TITLE = "Configurações"
        const val TXT_RECENTER = "Recentrar volante"
        const val TXT_SENSITIVITY = "Sensibilidade"
        const val TXT_DISCONNECT = "Desconectar"

        val SECTION_TITLES = arrayOf(
            "SENSIBILIDADE DO VOLANTE",
            "ESTILO DO CONTROLE",
            "VOLANTE",
            "ANALÓGICOS",
            "DESCONEXÃO"
        )

        val ROW_LABELS = arrayOf(
            "Inverter volante",
            "Inverter X — Analógico Esquerdo",
            "Inverter Y — Analógico Esquerdo",
            "Inverter X — Analógico Direito",
            "Inverter Y — Analógico Direito",
            "Confirmar antes de desconectar",
            "Botões estilo PlayStation (L2/R2, ✕ ○ □ △)"
        )

        fun formatSensitivity(value: Float): String =
            String.format(Locale.US, "%.1fx", value)
    }
}
