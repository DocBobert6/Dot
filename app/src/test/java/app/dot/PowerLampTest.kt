package app.dot

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The power-light status lamp precedence (settled 2026-12-24):
 * teal charging > orange low-in-game > green in game > red standby.
 */
class PowerLampTest {

    @Test
    fun chargingWinsOverEverything() {
        assertEquals(
            PowerLampState.CHARGING,
            PowerLamp.resolve(charging = true, batteryPercent = 5, gameRunning = true),
        )
        assertEquals(
            PowerLampState.CHARGING,
            PowerLamp.resolve(charging = true, batteryPercent = 90, gameRunning = false),
        )
    }

    @Test
    fun lowBatteryWarnsOnlyInGame() {
        assertEquals(
            PowerLampState.LOW_BATTERY,
            PowerLamp.resolve(charging = false, batteryPercent = 15, gameRunning = true),
        )
        assertEquals(
            PowerLampState.STANDBY,
            PowerLamp.resolve(charging = false, batteryPercent = 15, gameRunning = false),
        )
    }

    @Test
    fun inGameGreenAndStandbyRed() {
        assertEquals(
            PowerLampState.IN_GAME,
            PowerLamp.resolve(charging = false, batteryPercent = 16, gameRunning = true),
        )
        assertEquals(
            PowerLampState.IN_GAME,
            PowerLamp.resolve(charging = false, batteryPercent = null, gameRunning = true),
        )
        assertEquals(
            PowerLampState.STANDBY,
            PowerLamp.resolve(charging = false, batteryPercent = 80, gameRunning = false),
        )
    }
}
