package io.github.erdtsieck.airlan.data

import io.github.erdtsieck.airlan.discovery.LocalAddress
import io.github.erdtsieck.airlan.discovery.contains
import io.github.erdtsieck.airlan.discovery.network
import io.github.erdtsieck.airlan.wfrac.AccountFormat
import io.github.erdtsieck.airlan.wfrac.AirconState
import io.github.erdtsieck.airlan.wfrac.RequestTrace
import io.github.erdtsieck.airlan.wfrac.Writer
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

/**
 * A plain-text report about one unit for the user to send to the developer: app and Android
 * version, the module's firmware and transport, the network the phone is on, the schedule,
 * and the last requests with their outcome.
 * Nothing that identifies the user goes in: no names, addresses only by their last number,
 * the MAC only by its last four digits.
 */
object Diagnostics {
    /** A request that waited at least this long for its turn says so. */
    private const val QUEUE_NOTE_MS = 1500L

    private val IPV4 = Regex("""\b\d{1,3}\.\d{1,3}\.\d{1,3}\.(\d{1,3})\b""")

    /** An IPv4 address keeps only its last number: 192.168.1.23 becomes x.x.x.23. */
    fun maskAddresses(text: String) = IPV4.replace(text) { "x.x.x." + it.groupValues[1] }

    fun report(
        appVersion: String,
        androidVersion: String,
        unit: StoredUnit,
        state: AirconState?,
        trace: RequestTrace?,
        /** The phone's Wi-Fi and Ethernet addresses. */
        network: List<LocalAddress>,
        zone: ZoneId,
        nowMs: Long,
    ): String = buildString {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        appendLine("AirLAN diagnostics, ${time.format(Date(nowMs))}")
        appendLine("App $appVersion, Android $androidVersion")
        appendLine()
        if (unit.demo) {
            appendLine("Unit: demo (simulated)")
        } else {
            appendLine("Unit: ...${unit.airconId.takeLast(4)} at ${maskAddresses(unit.host)}, transport ${unit.scheme?.name?.lowercase() ?: "unknown"}")
            val m = trace?.module
            appendLine("Module: firmType ${m?.firmType ?: "?"}, wireless ${m?.wireless ?: "?"}, mcu ${m?.mcu ?: "?"}, accounts ${m?.accounts ?: "?"}")
            appendLine("Command format: ${trace?.format ?: "?"}")
            appendLine(
                "Writes as: " + when {
                    trace?.format == AccountFormat.V2 -> "the unit's shared account"
                    unit.writer == Writer.CLOUD -> "the cloud operator (all account slots taken)"
                    else -> "AirLAN's account"
                },
            )
        }
        if (!unit.demo) appendLine(networkLine(unit, network))
        appendLine(scheduleLine(unit.schedule, zone))
        appendLine("Model group: ${state?.modelNrRaw ?: unit.modelNrRaw ?: "?"}, left/right vane reported: ${unit.reportsVaneLR}")
        appendLine("Silent operation: " + if (!unit.hasSilent) "not supported" else when (unit.silent) { true -> "on"; false -> "off"; null -> "not read" })
        if (state != null) {
            appendLine(
                "State: power ${if (state.power) "on" else "off"}, mode ${state.mode?.name?.lowercase() ?: "unknown"}, " +
                    "set ${state.presetTemp}, fan ${state.airFlow}, up/down ${state.windUD}, left/right ${state.windLR}, " +
                    "3D ${state.entrust}, error ${state.errorCode ?: "none"}",
            )
        } else {
            appendLine("State: not read")
        }
        val entries = trace?.entries().orEmpty()
        appendLine()
        appendLine("Last ${entries.size} requests:")
        val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        for (e in entries) {
            val outcome = when {
                e.result != null -> "result ${e.result}"
                else -> maskAddresses(e.error ?: "no answer")
            }
            val queued = if (e.waitedMs >= QUEUE_NOTE_MS) ", queued ${e.waitedMs} ms" else ""
            appendLine("${clock.format(Date(e.atMs))} ${e.command} ${e.durationMs} ms$queued $outcome")
        }
        val answered = entries.filter { it.result != null }
        if (answered.isNotEmpty()) {
            appendLine("Average answer time: ${answered.map { it.durationMs }.average().toLong()} ms, " +
                "failures: ${entries.count { it.result != 0 }} of ${entries.size}")
        }
        val notes = trace?.notes().orEmpty()
        if (notes.isNotEmpty()) {
            appendLine()
            appendLine("Events:")
            for (n in notes) appendLine("${clock.format(Date(n.atMs))} ${maskAddresses(n.text)}")
        }
    }

    /** Which network the phone is on, and whether the unit's address lies in it (see [Repository.onUnitNetwork]). */
    private fun networkLine(unit: StoredUnit, network: List<LocalAddress>): String {
        if (network.isEmpty()) return "Network: no Wi-Fi or Ethernet"
        val inside = network.any { it.contains(unit.host) }
        return "Network: ${network.joinToString { maskAddresses(it.network) }}, unit ${if (inside) "inside" else "outside"} it"
    }

    private fun scheduleLine(s: Schedule, zone: ZoneId): String {
        if (s.rules.isEmpty()) return "Schedule: none"
        val time = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ROOT).withZone(zone)
        fun at(ms: Long) = time.format(Instant.ofEpochMilli(ms))
        val parts = mutableListOf("${s.rules.size} rules, ${s.rules.count { it.enabled }} enabled")
        s.pausedUntil?.let { parts += "paused until $it" }
        s.run?.let { r ->
            val action = s.rules.firstOrNull { it.id == r.ruleId }?.action?.key ?: "?"
            parts += "next $action ${at(r.at)}" + if (r.failedAttempts > 0) ", ${r.failedAttempts} failed attempts" + (if (r.failedAtHome) " (on its network)" else "") else ""
        }
        s.last?.let { o -> parts += "last ${o.action.key} ${at(o.at)} " + (o.doneAt?.let { "done ${at(it)}" } ?: "not done") }
        return "Schedule: " + parts.joinToString("; ")
    }
}
