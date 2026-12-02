package dev.voltra

import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CsvExport {
    const val HEADER =
        "timestamp_ms,level_percent,plugged,charging,charge_counter_uAh,temperature_c,device_interactive,plug_type,current_ua,voltage_mv"

    const val SESSIONS_HEADER =
        "start_ms,end_ms,duration_min,type,start_level_percent,end_level_percent,sample_count,peak_temperature_c,estimated_capacity_mah"

    fun fileName(nowMs: Long = System.currentTimeMillis()): String = "voltra-history-${date(nowMs)}.csv"

    fun sessionsFileName(nowMs: Long = System.currentTimeMillis()): String = "voltra-sessions-${date(nowMs)}.csv"

    private fun date(nowMs: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    fun formatRow(sample: Observation): String = buildString {
        append(sample.time).append(',')
        append(sample.level).append(',')
        append(sample.plugged).append(',')
        append(sample.charging).append(',')
        sample.counter?.let { append(it) }
        append(',')
        sample.temperature?.let { append(it) }
        append(',')
        sample.screenOn?.let { append(it) }
        append(',')
        sample.plugType?.let { append(it) }
        append(',')
        sample.currentMicroamps?.let { append(it) }
        append(',')
        sample.voltageMv?.let { append(it) }
    }

    fun write(writer: Writer, observations: List<Observation>) {
        writer.append(HEADER).append('\n')
        observations.forEach { sample ->
            writer.append(formatRow(sample)).append('\n')
        }
    }

    fun formatSessionRow(session: BatterySession): String = buildString {
        append(session.start.time).append(',')
        append(session.end.time).append(',')
        append(String.format(Locale.US, "%.1f", (session.end.time - session.start.time) / 60_000.0)).append(',')
        append(
            when {
                session.charging -> "charging"
                session.start.plugged -> "plugged"
                else -> "discharging"
            },
        ).append(',')
        append(session.start.level).append(',')
        append(session.end.level).append(',')
        append(session.sampleCount).append(',')
        session.peakTemperature?.let { append(it) }
        append(',')
        session.capacity?.let { append(it) }
    }

    fun writeSessions(writer: Writer, sessions: List<BatterySession>) {
        writer.append(SESSIONS_HEADER).append('\n')
        sessions.forEach { session ->
            writer.append(formatSessionRow(session)).append('\n')
        }
    }
}
