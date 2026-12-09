package com.phonewheel.sensor

import kotlin.math.absoluteValue
import kotlin.math.pow

private const val RESPONSE_CURVE_REF_DEG_PER_SEC = 90f
private const val RESPONSE_CURVE_GAMMA = 0.85f

/**
 * Curso físico completo do volante, em graus, para cada extremo.
 *
 * Este é o intervalo que o usuário precisa girar o aparelho (aumentado pela
 * sensibilidade) para atingir o lock completo. Com a faixa antiga de ±450° o
 * lock completo exigia ~225° de rotação física (padrão 2.0×), o que tornava o
 * volante "fraco". Com ±60°, o lock completo acontece com ~30° no padrão 2.0×.
 *
 * O valor é normalizado em [SteeringPipeline.getNormalizedValue] para
 * [-1.0, +1.0]. Não confundir com a faixa de fios do protocolo "steering"
 * (±450°), que é usada apenas para serializar ângulos na rede.
 */
const val STEERING_ANGLE_RANGE_DEG = 60f

internal fun applyResponseCurve(velocityDegPerSec: Float): Float {
    if (velocityDegPerSec == 0f) return 0f
    val sign = if (velocityDegPerSec > 0f) 1f else -1f
    val magnitude = velocityDegPerSec.absoluteValue / RESPONSE_CURVE_REF_DEG_PER_SEC
    return sign * RESPONSE_CURVE_REF_DEG_PER_SEC * magnitude.pow(RESPONSE_CURVE_GAMMA)
}

/**
 * Processa dados do giroscópio para calcular o ângulo de direção.
 *
 * Transforma a velocidade angular (rad/s) em um ângulo acumulado (graus).
 *
 * Responsabilidades:
 * - Integrar velocidade angular ao longo do tempo: angle += angularVelocity * deltaTime
 * - Manter ângulo acumulado em graus
 * - Limitar ângulo a um intervalo configurável
 * - Permitir recentralização manual
 * - Permitir ajuste de sensibilidade
 * - Evitar valores inválidos
 *
 * A classe não conhece sobre Activity, UI, UDP ou controle virtual.
 */
class SteeringProcessor(
    private val minAngle: Float = -STEERING_ANGLE_RANGE_DEG,
    private val maxAngle: Float = STEERING_ANGLE_RANGE_DEG,
    sensitivity: Float = 1.0f,
    var gyroAxis: GyroAxis = GyroAxis.Z
) {

    // Multiplicador de velocidade angular. Setter valida que o valor seja > 0.
    var sensitivity: Float = sensitivity
        set(value) {
            if (value > 0) {
                field = value
            }
        }

    // Ângulo acumulado em graus
    private var currentAngle = 0f

    // Última velocidade angular bruta lida no eixo configurado (rad/s)
    private var lastRawAngularVelocity = 0f

    // Tempo da última atualização (em milissegundos)
    private var lastUpdateTimeMs = System.currentTimeMillis()

    /**
     * Processa um evento do giroscópio e atualiza o ângulo.
     *
     * @param gyroX velocidade angular no eixo X (rad/s)
     * @param gyroY velocidade angular no eixo Y (rad/s)
     * @param gyroZ velocidade angular no eixo Z (rad/s)
     */
    fun processGyroscopeData(gyroX: Float, gyroY: Float, gyroZ: Float) {
        val currentTimeMs = System.currentTimeMillis()
        val deltaTimeSeconds = (currentTimeMs - lastUpdateTimeMs) / 1000.0f
        lastUpdateTimeMs = currentTimeMs

        // Evitar integração com deltaTime negativo ou muito grande
        if (deltaTimeSeconds < 0f || deltaTimeSeconds > 1f) {
            return
        }

        // Selecionar eixo configurado
        val angularVelocityRadPerSec = when (gyroAxis) {
            GyroAxis.X -> gyroX
            GyroAxis.Y -> gyroY
            GyroAxis.Z -> gyroZ
        }
        lastRawAngularVelocity = angularVelocityRadPerSec

        // Converter de radianos/segundo para graus/segundo
        val angularVelocityDegPerSec = Math.toDegrees(angularVelocityRadPerSec.toDouble()).toFloat()

        // Aplicar sensibilidade
        val adjustedVelocity = sensitivity * applyResponseCurve(angularVelocityDegPerSec)

        // Integrar: angle += angularVelocity * deltaTime
        val deltaAngle = adjustedVelocity * deltaTimeSeconds

        currentAngle += deltaAngle

        // Limitar ângulo ao intervalo configurado
        if (currentAngle < minAngle) {
            currentAngle = minAngle
        } else if (currentAngle > maxAngle) {
            currentAngle = maxAngle
        }
    }

    /**
     * Obtém o ângulo de direção atual em graus.
     *
     * @return ângulo entre minAngle e maxAngle
     */
    fun getCurrentAngle(): Float = currentAngle

    /**
     * Obtém a última velocidade angular bruta (rad/s) lida no eixo configurado,
     * antes da integração. Útil para diagnóstico e para compor pacotes de rede.
     */
    fun getLastRawAngularVelocity(): Float = lastRawAngularVelocity

    /**
     * Recentraliza o ângulo para zero.
     */
    fun recenter() {
        currentAngle = 0f
        lastUpdateTimeMs = System.currentTimeMillis()
    }

    /**
     * Define manualmente o ângulo.
     *
     * @param angle novo valor de ângulo (será limitado ao intervalo)
     */
    fun setAngle(angle: Float) {
        currentAngle = when {
            angle < minAngle -> minAngle
            angle > maxAngle -> maxAngle
            else -> angle
        }
        lastUpdateTimeMs = System.currentTimeMillis()
    }

    /**
     * Verifica se o ângulo está em um dos extremos.
     *
     * @return true se ângulo está em minAngle ou maxAngle
     */
    fun isAtLimit(): Boolean = currentAngle.absoluteValue >= maxAngle.absoluteValue

    /**
     * Obtém o intervalo de ângulos permitidos.
     *
     * @return pair com (minAngle, maxAngle)
     */
    fun getAngleRange(): Pair<Float, Float> = Pair(minAngle, maxAngle)

    /**
     * Obtém informações do estado atual do processador.
     */
    fun getStatus(): String = buildString {
        append("Angle: ${String.format("%.1f", currentAngle)}°\n")
        append("Axis: ${gyroAxis.name}\n")
        append("Sensitivity: ${String.format("%.2f", sensitivity)}x\n")
        append("Range: ${String.format("%.0f", minAngle)}° to ${String.format("%.0f", maxAngle)}°")
    }
}

/**
 * Enum para representar os eixos do giroscópio.
 * Facilita a seleção de diferentes orientações do telefone.
 */
enum class GyroAxis {
    X,  // Rotação frontal/traseira (celular na vertical)
    Y,  // Rotação lateral (celular na horizontal)
    Z   // Rotação em torno do eixo vertical
}
