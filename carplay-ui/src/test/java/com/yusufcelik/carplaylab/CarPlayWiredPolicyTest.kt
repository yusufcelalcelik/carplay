package com.yusufcelik.carplaylab

import android.app.Application
import android.content.Context
import com.shilapi.xcertplay.orchestration.CarPlayStatus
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
class CarPlayWiredPolicyTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val apple = 0x05ac
    private fun route(vid: Int = apple, pid: Int = 0x12a8, auto: Boolean = true, sdk: Int = 25, running: Boolean = false,
        interfaces: List<Int> = listOf(6, 255)) = CarPlayWiredPolicy.route(vid, pid, auto, sdk, running, interfaces)

    @Before fun reset() {
        app.getSharedPreferences("projection-phones", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("carplay-lab", Context.MODE_PRIVATE).edit().clear().commit()
        CarPlaySessionService.wiredListener = null
    }

    @Test fun `an Apple device starts wired CarPlay`() = assertEquals(CarPlayWiredPolicy.Route.START, route())
    @Test fun `any Apple product id counts as an iPhone`() = assertEquals(CarPlayWiredPolicy.Route.START, route(pid = 0x1234))
    @Test fun `the USB Bluetooth dongle and Android phones are never routed to CarPlay`() {
        assertEquals(CarPlayWiredPolicy.Route.NOT_IPHONE, route(vid = 0x0a12, pid = 0x0001, interfaces = listOf(224, 224)))
        assertEquals(CarPlayWiredPolicy.Route.NOT_IPHONE, route(vid = 0x18d1, pid = 0x4ee1))
        assertEquals(CarPlayWiredPolicy.Route.NOT_IPHONE, route(vid = 0x04e8, pid = 0x6860))
    }
    @Test fun `an Apple device with neither PTP nor vendor interface is not a phone`() =
        assertEquals(CarPlayWiredPolicy.Route.NOT_IPHONE, route(interfaces = listOf(3, 1)))
    @Test fun `a device that lists no interfaces is still given the benefit of the doubt`() =
        assertEquals(CarPlayWiredPolicy.Route.START, route(interfaces = emptyList()))
    @Test fun `the switch turns it off`() = assertEquals(CarPlayWiredPolicy.Route.DISABLED, route(auto = false))
    @Test fun `re-enumeration during a live session is ignored`() = assertEquals(CarPlayWiredPolicy.Route.ALREADY_RUNNING, route(running = true))
    @Test fun `Android 6 and older are refused`() = assertEquals(CarPlayWiredPolicy.Route.UNSUPPORTED_OS, route(sdk = 23))

    @Test fun `a drop with the iPhone still plugged in is retried`() {
        assertEquals(CarPlayWiredPolicy.Recovery.RETRY, CarPlayWiredPolicy.recovery(iphoneAttached = true, failuresInARow = 1))
        assertEquals(CarPlayWiredPolicy.Recovery.RETRY,
            CarPlayWiredPolicy.recovery(iphoneAttached = true, failuresInARow = CarPlayWiredPolicy.MAX_RECOVERIES))
    }
    @Test fun `an unplugged iPhone ends the session`() =
        assertEquals(CarPlayWiredPolicy.Recovery.GIVE_UP, CarPlayWiredPolicy.recovery(iphoneAttached = false, failuresInARow = 1))
    @Test fun `too many drops in a row stop the retries until the next plug-in`() =
        assertEquals(CarPlayWiredPolicy.Recovery.GIVE_UP,
            CarPlayWiredPolicy.recovery(iphoneAttached = true, failuresInARow = CarPlayWiredPolicy.MAX_RECOVERIES + 1))
    @Test fun `the retry wait backs off to fifteen seconds`() {
        assertEquals(listOf(1_000L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L, 15_000L),
            listOf(0, 1, 2, 3, 4, 5, 6, 50).map(CarPlayWiredPolicy::recoveryDelayMillis))
    }
    @Test fun `the whole retry budget stays under two minutes`() {
        val total = (1..CarPlayWiredPolicy.MAX_RECOVERIES).sumOf(CarPlayWiredPolicy::recoveryDelayMillis)
        assertTrue("total=$total", total < 120_000L)
    }
    @Test fun `the control session ending is logged for wired`() =
        assertNotNull(CarPlayWiredPolicy.describe(CarPlayStatus.ControlEnded))

    @Test fun `the setting is on by default and persists`() {
        assertTrue(CarPlayWiredPolicy.autoOnUsb(app))
        CarPlayWiredPolicy.setAutoOnUsb(app, false)
        assertFalse(CarPlayWiredPolicy.autoOnUsb(app))
        CarPlayWiredPolicy.setAutoOnUsb(app, true)
        assertTrue(CarPlayWiredPolicy.autoOnUsb(app))
    }

    @Test fun `every wired stage has a log line and failures are marked`() {
        listOf(CarPlayStatus.DiscoveringIphone, CarPlayStatus.RequestingIphonePermission, CarPlayStatus.OpeningDataPaths,
            CarPlayStatus.Pairing, CarPlayStatus.ConnectingControl, CarPlayStatus.RunningControl, CarPlayStatus.MfiReady)
            .forEach { assertNotNull(it.toString(), CarPlayWiredPolicy.describe(it)) }
        assertTrue(CarPlayWiredPolicy.describe(CarPlayStatus.Failed("kötü"))!!.contains("HATA"))
        assertNull(CarPlayWiredPolicy.describe(CarPlayStatus.RunningWireless))
    }

    @Test fun `starting wired takes the receiver and the previous choice comes back`() {
        val projection = app.getSharedPreferences("projection-phones", Context.MODE_PRIVATE)
        projection.edit().putString("selected-protocol", "ANDROID_AUTO").commit()
        val events = mutableListOf<Boolean>()
        CarPlaySessionService.wiredListener = { events += it }
        assertTrue(CarPlaySessionService.startWired(app))
        assertEquals("CARPLAY", projection.getString("selected-protocol", null))
        assertEquals(listOf(true), events)
        val started = shadowOf(app).nextStartedService
        assertEquals(CarPlaySessionService.CONNECT_WIRED, started.action)
        CarPlaySessionService.restoreProtocol(app)
        assertEquals("ANDROID_AUTO", projection.getString("selected-protocol", null))
    }

    @Test fun `a wired attach with nothing selected leaves nothing selected afterwards`() {
        val projection = app.getSharedPreferences("projection-phones", Context.MODE_PRIVATE)
        CarPlaySessionService.startWired(app)
        CarPlaySessionService.restoreProtocol(app)
        assertFalse(projection.contains("selected-protocol"))
    }
}
