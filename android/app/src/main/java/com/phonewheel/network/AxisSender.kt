package com.phonewheel.network

import com.phonewheel.connection.ConnectionManager
import com.phonewheel.model.AxisPacket
import com.phonewheel.model.StickAxis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Camada responsável por gerar eventos de eixo analógico e enviá-los pela
 * conexão UDP existente, via [ConnectionManager] (mesmo socket usado por
 * botões e steering — nenhuma conexão nova é criada).
 *
 * Responsabilidades:
 * - Expor `send(axis, value)` com valores normalizados em [-1.0, +1.0];
 * - Evitar envios redundantes usando [AxisValueFilter] (threshold 0.01);
 * - Enviar o estado centralizado ([sendCenter]) ao soltar o analógico;
 * - [reset] limpa o filtro (usado ao desconectar).
 *
 * O estado do filtro é acessado apenas pela thread da UI (eventos de toque),
 * portanto não há concorrência nesse estado.
 */
class AxisSender(
    private val connectionManager: ConnectionManager,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) {

    private val filter = AxisValueFilter()

    /**
     * Último valor enviado ao eixo esquerdo X (normalizado em [-1.0, +1.0]).
     *
     * Espelho usado pelo keep-alive de steering (ver ConnectionActivity):
     * o servidor trata "steering" e "left_x" como o mesmo eixo no backend
     * Xbox 360 (LeftThumbX) e como eixos distintos no vJoy (Z e X). Enviar um
     * ângulo congelado nesse keep-alive sobrescreveria o valor do volante/analog.
     * O espelho garante que os dois caminhos carreguem sempre o mesmo número.
     */
    @Volatile
    var lastLeftXValue: Float = 0f
        private set

    /**
     * Envia o valor [value] (normalizado em [-1.0, +1.0]) para o eixo [axis],
     * somente se a mudança for relevante segundo o [AxisValueFilter].
     */
    fun send(axis: StickAxis, value: Float) {
        val clamped = value.coerceIn(-1f, 1f)
        if (axis == StickAxis.LeftStickX) {
            lastLeftXValue = clamped
        }
        if (!filter.shouldSend(axis.protocolName, clamped)) return
        sendPacket(AxisPacket(axis = axis.protocolName, value = clamped))
    }

    /**
     * Envia o estado centralizado (X = 0, Y = 0) para o eixo [axis].
     * Usado ao soltar o analógico.
     */
    fun sendCenter(axis: StickAxis) {
        if (axis == StickAxis.LeftStickX) {
            lastLeftXValue = 0f
        }
        filter.reset()
        sendPacket(AxisPacket(axis = axis.protocolName, value = 0f))
    }

    /**
     * Limpa o estado do filtro. Deve ser chamado ao desconectar para que o
     * próximo uso não seja suprimido por valores antigos.
     */
    fun reset() {
        filter.reset()
        lastLeftXValue = 0f
    }

    private fun sendPacket(packet: AxisPacket) {
        scope.launch {
                connectionManager.sendAxisPacket(packet)
        }
    }
}