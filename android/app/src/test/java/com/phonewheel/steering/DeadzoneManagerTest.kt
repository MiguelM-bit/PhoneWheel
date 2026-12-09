package com.phonewheel.steering

import org.junit.Assert.assertEquals
import org.junit.Test

class DeadzoneManagerTest {

    @Test
    fun `angles inside the deadzone become zero`() {
        val manager = DeadzoneManager(deadzoneAngle = 5f)
        assertEquals(0f, manager.apply(0f), 0.0001f)
        assertEquals(0f, manager.apply(4.9f), 0.0001f)
        assertEquals(0f, manager.apply(-4.9f), 0.0001f)
        assertEquals(0f, manager.apply(5f), 0.0001f)
    }

    @Test
    fun `angles outside the deadzone are shifted, not passed through`() {
        val manager = DeadzoneManager(deadzoneAngle = 5f)
        assertEquals(5f, manager.apply(10f), 0.0001f)
        assertEquals(-5f, manager.apply(-10f), 0.0001f)
    }

    @Test
    fun `apply is continuous around the threshold`() {
        val manager = DeadzoneManager(deadzoneAngle = 5f)
        val below = manager.apply(4.999f)
        val above = manager.apply(5.001f)
        assertEquals(0f, below, 0.0001f)
        // 5.001 - 5 = 0.001 (sem salto para o valor cheio de 0.001+5).
        assertEquals(0.001f, above, 0.000001f)
    }

    @Test
    fun `set clamps to the supported range`() {
        val manager = DeadzoneManager()
        manager.set(-1f)
        assertEquals(5f, manager.deadzoneAngle, 0.0001f)
        manager.set(100f)
        assertEquals(5f, manager.deadzoneAngle, 0.0001f)
        manager.set(20f)
        assertEquals(20f, manager.deadzoneAngle, 0.0001f)
    }

    @Test
    fun `reset restores the default`() {
        val manager = DeadzoneManager(deadzoneAngle = 20f)
        manager.reset()
        assertEquals(5f, manager.deadzoneAngle, 0.0001f)
    }
}
