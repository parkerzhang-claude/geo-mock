package io.geosync.mock

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.OutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * 0.3 test-run log (Claude 2026-12-04 +08): CSV in Download/GeoMock/, written only while a test run is active.
 * Public Downloads via MediaStore: no storage permission, visible in Files, `adb pull /sdcard/Download/GeoMock/`.
 */
object TestLog {
    private var out: OutputStream? = null
    @Volatile var active = false; private set
    private const val HEADER = "time,run_id,round,step,expected_preset,server_preset,lat,lon,phase,reconnects,event\n"

    /** Returns the display path, or null when the file cannot be created (error logged; run continues without log). */
    @Synchronized fun open(ctx: Context, runId: String): String? {
        close()
        val name = "testlog-$runId.csv"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GeoMock")
        }
        return try {
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            out = ctx.contentResolver.openOutputStream(uri, "wa")
            out!!.write(HEADER.toByteArray()); out!!.flush()
            active = true
            "Download/GeoMock/$name"
        } catch (e: Exception) {
            GLog.e("test log open failed", e); out = null; null
        }
    }

    @Synchronized fun row(st: SyncState, event: String) {
        val o = out ?: return
        val t = st.test
        val cells = listOf(
            OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            t?.runId ?: "", t?.round?.toString() ?: "", t?.step?.toString() ?: "", t?.presetId ?: "",
            st.serverPreset ?: "", st.lat?.let { "%.7f".format(it) } ?: "", st.lon?.let { "%.7f".format(it) } ?: "",
            st.phase.name, st.reconnects.toString(), event,
        )
        try {
            o.write((cells.joinToString(",") { csv(it) } + "\n").toByteArray()); o.flush()
        } catch (e: Exception) { GLog.e("test log write failed", e); close() }
    }

    @Synchronized fun close() {
        active = false
        try { out?.close() } catch (e: Exception) { GLog.e("test log close", e) }
        out = null
    }

    private fun csv(v: String) = if (v.any { it == ',' || it == '"' || it == '\n' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
}
