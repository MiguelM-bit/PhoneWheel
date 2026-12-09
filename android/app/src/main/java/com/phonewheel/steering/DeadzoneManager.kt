package com.phonewheel.steering

import kotlin.math.absoluteValue

/**
 * Gerencia a zona morta (deadzone) do steering.
 *
 * Responsabilidades:
 * - Intervalo de deadzone em graus
 * - Aplicar deadzone a valores de ângulo
 *
 * A aplicação é contínua: abaixo da deadzone o ângulo é 0; acima dela, a
 * deadzone é subtraída (sem salto). Assim, a curva do volante começa em zero
 * e cresce suavemente — um "gate" duro criaria um degrau no valor normalizado
 * (ex.: 5° / 60° = 8% de salto de repente).
 */
class DeadzoneManager(
    var deadzoneAngle: Float = 5f
) {
    
    private val MIN_DEADZONE = 0f
    private val MAX_DEADZONE = 45f
    
    fun set(value: Float) {
        if (value in MIN_DEADZONE..MAX_DEADZONE) {
            deadzoneAngle = value
        }
    }
    
    fun apply(angle: Float): Float {
        val magnitude = angle.absoluteValue
        if (magnitude <= deadzoneAngle) {
            return 0f
        }
        val filtered = magnitude - deadzoneAngle
        return if (angle < 0f) -filtered else filtered
    }
    
    fun reset() {
        deadzoneAngle = 5f
    }
}
