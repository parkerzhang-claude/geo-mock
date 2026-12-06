package io.geosync.mock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NmeaParserTest {
    // Demo lines for the default point: Changi Airport reference point 1.35921, 103.98933
    // (Singapore AIP, AD 2 WSSS, rounded to 5 decimals). Same shape as a real GGA/RMC pair.
    private val gga = "\$GPGGA,162514.00,0121.55260,N,10359.35980,E,1,,,,M,,M,,*78"
    private val rmc = "\$GPRMC,162514.00,A,0121.55260,N,10359.35980,E,0.00,,031226,,,A*4E"

    @Test fun gga() {
        val f = NmeaParser.parse(gga)!!
        assertEquals(1.35921, f.lat, 1e-6); assertEquals(103.98933, f.lon, 1e-6); assertNull(f.altitude)
    }

    @Test fun rmc() {
        val f = NmeaParser.parse(rmc)!!
        assertEquals(1.35921, f.lat, 1e-6); assertEquals(103.98933, f.lon, 1e-6)
        assertEquals(0f, f.speedMps!!, 1e-6f); assertNull(f.bearing)
    }

    @Test fun southWest() {
        assertEquals(-33.5, NmeaParser.coord("3330.000", "S"), 1e-9)
        assertEquals(-151.25, NmeaParser.coord("15115.000", "W"), 1e-9)
    }

    @Test fun rejects() {
        assertNull(NmeaParser.parse(gga.replace("*78", "*00")))             // bad checksum
        assertNull(NmeaParser.parse(gga.substringBefore('*')))              // no checksum
        assertNull(NmeaParser.parse("garbage")); assertNull(NmeaParser.parse(null))
        assertNotNull(NmeaParser.parse("  $gga\r\n"))                       // whitespace tolerated
    }

    // 0.3: the proprietary preset lines the demo server announces (see demo/nmea_demo_server.py).
    @Test fun presetLines() {
        assertEquals(Preset("jewel", "Jewel Changi Airport"), NmeaParser.preset("\$PGEOP,jewel,Jewel Changi Airport*04"))
        assertEquals("jewel", NmeaParser.selected("\$PGEOS,jewel*13"))
        assertNull(NmeaParser.preset("\$PGEOP,jewel,Jewel Changi Airport*05"))   // bad checksum
        assertNull(NmeaParser.selected("\$PGEOP,jewel,Jewel Changi Airport*04"))
        assertNull(NmeaParser.parse("\$PGEOS,jewel*13"))                          // not a fix
        assertNull(NmeaParser.preset(gga))
    }
}
