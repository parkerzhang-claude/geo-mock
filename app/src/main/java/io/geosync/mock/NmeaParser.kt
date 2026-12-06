package io.geosync.mock

/** Minimal NMEA 0183 GGA/RMC parser. Returns null for anything that is not a valid fix. */
object NmeaParser {
    data class Fix(
        val lat: Double,
        val lon: Double,
        val altitude: Double? = null,   // GGA only
        val speedMps: Float? = null,    // RMC only
        val bearing: Float? = null,     // RMC only
    )

    fun parse(raw: String?): Fix? {
        val line = raw?.trim() ?: return null
        if (!line.startsWith("$") || !checksumOk(line)) return null
        val f = line.substring(1, line.indexOf('*')).split(",")
        if (f[0].length < 5) return null
        return try {
            when (f[0].substring(2)) {
                "GGA" -> if (f.size < 10 || f[6].isEmpty() || f[6] == "0") null       // quality 0 = invalid
                         else Fix(coord(f[2], f[3]), coord(f[4], f[5]), altitude = f[9].toDoubleOrNull())
                "RMC" -> if (f.size < 9 || f[2] != "A") null                            // V = void
                         else Fix(coord(f[3], f[4]), coord(f[5], f[6]),
                                  speedMps = f[7].toDoubleOrNull()?.let { (it * 0.514444).toFloat() },
                                  bearing = f[8].toFloatOrNull())
                else -> null
            }
        } catch (e: NumberFormatException) { null } catch (e: IndexOutOfBoundsException) { null }
    }

    /** 0.3: server preset list line `$PGEOP,<id>,<name>*CS` -> Preset, else null. */
    fun preset(raw: String?): Preset? {
        val body = proprietary(raw, "PGEOP") ?: return null
        val f = body.split(",", limit = 3)
        return if (f.size == 3 && f[1].isNotEmpty() && f[2].isNotEmpty()) Preset(f[1], f[2]) else null
    }

    /** 0.3: server "selection in effect" line `$PGEOS,<id>*CS` -> id, else null. */
    fun selected(raw: String?): String? {
        val f = (proprietary(raw, "PGEOS") ?: return null).split(",")
        return if (f.size == 2 && f[1].isNotEmpty()) f[1] else null
    }

    private fun proprietary(raw: String?, tag: String): String? {
        val line = raw?.trim() ?: return null
        if (!line.startsWith("\$$tag,") || !checksumOk(line)) return null
        return line.substring(1, line.indexOf('*'))
    }

    fun checksumOk(line: String): Boolean {
        val star = line.indexOf('*')
        if (star < 0 || star + 3 > line.length) return false                          // checksum required
        var sum = 0
        for (i in 1 until star) sum = sum xor line[i].code
        return line.substring(star + 1, star + 3).toIntOrNull(16) == sum
    }

    /** ddmm.mmmm / dddmm.mmmm + hemisphere -> signed decimal degrees. */
    fun coord(v: String, hemi: String): Double {
        if (v.isEmpty() || hemi.isEmpty()) throw NumberFormatException("empty coord")
        val dot = v.indexOf('.').let { if (it < 0) v.length else it }
        val degLen = dot - 2
        val deg = v.substring(0, degLen).toInt() + v.substring(degLen).toDouble() / 60.0
        return if (hemi == "S" || hemi == "W") -deg else deg
    }
}
