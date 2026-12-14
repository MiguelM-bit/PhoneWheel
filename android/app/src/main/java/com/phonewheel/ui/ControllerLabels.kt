package com.phonewheel.ui

import android.content.Context
import com.phonewheel.R

/**
 * Botões com rótulo que depende do estilo escolhido (Xbox ou PlayStation).
 * Apenas o texto muda: IDs, eventos e mapeamento de envio permanecem iguais.
 */
internal enum class ControllerButton {
    A, B, X, Y, LB, RB, LT, RT;

    fun label(context: Context, playStation: Boolean): String =
        context.getString(if (playStation) playStationRes() else xboxRes())

    private fun playStationRes(): Int = when (this) {
        A -> R.string.button_ps_cross
        B -> R.string.button_ps_circle
        X -> R.string.button_ps_square
        Y -> R.string.button_ps_triangle
        LB -> R.string.button_lb
        RB -> R.string.button_rb
        LT -> R.string.button_lt
        RT -> R.string.button_rt
    }

    private fun xboxRes(): Int = when (this) {
        A -> R.string.button_a
        B -> R.string.button_b
        X -> R.string.button_x
        Y -> R.string.button_y
        LB -> R.string.button_lb_xbox
        RB -> R.string.button_rb_xbox
        LT -> R.string.button_lt_xbox
        RT -> R.string.button_rt_xbox
    }
}
