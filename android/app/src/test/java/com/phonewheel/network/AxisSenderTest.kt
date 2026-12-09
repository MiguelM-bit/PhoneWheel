package com.phonewheel.network

import com.phonewheel.connection.ConnectionManager
import com.phonewheel.model.StickAxis
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Testa o espelho de "left_x" do [AxisSender].
 *
 * O keep-alive de steering da Connection Screen lê esse espelho para que os
 * pacotes "steering" e "left_x" carreguem sempre o mesmo valor — caso
 * contrário o servidor sobrescreve o eixo do volante 20× por segundo.
 */
class AxisSenderTest {

    private class DisconnectedConnectionManager : ConnectionManager() {
        override fun isConnected(): Boolean = false
    }

    private fun sender() = AxisSender(DisconnectedConnectionManager())

    @Test
    fun `mirror starts at center`() {
        assertEquals(0f, sender().lastLeftXValue, 0.0001f)
    }

    @Test
    fun `mirror tracks left x sends`() {
        val sender = sender()
        sender.send(StickAxis.LeftStickX, 0.75f)
        assertEquals(0.75f, sender.lastLeftXValue, 0.0001f)
    }

    @Test
    fun `mirror is clamped to the normalized range`() {
        val sender = sender()
        sender.send(StickAxis.LeftStickX, 5f)
        assertEquals(1f, sender.lastLeftXValue, 0.0001f)
        sender.send(StickAxis.LeftStickX, -5f)
        assertEquals(-1f, sender.lastLeftXValue, 0.0001f)
    }

    @Test
    fun `mirror ignores other axes`() {
        val sender = sender()
        sender.send(StickAxis.LeftStickX, 0.5f)
        sender.send(StickAxis.LeftStickY, -1f)
        sender.send(StickAxis.RightStickX, 1f)
        sender.send(StickAxis.RightStickY, -1f)
        assertEquals(0.5f, sender.lastLeftXValue, 0.0001f)
    }

    @Test
    fun `mirror is updated even when the filter suppresses the packet`() {
        val sender = sender()
        sender.send(StickAxis.LeftStickX, 0.10f)
        // Diferença menor que o threshold do AxisValueFilter: o pacote não sai,
        // mas o espelho continua fiel ao último valor pedido.
        sender.send(StickAxis.LeftStickX, 0.105f)
        assertEquals(0.105f, sender.lastLeftXValue, 0.0001f)
    }

    @Test
    fun `centering the left x axis recenters the mirror`() {
        val sender = sender()
        sender.send(StickAxis.LeftStickX, -0.9f)
        sender.sendCenter(StickAxis.LeftStickX)
        assertEquals(0f, sender.lastLeftXValue, 0.0001f)
    }

    @Test
    fun `reset recenters the mirror`() {
        val sender = sender()
        sender.send(StickAxis.LeftStickX, 0.33f)
        sender.reset()
        assertEquals(0f, sender.lastLeftXValue, 0.0001f)
    }
}
