package com.andrerinas.openheadunit.fiorino

import android.app.Application
import android.content.Context
import com.yusufcelik.carplaylab.CarPlaySessionService
import com.yusufcelik.carplaylab.CarPlayWiredPolicy
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class WiredCarPlaySettingTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val projection get() = app.getSharedPreferences("projection-phones", Context.MODE_PRIVATE)

    @Before fun reset() {
        projection.edit().clear().commit()
        app.getSharedPreferences("carplay-lab", Context.MODE_PRIVATE).edit().clear().commit()
        CarPlaySessionService.wiredListener = null
    }

    @Test fun `the USB setting is on by default and persists`() {
        assertTrue(CarPlayWiredPolicy.autoOnUsb(app))
        CarPlayWiredPolicy.setAutoOnUsb(app, false)
        assertFalse(CarPlayWiredPolicy.autoOnUsb(app))
        assertEquals(CarPlayWiredPolicy.Route.DISABLED,
            CarPlayWiredPolicy.route(0x05AC, 0x12A8, CarPlayWiredPolicy.autoOnUsb(app), 25, false))
    }

    @Test fun `re-enumeration while a session is starting is ignored, a later attach starts again`() {
        assertEquals(CarPlayWiredPolicy.Route.ALREADY_RUNNING, CarPlayWiredPolicy.route(0x05AC, 0x12A8, true, 25, true))
        assertEquals(CarPlayWiredPolicy.Route.START, CarPlayWiredPolicy.route(0x05AC, 0x12A8, true, 25, false))
        assertEquals(CarPlayWiredPolicy.Route.UNSUPPORTED_OS, CarPlayWiredPolicy.route(0x05AC, 0x12A8, true, 23, false))
    }

    @Test fun `starting wired takes the receiver and the previous choice comes back`() {
        projection.edit().putString("selected-protocol", "ANDROID_AUTO").commit()
        val events = mutableListOf<Boolean>()
        CarPlaySessionService.wiredListener = { events += it }
        assertTrue(CarPlaySessionService.startWired(app))
        assertEquals("CARPLAY", projection.getString("selected-protocol", null))
        assertEquals(listOf(true), events)
        assertEquals(CarPlaySessionService.CONNECT_WIRED, shadowOf(app).nextStartedService.action)
        CarPlaySessionService.restoreProtocol(app)
        assertEquals("ANDROID_AUTO", projection.getString("selected-protocol", null))
    }

    @Test fun `a wired attach with nothing selected leaves nothing selected afterwards`() {
        CarPlaySessionService.startWired(app)
        CarPlaySessionService.restoreProtocol(app)
        assertFalse(projection.contains("selected-protocol"))
    }
}
