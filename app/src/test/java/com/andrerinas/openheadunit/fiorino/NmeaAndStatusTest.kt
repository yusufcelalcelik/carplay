package com.andrerinas.openheadunit.fiorino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NmeaAndStatusTest {
    @Test fun `rmc speed is converted from knots`() {
        assertEquals(41.48f, NmeaRmc.parseSpeedKmh("\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A")!!, 0.05f)
    }

    @Test fun `rmc without checksum is accepted`() {
        assertEquals(41.48f, NmeaRmc.parseSpeedKmh("\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W")!!, 0.05f)
    }

    @Test fun `bad checksum void fix empty speed and other sentences are rejected`() {
        assertNull(NmeaRmc.parseSpeedKmh("\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*00"))
        assertNull(NmeaRmc.parseSpeedKmh("\$GNRMC,123519,V,,,,,,,230394,,*2D"))
        assertNull(NmeaRmc.parseSpeedKmh("\$GNRMC,123519,A,4807.038,N,01131.000,E,,084.4,230394,003.1,W*5E"))
        assertNull(NmeaRmc.parseSpeedKmh("\$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47"))
        assertNull(NmeaRmc.parseSpeedKmh(""))
        assertNull(NmeaRmc.parseSpeedKmh(null))
    }

    @Test fun `gps condition reflects permission provider and fix age`() {
        assertEquals(GpsCondition.INACTIVE, GpsConditionPolicy.of(false, true, true, null))
        assertEquals(GpsCondition.NO_PERMISSION, GpsConditionPolicy.of(true, false, true, null))
        assertEquals(GpsCondition.OFF, GpsConditionPolicy.of(true, true, false, 100))
        assertEquals(GpsCondition.NO_SIGNAL, GpsConditionPolicy.of(true, true, true, null))
        assertEquals(GpsCondition.NO_SIGNAL, GpsConditionPolicy.of(true, true, true, 6000))
        assertEquals(GpsCondition.FIX, GpsConditionPolicy.of(true, true, true, 900))
    }

    @Test fun `status line prefers real receiver state over a generic none`() {
        assertEquals(SpeedStatusKind.ACTIVE, SpeedStatusPolicy.of(SpeedAvailability.ACTIVE, GpsCondition.NO_SIGNAL))
        assertEquals(SpeedStatusKind.NO_SIGNAL, SpeedStatusPolicy.of(SpeedAvailability.NONE, GpsCondition.NO_SIGNAL))
        assertEquals(SpeedStatusKind.GPS_OFF, SpeedStatusPolicy.of(SpeedAvailability.WAITING, GpsCondition.OFF))
        assertEquals(SpeedStatusKind.NO_PERMISSION, SpeedStatusPolicy.of(SpeedAvailability.WAITING, GpsCondition.NO_PERMISSION))
        assertEquals(SpeedStatusKind.FIX_NO_SPEED, SpeedStatusPolicy.of(SpeedAvailability.WAITING, GpsCondition.FIX))
        assertEquals(SpeedStatusKind.NO_SOURCE, SpeedStatusPolicy.of(SpeedAvailability.NONE, GpsCondition.INACTIVE))
        assertEquals(SpeedStatusKind.WAITING, SpeedStatusPolicy.of(SpeedAvailability.WAITING, GpsCondition.INACTIVE))
    }

    @Test fun `nmea ranks below gps doppler but above derived`() {
        val gps = SpeedSample(50f, 1000, SpeedSource.GPS)
        val nmea = SpeedSample(51f, 1000, SpeedSource.NMEA)
        val derived = SpeedSample(52f, 1000, SpeedSource.GPS_DERIVED)
        assertEquals(SpeedSource.GPS, SpeedSelection.pick(listOf(derived, nmea, gps), 2000)!!.source)
        assertEquals(SpeedSource.NMEA, SpeedSelection.pick(listOf(derived, nmea), 2000)!!.source)
    }
}
