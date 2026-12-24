package io.github.erdtsieck.airlan.wfrac

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

const val WFRAC_PORT = 51443

/**
 * Talks to one module. The module handles one connection at a time and wants about a
 * second between requests, so requests are serialised and spaced out.
 *
 * The scheme is discovered on first contact and exposed as [scheme] (and the HTTPS
 * certificate pin as [certificatePin]) so the caller can persist them. A known scheme is
 * only given up when the unit answers in the other protocol ([WrongProtocolException]); a
 * unit that is out of reach, slow or busy keeps it. Trying the other scheme then would send
 * a TLS handshake to a plain-HTTP module (or the reverse), which occupies the module's one
 * connection for nothing and doubles the time each failed request takes.
 *
 * Which [AccountFormat] the write commands take follows from the firmware each getAirconStat
 * reports, so a unit that is updated while the app runs is noticed at the next read.
 */
class WfRacClient(
    val host: String,
    private val deviceId: String,
    override var scheme: Scheme? = null,
    override var certificatePin: String? = null,
    private val port: Int = WFRAC_PORT,
    private val minIntervalMs: Long = 1100,
    private val connectTimeoutMs: Int = 6000,
    /** Generous: a unit with a weak Wi-Fi signal can take several seconds to answer. */
    private val readTimeoutMs: Int = 10_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val operatorId: String = AIRLAN_OPERATOR_ID,
    /** Where requests are recorded for a diagnostics report; shared across clients of one unit. */
    val trace: RequestTrace = RequestTrace(),
) : AirconClient {
    private val mutex = Mutex()
    private var lastRequestAt = 0L

    /** The `expires` our own last write set, per unit: a lock we hold does not keep us out. */
    private val ownLockUntil = ConcurrentHashMap<String, Long>()

    /** What decides a unit's command format. */
    private data class Firmware(val modelNrRaw: Int, val wireless: String?, val mcu: String?)

    /**
     * What the last read told about a unit. [proven] is the format the unit took a
     * registration in after refusing the one [AccountFormat.of] gives; it holds for as long as
     * the firmware stays the same.
     */
    private data class Module(val firmware: Firmware, val remoteList: List<String>, val proven: AccountFormat? = null) {
        val format get() = proven ?: AccountFormat.of(firmware.modelNrRaw, firmware.wireless, firmware.mcu)
    }

    private val modules = ConcurrentHashMap<String, Module>()

    private fun nowS() = now() / 1000

    private suspend fun module(airconId: String): Module = modules[airconId] ?: run {
        getStatus(airconId)
        modules.getValue(airconId)
    }

    private fun remember(airconId: String, module: Module) {
        val before = modules.put(airconId, module)
        trace.format = module.format
        if (before != null && before.format != module.format) trace.note("commands now go out as ${module.format}")
    }

    private fun send(scheme: Scheme, command: String, payload: String): JSONObject {
        val response = post(scheme, host, port, "/beaver/command/$command", payload, connectTimeoutMs, readTimeoutMs, certificatePin)
        response.certificatePin?.let { certificatePin = it }
        return try {
            JSONObject(response.body)
        } catch (e: Exception) {
            throw WfRacException(WfRacException.BAD_RESPONSE, "unexpected reply (HTTP ${response.status}): ${response.body.take(80)}")
        }
    }

    private fun sendDiscovering(command: String, payload: String): JSONObject {
        val known = scheme
        if (known != null) {
            try {
                return send(known, command, payload)
            } catch (e: WrongProtocolException) {
                // The unit speaks the other protocol now (a firmware update): find out which.
                scheme = null
                trace.note("answered in another protocol than ${known.name.lowercase()}: detecting it again")
            }
        }
        var lastError: Exception? = null
        val candidates = if (known == null) Scheme.entries else Scheme.entries.sortedBy { it == known }
        for (candidate in candidates) {
            try {
                return send(candidate, command, payload).also { scheme = candidate }
            } catch (e: UnitUnreachableException) {
                throw e // Nothing listens: the other protocol would not be heard either.
            } catch (e: NoAnswerException) {
                throw e // Connected, but slow or busy: says nothing about the protocol.
            } catch (e: IOException) {
                lastError = e
            } catch (e: WfRacException) {
                lastError = e
            }
        }
        throw lastError!!
    }

    suspend fun request(
        command: String,
        contents: Map<String, Any>?,
        asOperator: String = operatorId,
        format: AccountFormat = AccountFormat.V1,
    ): JSONObject {
        val queued = System.currentTimeMillis()
        return mutex.withLock { requestLocked(command, contents, asOperator, format, queued) }
    }

    private suspend fun requestLocked(
        command: String,
        contents: Map<String, Any>?,
        asOperator: String,
        format: AccountFormat,
        queued: Long,
    ): JSONObject {
        val wait = lastRequestAt + minIntervalMs - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        val started = System.currentTimeMillis()
        var result: Int? = null
        var error: String? = null
        return try {
            val payload = buildMap {
                put("apiVer", format.apiVer)
                put("command", command)
                put("deviceId", deviceId)
                put("operatorId", asOperator)
                // The module has no clock of its own and takes this as the time.
                put("timestamp", nowS())
                if (contents != null) put("contents", contents)
                // 0: from the local network, 1: through the cloud.
                if (format == AccountFormat.V2 && command == "setAirconStat") put("opemode", 0)
            }
            val body = withContext(Dispatchers.IO) { sendDiscovering(command, JsonWriter.write(payload)) }
            val code = body.optInt("result", -1)
            result = code
            if (code != 0) throw WfRacException(WfRacException.UNIT_REFUSED, "unit refused $command (result $code)", code)
            body.optJSONObject("contents") ?: JSONObject()
        } catch (e: Exception) {
            if (result == null) error = describe(e)
            throw e
        } finally {
            lastRequestAt = System.currentTimeMillis()
            trace.add(RequestTrace.Entry(started, command, lastRequestAt - started, result, error, waitedMs = started - queued))
        }
    }

    /** What went wrong, in a few words for the diagnostics report. */
    private fun describe(e: Exception): String = when (e) {
        is UnitUnreachableException -> "unreachable (${e.reason})"
        is NoAnswerException -> "connected, no answer within ${e.afterMs / 1000} s"
        is WrongProtocolException -> "other protocol: ${e.message}"
        is WfRacException -> "${e.code}: ${e.message?.take(80)}"
        else -> e.javaClass.simpleName + (e.message?.let { ": " + it.take(80) } ?: "")
    }

    suspend fun getDeviceInfo(): String = request("getDeviceInfo", emptyMap()).getString("airconId")

    override suspend fun getStatus(airconId: String): UnitStatus {
        val contents = request("getAirconStat", mapOf("airconId" to airconId))
        val state = Codec.decode(contents.getString("airconStat"))
        val accounts = if (contents.has("numOfAccount")) contents.optInt("numOfAccount") else null
        val module = RequestTrace.Module(
            firmType = contents.optString("firmType").ifEmpty { null },
            wireless = contents.optJSONObject("wireless")?.optString("firmVer")?.ifEmpty { null },
            mcu = contents.optJSONObject("mcu")?.optString("firmVer")?.ifEmpty { null },
            accounts = accounts,
        )
        trace.module = module
        val firmware = Firmware(state.modelNrRaw, module.wireless, module.mcu)
        val remoteList = contents.optJSONArray("remoteList")?.let { list -> (0 until list.length()).map { list.optString(it) } }.orEmpty()
        remember(airconId, Module(firmware, remoteList, modules[airconId]?.takeIf { it.firmware == firmware }?.proven))
        return UnitStatus(
            state,
            lockedForS = lockedForS(airconId, contents),
            accounts = accounts,
            format = modules.getValue(airconId).format,
        )
    }

    /**
     * `expires` is when the last writer's lock lapses, on the module's clock, which every
     * request sets from its timestamp; so it compares with ours directly. A lock our own last
     * write set does not count: the unit lets its holder through.
     */
    private fun lockedForS(airconId: String, contents: JSONObject): Int {
        if (!contents.has("expires")) return 0
        val expires = contents.optLong("expires")
        val own = ownLockUntil[airconId]
        if (own != null && abs(expires - own) <= 2) return 0
        return (expires - nowS()).coerceAtLeast(0).toInt()
    }

    private fun operatorFor(writer: Writer) = when (writer) {
        Writer.AIRLAN -> operatorId
        Writer.CLOUD -> CLOUD_OPERATOR_ID
    }

    /** A write command in the unit's format. Under V2 the unit's MAC is the account, whoever [writer] is. */
    private suspend fun write(airconId: String, frame: String, writer: Writer): JSONObject {
        val format = module(airconId).format
        val contents = request(
            "setAirconStat",
            mapOf("airconId" to airconId, "airconStat" to frame),
            asOperator = if (format == AccountFormat.V2) airconId else operatorFor(writer),
            format = format,
        )
        ownLockUntil[airconId] = nowS() + format.writeLockS
        return contents
    }

    override suspend fun setStat(airconId: String, state: AirconState, writer: Writer): AirconState =
        Codec.decode(write(airconId, Codec.encode(state), writer).getString("airconStat"))

    override suspend fun exchange(airconId: String, power: Boolean, coolHotJudge: Boolean, segments: List<Segment>, writer: Writer): List<Segment> =
        Codec.segments(write(airconId, Codec.encodeSegments(power, coolHotJudge, segments), writer).getString("airconStat"))

    /**
     * Registers in the format the firmware calls for. Result 20 means the unit wants the other
     * one (a unit the rule misses): that is tried once, and kept when it works. Other refusals
     * say nothing about the format.
     */
    override suspend fun registerAccount(airconId: String, timezone: String): AccountFormat {
        val format = module(airconId).format
        return try {
            register(airconId, timezone, format)
            format
        } catch (e: WfRacException) {
            if (e.result != RESULT_WRONG_FORMAT) throw e
            register(airconId, timezone, format.other)
            remember(airconId, module(airconId).copy(proven = format.other))
            format.other
        }
    }

    private suspend fun register(airconId: String, timezone: String, format: AccountFormat) {
        when (format) {
            AccountFormat.V1 -> registerOwn(airconId, timezone)
            AccountFormat.V2 -> {
                // Registering again overwrites the entry every client shares. It is listed only
                // when its owner switched remote access on, which ours (remote 0) would switch off.
                if (module(airconId).remoteList.any { it.equals(airconId, ignoreCase = true) }) return
                request(
                    "updateAccountInfo",
                    mapOf("accountId" to airconId, "airconId" to airconId, "remote" to 0, "timezone" to timezone),
                    asOperator = airconId,
                    format = format,
                )
            }
        }
    }

    /** A full account table is told apart from other refusals by the unit's account count. */
    private suspend fun registerOwn(airconId: String, timezone: String) {
        try {
            request("updateAccountInfo", mapOf("accountId" to operatorId, "airconId" to airconId, "remote" to 0, "timezone" to timezone))
        } catch (e: WfRacException) {
            if (e.code != WfRacException.UNIT_REFUSED || e.result == RESULT_WRONG_FORMAT) throw e
            val accounts = runCatching { getStatus(airconId).accounts }.getOrNull()
            if (accounts == null || accounts >= ACCOUNT_SLOTS) {
                throw WfRacException(
                    WfRacException.NO_ACCOUNT_SLOT,
                    "unit $airconId has no free account slot (${accounts ?: "?"} of $ACCOUNT_SLOTS taken)",
                    e.result,
                )
            }
            throw e
        }
    }

    /**
     * Frees the old account first, sending that request as the old account, which makes room on
     * a full unit; then registers the shared one. The unit answers result 1 for an account it
     * does not hold: that slot is free already. A V2 unit is never asked to delete anything.
     */
    override suspend fun migrateAccount(airconId: String, legacyOperatorId: String, timezone: String): AccountFormat {
        if (module(airconId).format == AccountFormat.V1 && legacyOperatorId != operatorId) {
            try {
                request("deleteAccountInfo", mapOf("accountId" to legacyOperatorId, "airconId" to airconId), asOperator = legacyOperatorId)
            } catch (e: WfRacException) {
                if (!(e.code == WfRacException.UNIT_REFUSED && (e.result == 1 || e.result == RESULT_WRONG_FORMAT))) throw e
            }
        }
        return registerAccount(airconId, timezone)
    }

    private companion object {
        /** What firmware with account management V2 answers to a command in the V1 format. */
        const val RESULT_WRONG_FORMAT = 20
    }
}
