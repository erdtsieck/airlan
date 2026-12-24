package io.github.erdtsieck.airlan.data

import io.github.erdtsieck.airlan.discovery.Announced
import io.github.erdtsieck.airlan.wfrac.AIRLAN_OPERATOR_ID
import io.github.erdtsieck.airlan.wfrac.AirconState
import io.github.erdtsieck.airlan.wfrac.WfRacException
import io.github.erdtsieck.airlan.wfrac.Writer
import io.github.erdtsieck.airlan.wfrac.Codec
import io.github.erdtsieck.airlan.wfrac.Mode
import io.github.erdtsieck.airlan.wfrac.Scheme
import io.github.erdtsieck.airlan.wfrac.Segment
import io.github.erdtsieck.airlan.wfrac.Silent
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val ID = "e81656cb0d45"

class RepositoryTest {
    private val fixtures = File(System.getProperty("airlan.fixtures") ?: error("airlan.fixtures not set"))
    private val liveFrame = JSONObject(File(fixtures, "live-frames.json").readText())
        .getJSONObject("frames").getJSONObject("e81656cb0d45").getString("airconStat")

    /**
     * A fake unit over plain HTTP that keeps a state and applies writes to it. Like the real
     * module it holds four account slots (refusing a new account when they are full), refuses
     * writes from unregistered operators (result 2), and gives the last writer 60 seconds of
     * exclusive write access, keyed on deviceId and timed by the requests' timestamps.
     */
    private class FakeUnit(var state: AirconState, val airconId: String = "e81656cb0d45", port: Int = 0) {
        val commands: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** Every connection accepted, including ones that never sent a request (a port probe). */
        @Volatile var connections = 0
        val accounts: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        @Volatile var lockWriter: String? = null
        @Volatile var lockExpires = 0L
        @Volatile var clock = 0L

        /** Another app writes, and holds the lock for a minute from the unit's current time. */
        fun otherWrite(lockSeconds: Long = 60) {
            lockWriter = "other-app"
            lockExpires = clock + lockSeconds
        }

        /** Silent operation; a unit that lacks it ([silentSupported] false) refuses its codes with result 11. */
        /** Whether it takes writes from the cloud operator ("aws") without an account, as the modules measured do. */
        @Volatile var acceptsCloud = true
        /** The operator id of the last accepted write. */
        @Volatile var lastWriter: String? = null

        @Volatile var silent = false
        @Volatile var silentSupported = true

        /** The COMMAND block's segments, or null for a state write (the "nothing to send" sentinel). */
        fun commandSegments(frame: String): List<Segment>? {
            val d = java.util.Base64.getDecoder().decode(frame).map { it.toInt() and 0xff }
            val segments = (0 until d[18]).map { i -> Segment(d[19 + i * 4], d[20 + i * 4], d[21 + i * 4], d[22 + i * 4]) }
            return if (segments == listOf(Segment(0xff, 0xff, 0xff, 0xff))) null else segments
        }

        /** The answers to the last operation-data request, for its reply. */
        private var answers = emptyList<Segment>()

        /** [s] and [answers] as the unit reports them: byte 12 pinned to 1 when [legacy]. */
        fun frame(s: AirconState, answers: List<Segment>): String {
            val bytes = java.util.Base64.getDecoder().decode(frame(s)).toMutableList()
            if (answers.isEmpty()) return frame(s)
            val start = bytes[18] * 4 + 21
            bytes[start + 18] = (bytes[start + 18] + answers.size).toByte()
            val body = bytes.subList(start, bytes.size - 2).map { it.toInt() and 0xff } + answers.flatMap { listOf(it.code, it.op1, it.op2, it.op3) }
            val crc = Codec.crc16(body.toIntArray())
            val out = bytes.subList(0, start).map { it.toInt() and 0xff } + body + listOf(crc and 0xff, crc shr 8)
            return java.util.Base64.getEncoder().encodeToString(ByteArray(out.size) { out[it].toByte() })
        }

        /** Reports byte 12 pinned to 1, as a unit with the legacy bus signature does. */
        @Volatile var legacy = false

        /** [s] as the unit reports it: byte 12 pinned to 1 when [legacy]. */
        fun frame(s: AirconState): String {
            val bytes = java.util.Base64.getDecoder().decode(Codec.encode(s))
            if (legacy) {
                val start = bytes[18] * 4 + 21
                bytes[start + 12] = 1
                val crc = Codec.crc16(bytes.copyOfRange(start, bytes.size - 2).map { it.toInt() and 0xff }.toIntArray())
                bytes[bytes.size - 2] = (crc and 0xff).toByte()
                bytes[bytes.size - 1] = (crc shr 8).toByte()
            }
            return java.util.Base64.getEncoder().encodeToString(bytes)
        }

        /** Module versions as getAirconStat reports them, and whether it has account management V2. */
        @Volatile var wireless = "010"
        @Volatile var mcu = "131"
        @Volatile var v2 = false
        val requests: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
        fun sent(command: String) = requests.toList().filter { it.getString("command") == command }

        /** The module is updated to account management V2, as [firmWireless]/[firmMcu]. */
        fun update(firmWireless: String = "010", firmMcu: String = "142") {
            wireless = firmWireless
            mcu = firmMcu
            v2 = true
        }

        /** The real module does not unescape "\/" and refuses the garbled frame; see JsonWriter. */
        @Volatile var sawEscapedSlash = false
        private val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 50)
        }
        val port get() = server.localPort

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (e: IOException) { break }
                    connections++
                    s.use {
                        val buf = ByteArray(8192)
                        val n = try { it.getInputStream().read(buf) } catch (e: IOException) { -1 }
                        if (n <= 0) return@use
                        val raw = String(buf, 0, n).substringAfter("\r\n\r\n")
                        if ("\\/" in raw) sawEscapedSlash = true
                        val payload = JSONObject(raw)
                        val command = payload.getString("command")
                        commands += command
                        requests += payload
                        clock = payload.getLong("timestamp")
                        val operator = payload.getString("operatorId")
                        val device = payload.getString("deviceId")
                        val request = payload.optJSONObject("contents")
                        val contents = JSONObject().put("airconId", airconId)
                        answers = emptyList()
                        // V2 refuses a write in the old format before it looks at anything else.
                        val oldFormat = v2 && command in listOf("setAirconStat", "updateAccountInfo", "deleteAccountInfo") &&
                            (payload.getString("apiVer") != "2.0" || operator != airconId)
                        val lockS = if (v2) 1 else 60
                        val result = if (oldFormat) 20 else when (command) {
                            "updateAccountInfo" -> {
                                val id = request!!.getString("accountId")
                                if (id in accounts || accounts.size < 4) { accounts += id; 0 } else 1
                            }
                            "deleteAccountInfo" -> if (accounts.remove(request!!.getString("accountId"))) 0 else 1
                            "setAirconStat" -> when {
                                operator !in accounts && !(acceptsCloud && operator == "aws") -> 2
                                lockWriter != null && lockExpires >= clock && lockWriter != device -> 1
                                commandSegments(request!!.getString("airconStat")) != null -> {
                                    val segments = commandSegments(request.getString("airconStat"))!!
                                    if (!silentSupported || segments.any { it.code != Silent.WRITE && it.code != Silent.READ }) {
                                        11
                                    } else {
                                        lockWriter = device
                                        lockExpires = clock + lockS
                                        val write = segments.firstOrNull { it.code == Silent.WRITE }
                                        if (write != null) {
                                            silent = write.op1 == 1
                                            11 // Applied all the same, as the real module answers it.
                                        } else {
                                            answers = listOf(Segment(Silent.READ, 0x80, if (silent) 0x20 else 0, 0))
                                            0
                                        }
                                    }
                                }
                                else -> {
                                    lastWriter = operator
                                    state = Codec.decode(request!!.getString("airconStat"))
                                    lockWriter = device
                                    lockExpires = clock + lockS
                                    0
                                }
                            }
                            else -> 0
                        }
                        if (command == "getAirconStat" || command == "setAirconStat") {
                            contents.put("airconStat", frame(state, answers)).put("expires", lockExpires).put("numOfAccount", accounts.size)
                                .put("wireless", JSONObject().put("firmVer", wireless)).put("mcu", JSONObject().put("firmVer", mcu))
                        }
                        val body = JSONObject().put("result", result).put("contents", contents).toString()
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body".toByteArray())
                    }
                }
            }
        }

        fun close() = server.close()
    }

    /** Records alarms; [scheduled] and [cancelled] are the off-timer's, [all] has every alarm's. */
    private class RecordingTimers : TimerScheduler {
        val all = mutableListOf<Triple<String, Alarm, Long>>()
        val cancelledAll = mutableListOf<Pair<String, Alarm>>()
        val scheduled get() = all.filter { it.second == Alarm.OFF_TIMER }.map { it.first to it.third }.toMutableList()
        val cancelled get() = cancelledAll.filter { it.second == Alarm.OFF_TIMER }.map { it.first }
        override fun schedule(airconId: String, alarm: Alarm, atMillis: Long) { all += Triple(airconId, alarm, atMillis) }
        override fun cancel(airconId: String, alarm: Alarm) { cancelledAll += airconId to alarm }
        fun clear() {
            all.clear()
            cancelledAll.clear()
        }
    }

    private val dir = Files.createTempDirectory("airlan").toFile()
    private val unit = FakeUnit(Codec.decode(liveFrame))
    private val timers = RecordingTimers()
    private var clock = 1_000_000L

    private val zone = java.time.ZoneId.of("Europe/Amsterdam")
    private var networkAllowed = true
    private var announced = emptyList<Announced>()
    private val slept = mutableListOf<Long>()

    private var localAddresses = emptyList<io.github.erdtsieck.airlan.discovery.LocalAddress>()
    private var announceCalls = 0

    private fun repository(port: Int = unit.port, readTimeoutMs: Int = 10_000) = Repository(
        UnitStore(File(dir, "state.json")) { zone }, timers, { localAddresses }, port,
        clientIntervalMs = 0, clientReadTimeoutMs = readTimeoutMs, timezone = { "Europe/Amsterdam" }, now = { clock }, localNetworkAllowed = { networkAllowed },
        announced = { announceCalls++; announced },
        sleep = { ms -> slept += ms; clock += ms },
    )

    private fun cleanUpStore() {
        File(dir, "state.json").delete()
    }

    @After
    fun cleanUp() {
        unit.close()
        dir.deleteRecursively()
    }

    @Test
    fun `adopting a unit stores it unnamed with its transport, and survives a restart`() = runBlocking {
        val added = repository().add(" 127.0.0.1 ")
        assertNull(added.name)
        assertEquals(Scheme.HTTP, added.scheme)
        assertEquals(listOf(added), repository().units.value.units)
    }

    @Test
    fun `moving a unit reorders the list, clamped at the ends, and survives a restart`() = runBlocking {
        val repo = repository()
        repo.addDemo("Demo")
        repo.add("127.0.0.1")
        val real = "e81656cb0d45"
        fun order() = repository().units.value.units.map { it.airconId }

        repo.move(real, -1)
        assertEquals(listOf(real, Repository.DEMO_AIRCON_ID), order())
        repo.move(real, -5)
        assertEquals(listOf(real, Repository.DEMO_AIRCON_ID), order())
        repo.move(real, 1)
        assertEquals(listOf(Repository.DEMO_AIRCON_ID, real), order())
        repo.move("unknown", 1)
        assertEquals(listOf(Repository.DEMO_AIRCON_ID, real), order())
    }

    @Test
    fun `moved keeps every unit once`() {
        val units = listOf("a", "b", "c", "d").map { StoredUnit(it, null, "h") }
        fun ids(l: List<StoredUnit>) = l.joinToString("") { it.airconId }
        assertEquals("cabd", ids(Repository.moved(units, "c", -2)))
        assertEquals("bcda", ids(Repository.moved(units, "a", 9)))
        assertEquals("abcd", ids(Repository.moved(units, "x", 1)))
    }

    @Test
    fun `a unit's MAC label is its airconId as printed, anything else as is`() {
        assertEquals("E8:16:56:C0:9E:49", StoredUnit("e81656c09e49", null, "h").macLabel)
        assertEquals("demo", StoredUnit("demo", null, "h").macLabel)
    }

    @Test
    fun `a write registers once and applies only the change`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply("e81656cb0d45") { it.copy(power = true, mode = Mode.COOL) }
        repo.apply("e81656cb0d45") { it.copy(presetTemp = 22.5) }

        assertEquals(1, unit.commands.count { it == "updateAccountInfo" })
        assertTrue(unit.state.power)
        assertEquals(Mode.COOL, unit.state.mode)
        assertEquals(22.5, unit.state.presetTemp, 0.0)
        assertEquals(Codec.decode(liveFrame).windLR, unit.state.windLR)
        assertFalse("request bodies must not escape slashes", unit.sawEscapedSlash)
    }

    private fun JSONObject.shape(own: String) = listOf(
        getString("apiVer"),
        getString("operatorId").let { if (it == own) "own" else it },
        optJSONObject("contents")?.optString("accountId").orEmpty().let { if (it == own) "own" else it },
        if (has("opemode")) getInt("opemode").toString() else "",
    )

    @Test
    fun `writes look as the shared vectors say, in V1 and V2`() = runBlocking {
        val vectors = JSONObject(File(fixtures, "account-format.json").readText()).getJSONObject("writes")
        val airconId = vectors.getString("airconId")
        for (format in listOf("V1", "V2")) {
            val module = FakeUnit(Codec.decode(liveFrame), airconId)
            if (format == "V2") module.update()
            val repo = repository(module.port)
            repo.add("127.0.0.1")
            repo.apply(airconId) { it.copy(power = true) }
            assertTrue(module.state.power)
            val expected = vectors.getJSONObject(format)
            for (command in expected.keys()) {
                val e = expected.getJSONObject(command)
                val sent = module.sent(command).single() // Once: the right format at the first try.
                assertEquals(
                    "$format $command",
                    listOf("apiVer", "operatorId", "accountId", "opemode").map { if (e.isNull(it)) "" else e.get(it).toString() },
                    sent.shape(AIRLAN_OPERATOR_ID),
                )
            }
            assertTrue(module.sent("getAirconStat").all { it.getString("apiVer") == "1.0" && it.getString("operatorId") == AIRLAN_OPERATOR_ID })
            val report = repo.diagnostics(airconId, "1.0.3", "16", null)
            assertTrue(report, "Command format: $format" in report)
            module.close()
            cleanUpStore()
        }
    }

    @Test
    fun `a unit updated while the app runs is written to in V2 from the next write on`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = true) }
        unit.update("033", "222")
        unit.lockWriter = null
        repo.apply(ID) { it.copy(presetTemp = 24.0) }
        assertEquals(24.0, unit.state.presetTemp, 0.0)
        assertEquals(listOf("1.0", "2.0"), unit.sent("setAirconStat").map { it.getString("apiVer") })
        assertTrue(ID in unit.accounts)
    }

    @Test
    fun `silent operation works on a V2 unit`() = runBlocking {
        unit.update()
        val repo = repository()
        repo.add("127.0.0.1")
        assertTrue(repo.setSilent(ID, true))
        assertTrue(unit.silent)
        assertTrue(unit.sent("setAirconStat").all { it.getString("apiVer") == "2.0" && it.getInt("opemode") == 0 })
    }

    @Test
    fun `result 20 on registering tries the other format, for a unit the rule misses`() = runBlocking {
        unit.v2 = true // A WCBN4612L that is not a ZT: MCU 999 reads as V1.
        unit.wireless = "054"
        unit.mcu = "999"
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = true) }
        repo.apply(ID) { it.copy(presetTemp = 23.0) }
        assertTrue(unit.state.power)
        assertEquals(listOf("1.0", "2.0"), unit.sent("updateAccountInfo").map { it.getString("apiVer") })
        assertEquals(listOf("2.0", "2.0"), unit.sent("setAirconStat").map { it.getString("apiVer") })
    }

    @Test
    fun `a full V1 unit updated to V2 goes from the cloud operator back to a registered account`() = runBlocking {
        unit.accounts += listOf("other-1", "other-2", "other-3", "other-4")
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = true) }
        assertEquals(Writer.CLOUD, repo.stored().writer)

        unit.update()
        unit.accounts.clear()
        unit.lockWriter = null
        repo.apply(ID) { it.copy(power = false) }

        assertFalse(unit.state.power)
        assertEquals(Writer.AIRLAN, repo.stored().writer)
        assertEquals(ID, unit.lastWriter)
    }

    @Test
    fun `migrating on a V2 unit deletes nothing`() = runBlocking {
        for ((wireless, mcu) in listOf("010" to "142", "054" to "999")) {
            legacyInstall()
            unit.update(wireless, mcu)
            val repo = repository()
            repo.migrateAccounts()
            // 054/999 reads as V1 here, so the old delete is tried, refused (20), and left at that.
            assertTrue(unit.sent("deleteAccountInfo").all { it.getString("apiVer") == "1.0" })
            if (mcu == "142") assertTrue(unit.sent("deleteAccountInfo").isEmpty())
            assertTrue("legacy-op" in unit.accounts)
            assertTrue(ID in unit.accounts)
            assertTrue(repo.stored().accountMigrated)
            unit.requests.clear()
        }
    }

    @Test
    fun `silent operation is written, read back and remembered, the state left alone`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        val before = unit.state

        assertTrue(repo.setSilent(ID, true))
        assertTrue(unit.silent)
        assertEquals(before, unit.state)
        assertEquals(true, repository().stored().silent)

        assertFalse(repo.setSilent(ID, false))
        assertFalse(unit.silent)
        assertEquals(false, repository().stored().silent)
    }

    @Test
    fun `the demo unit has silent operation`() = runBlocking {
        val repo = repository()
        repo.addDemo("Demo")
        assertTrue(repo.setSilent(Repository.DEMO_AIRCON_ID, true))
        assertEquals(true, repo.units.value.units.single().silent)
    }

    @Test
    fun `a unit without silent operation is remembered as such`() = runBlocking {
        unit.silentSupported = false
        val repo = repository()
        repo.add("127.0.0.1")

        val e = runCatching { repo.setSilent(ID, true) }.exceptionOrNull()
        assertEquals(WfRacException.NOT_SUPPORTED, code(e))
        assertFalse(repository().stored().hasSilent)
        assertNull(repository().stored().silent)
    }

    @Test
    fun `silent operation waits for another app's lock first`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        unit.otherWrite(lockSeconds = 5)
        val waited = mutableListOf<Int>()

        assertTrue(repo.setSilent(ID, true, onWait = { waited += it }))
        assertEquals(1, waited.size)
        assertTrue(unit.silent)
    }

    @Test
    fun `a unit that reports its left-right vane gets it and 3D auto, remembered`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        assertFalse(repo.stored().aimsBothVanes)
        repo.state(ID)
        assertTrue(repo.stored().aimsBothVanes)
        repo.apply(ID) { it.copy(windLR = 6, entrust = false) }
        assertEquals(6, unit.state.windLR)
        repo.apply(ID) { it.copy(entrust = true) }
        assertTrue(unit.state.entrust)
        // Swinging left and right later reads like a legacy unit; it is not forgotten.
        unit.legacy = true
        repo.state(ID)
        assertTrue(repo.stored().aimsBothVanes)
    }

    @Test
    fun `a legacy unit never gets the left-right vane`() = runBlocking {
        unit.legacy = true
        val repo = repository()
        repo.add("127.0.0.1")
        repo.state(ID)
        assertFalse(repo.stored().aimsBothVanes)
        assertEquals(1, repo.stored().modelNrRaw)
    }

    @Test
    fun `fan speed and the up-down vane are written, the rest of the state kept`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply("e81656cb0d45") { it.copy(power = true, presetTemp = 22.0) }
        for ((airFlow, windUD) in listOf(3 to 0, 0 to 2, 4 to 4, 1 to 1)) {
            repo.apply("e81656cb0d45") { it.copy(airFlow = airFlow, windUD = windUD) }
            assertEquals(listOf(airFlow, windUD), listOf(unit.state.airFlow, unit.state.windUD))
            assertTrue(unit.state.power)
            assertEquals(22.0, unit.state.presetTemp, 0.0)
        }
    }

    @Test
    fun `a due timer switches the unit off and clears itself`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply("e81656cb0d45") { it.copy(power = true) }
        repo.setOffTimer("e81656cb0d45", 30)
        assertEquals(clock + 30 * 60_000L, timers.scheduled.last().second)

        clock += 30 * 60_000L
        assertEquals(Repository.TimerOutcome.Switched, repo.fireOffTimer("e81656cb0d45"))
        assertFalse(unit.state.power)
        assertNull(repository().units.value.units.single().offTimer)
    }

    @Test
    fun `an early alarm is put back instead of switching off`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.setOffTimer("e81656cb0d45", 60)
        assertEquals(Repository.TimerOutcome.NotDue, repo.fireOffTimer("e81656cb0d45"))
        assertEquals(2, timers.scheduled.size)
    }

    /** A one-minute timer on the fake unit, now due, with the unit gone. Returns when it was due. */
    private suspend fun dueTimerOnUnreachableUnit(): Long {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.setOffTimer(ID, 1)
        unit.close()
        clock += 60_000L
        return clock
    }

    private fun storedTimer() = repository().units.value.units.single().offTimer

    private fun Repository.stored() = units.value.units.single { it.airconId == ID }

    @Test
    fun `an unreachable unit is retried ever less often until 75 minutes after the switch-off time`() = runBlocking {
        val at = dueTimerOnUnreachableUnit()
        val repo = repository()
        val delays = mutableListOf<Long>()
        while (true) {
            val outcome = repo.fireOffTimer(ID)
            if (outcome !is Repository.TimerOutcome.Retrying) {
                assertTrue(outcome is Repository.TimerOutcome.GaveUp)
                break
            }
            val retryAt = timers.scheduled.last().second
            assertEquals(UnitTimer(at, failedAttempts = outcome.attempt, retryAt = retryAt), storedTimer())
            delays += retryAt - clock
            clock = retryAt
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), delays.take(6))
        assertTrue("an outage of an hour is covered", clock - at >= 70 * 60_000L)
        assertTrue(clock - at <= Repository.TIMER_GIVE_UP_MS)
        assertNull(storedTimer())
        assertEquals(listOf(ID), timers.cancelled)
        assertEquals(Repository.TimerOutcome.NotDue, repo.fireOffTimer(ID))
    }

    @Test
    fun `the retry count survives a restart`() = runBlocking {
        val at = dueTimerOnUnreachableUnit()
        assertEquals(Repository.TimerOutcome.Retrying(1), repository().fireOffTimer(ID))
        clock += 30_000L

        assertEquals(Repository.TimerOutcome.Retrying(2), repository().fireOffTimer(ID))
        assertEquals(UnitTimer(at, failedAttempts = 2, retryAt = clock + 60_000L), storedTimer())
        val json = JSONObject(File(dir, "state.json").readText()).getJSONArray("units").getJSONObject(0)
        assertEquals(2, json.getInt("offFailedAttempts"))
        assertEquals(at, json.getLong("offAt"))
    }

    @Test
    fun `rescheduling after a restart keeps a pending retry and its count`() = runBlocking {
        val at = dueTimerOnUnreachableUnit()
        repository().fireOffTimer(ID)
        val retryAt = clock + 30_000L
        timers.clear()

        val restarted = repository()
        restarted.rescheduleAll()
        assertEquals(listOf(ID to retryAt), timers.scheduled)
        assertEquals(UnitTimer(at, failedAttempts = 1, retryAt = retryAt), storedTimer())

        // The alarm rescheduleAll set can go off along with the retry alarm; only one attempt counts.
        assertEquals(Repository.TimerOutcome.NotDue, restarted.fireOffTimer(ID))
        clock = retryAt
        assertEquals(Repository.TimerOutcome.Retrying(2), restarted.fireOffTimer(ID))
    }

    @Test
    fun `restarting before every attempt still gives up after the limit`() = runBlocking {
        val at = dueTimerOnUnreachableUnit()
        val outcomes = mutableListOf<Repository.TimerOutcome>()
        while (outcomes.lastOrNull().let { it == null || it is Repository.TimerOutcome.Retrying }) {
            val repo = repository()
            repo.rescheduleAll()
            outcomes += repo.fireOffTimer(ID)
            storedTimer()?.let { clock = it.dueAt }
        }
        assertEquals((1 until outcomes.size).map { Repository.TimerOutcome.Retrying(it) }, outcomes.dropLast(1))
        assertTrue(outcomes.last() is Repository.TimerOutcome.GaveUp)
        assertTrue(clock - at <= Repository.TIMER_GIVE_UP_MS)
        assertNull(storedTimer())
        timers.clear()
        repository().rescheduleAll()
        assertTrue(timers.scheduled.isEmpty())
    }

    @Test
    fun `a timer stored before retries were persisted loads as not yet attempted`() {
        File(dir, "state.json").writeText(
            """{"deviceId": "airlan-1", "operatorId": "op", "units": [{"airconId": "$ID", "name": "Woonkamer", "host": "127.0.0.1", "offAt": 1234}]}""",
        )
        assertEquals(UnitTimer(1234), storedTimer())
        repository().rescheduleAll()
        assertEquals(listOf(ID to 1234L), timers.scheduled)
    }

    @Test
    fun `switching off by hand cancels the timer`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.setOffTimer("e81656cb0d45", 120)
        repo.apply("e81656cb0d45") { it.copy(power = false) }
        assertEquals(listOf("e81656cb0d45"), timers.cancelled)
        assertNull(repo.units.value.units.single().offTimer)
    }

    // ---------- the schedule ----------

    /** 07:00 in Amsterdam on the test clock's day (Thursday 1 January 1970, CET). */
    private val sevenAm = 6 * 3_600_000L
    private val day = 24 * 3_600_000L
    private val everyDay = java.time.DayOfWeek.entries.toSet()

    /** The phone on the unit's network: a /30 around 127.0.0.2 holds 127.0.0.1. */
    private val home = listOf(io.github.erdtsieck.airlan.discovery.LocalAddress("127.0.0.2", 30))

    private fun rule(id: String, action: TimerAction, hour: Int, minute: Int = 0, days: Set<java.time.DayOfWeek> = everyDay, setting: Setting? = null) =
        ScheduleRule(id, action, hour * 60 + minute, days, setting)

    private fun storedSchedule() = repository().units.value.units.single().schedule

    @Test
    fun `a rule switches the unit on at its time in its setting, and the next switch is planned`() = runBlocking {
        localAddresses = home
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = false, mode = Mode.COOL) }
        repo.saveRule(ID, rule("on", TimerAction.ON, 7, setting = Setting(Mode.HEAT, 23.5)))
        assertEquals(ScheduleRun("on", sevenAm), storedSchedule().run)
        assertEquals(Triple(ID, Alarm.SCHEDULE, sevenAm), timers.all.last())

        clock = sevenAm
        assertEquals(Repository.TimerOutcome.Switched, repo.fireSchedule(ID))
        assertTrue(unit.state.power)
        assertEquals(Mode.HEAT, unit.state.mode)
        assertEquals(23.5, unit.state.presetTemp, 0.0)
        assertEquals(ScheduleRun("on", sevenAm + day), storedSchedule().run)
        assertEquals(ScheduleOutcome(TimerAction.ON, sevenAm, sevenAm), storedSchedule().last)
        assertEquals(Triple(ID, Alarm.SCHEDULE, sevenAm + day), timers.all.last())
    }

    @Test
    fun `a rule without a setting switches on with the last settings`() = runBlocking {
        localAddresses = home
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = true, mode = Mode.HEAT, presetTemp = 23.5, airFlow = 2) }
        repo.apply(ID) { it.copy(power = false) }
        repo.saveRule(ID, rule("on", TimerAction.ON, 7))
        clock = sevenAm
        assertEquals(Repository.TimerOutcome.Switched, repo.fireSchedule(ID))
        assertTrue(unit.state.power)
        assertEquals(Mode.HEAT, unit.state.mode)
        assertEquals(23.5, unit.state.presetTemp, 0.0)
        assertEquals(2, unit.state.airFlow)
    }

    @Test
    fun `a switch that fails at home is retried until the next switch, then reported and the next one planned`() = runBlocking {
        localAddresses = home
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("on", TimerAction.ON, 7))
        repo.saveRule(ID, rule("off", TimerAction.OFF, 7, 20))
        unit.close()
        clock = sevenAm
        val delays = mutableListOf<Long>()
        var outcome: Repository.TimerOutcome
        while (true) {
            outcome = repo.fireSchedule(ID)
            if (outcome !is Repository.TimerOutcome.Retrying) break
            val run = repository().units.value.units.single().schedule.run!!
            assertEquals("on", run.ruleId)
            assertTrue(run.failedAtHome)
            delays += run.retryAt!! - clock
            clock = run.retryAt!!
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L), delays.take(5))
        assertTrue("never after the switch-off", clock < sevenAm + 20 * 60_000L)
        assertTrue(outcome is Repository.TimerOutcome.GaveUp)
        assertEquals(ScheduleRun("off", sevenAm + 20 * 60_000L), storedSchedule().run)
        assertEquals(ScheduleOutcome(TimerAction.ON, sevenAm, null), storedSchedule().last)
    }

    @Test
    fun `without Wi-Fi a switch is not tried, and when its window closes it is missed quietly`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("on", TimerAction.ON, 7))
        repo.saveRule(ID, rule("off", TimerAction.OFF, 7, 20))
        val connections = unit.connections
        localAddresses = emptyList()
        clock = sevenAm
        var outcome: Repository.TimerOutcome
        do {
            outcome = repo.fireSchedule(ID)
            storedSchedule().run?.retryAt?.let { clock = it }
        } while (outcome is Repository.TimerOutcome.Retrying)
        assertEquals(Repository.TimerOutcome.Missed, outcome)
        assertEquals(connections, unit.connections)
        assertEquals(ScheduleOutcome(TimerAction.ON, sevenAm, null), storedSchedule().last)
        assertEquals("off", storedSchedule().run?.ruleId)
    }

    @Test
    fun `coming home within the window still switches, late`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("on", TimerAction.ON, 7))
        repo.saveRule(ID, rule("off", TimerAction.OFF, 12))
        clock = sevenAm
        assertEquals(Repository.TimerOutcome.Retrying(1), repo.fireSchedule(ID))
        localAddresses = home
        clock = storedSchedule().run!!.dueAt
        assertEquals(Repository.TimerOutcome.Switched, repo.fireSchedule(ID))
        assertTrue(unit.state.power)
        assertEquals(ScheduleOutcome(TimerAction.ON, sevenAm, clock), storedSchedule().last)
    }

    @Test
    fun `on another network the unit is still tried, but neither searched for nor reported`() = runBlocking {
        localAddresses = listOf(io.github.erdtsieck.airlan.discovery.LocalAddress("10.0.0.5", 24))
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("on", TimerAction.ON, 7))
        repo.saveRule(ID, rule("off", TimerAction.OFF, 7, 5))
        // A unit behind a router (an appliance network) is reached all the same.
        clock = sevenAm
        assertEquals(Repository.TimerOutcome.Switched, repo.fireSchedule(ID))
        assertTrue(unit.state.power)

        unit.close()
        clock = sevenAm + 5 * 60_000L
        var outcome: Repository.TimerOutcome
        do {
            outcome = repo.fireSchedule(ID)
            storedSchedule().run?.retryAt?.let { clock = it }
        } while (outcome is Repository.TimerOutcome.Retrying)
        assertEquals(Repository.TimerOutcome.Missed, outcome)
        assertTrue(repo.diagnostics(ID, "0.5.0", "16", null).contains("not on its network: not searching"))
    }

    @Test
    fun `a one-time rule switches once and then turns itself off`() = runBlocking {
        localAddresses = home
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("once", TimerAction.ON, 7, days = emptySet()))
        clock = sevenAm
        assertEquals(Repository.TimerOutcome.Switched, repo.fireSchedule(ID))
        assertFalse(storedSchedule().rules.single().enabled)
        assertNull(storedSchedule().run)
        assertEquals(ID to Alarm.SCHEDULE, timers.cancelledAll.last())
    }

    @Test
    fun `what the user does replaces a switch that is still being retried`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("off", TimerAction.OFF, 7))
        repo.saveRule(ID, rule("on", TimerAction.ON, 18))
        clock = sevenAm
        assertEquals(Repository.TimerOutcome.Retrying(1), repo.fireSchedule(ID))

        // Home again, the user switches the unit on themselves: the late switch-off must not undo that.
        repo.apply(ID) { it.copy(power = true) }
        assertEquals(ScheduleRun("on", sevenAm + 11 * 3_600_000L), storedSchedule().run)
        assertTrue(unit.state.power)
    }

    @Test
    fun `skipping, pausing and editing replan the next switch`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("on", TimerAction.ON, 7))
        repo.skipNext(ID)
        assertEquals(sevenAm, storedSchedule().skipAt)
        assertEquals(ScheduleRun("on", sevenAm + day), storedSchedule().run)
        repo.unskip(ID)
        assertEquals(ScheduleRun("on", sevenAm), storedSchedule().run)

        // Paused up to and including Saturday 3 January: the next switch is on Sunday.
        repo.pauseSchedule(ID, java.time.LocalDate.of(1970, 1, 3))
        assertEquals(ScheduleRun("on", sevenAm + 3 * day), storedSchedule().run)
        repo.pauseSchedule(ID, null)

        repo.enableRule(ID, "on", false)
        assertNull(storedSchedule().run)
        assertEquals(ID to Alarm.SCHEDULE, timers.cancelledAll.last())
        repo.enableRule(ID, "on", true)
        repo.deleteRule(ID, "on")
        assertTrue(storedSchedule().rules.isEmpty())
        assertNull(storedSchedule().run)
    }

    @Test
    fun `the schedule is stored, and rescheduled after a restart, with a pending retry`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.saveRule(ID, rule("on", TimerAction.ON, 7, days = setOf(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.FRIDAY), setting = Setting(Mode.COOL, 20.0)))
        repo.saveRule(ID, rule("off", TimerAction.OFF, 9))
        repo.pauseSchedule(ID, java.time.LocalDate.of(1970, 1, 1))
        repo.setOffTimer(ID, 60)
        val before = storedSchedule()
        assertEquals(before, repository().units.value.units.single().schedule)

        timers.clear()
        val restarted = repository()
        restarted.rescheduleAll()
        assertEquals(
            setOf(Triple(ID, Alarm.OFF_TIMER, clock + 60 * 60_000L), Triple(ID, Alarm.SCHEDULE, before.run!!.at)),
            timers.all.toSet(),
        )
        restarted.forget(ID)
        assertEquals(setOf(ID to Alarm.OFF_TIMER, ID to Alarm.SCHEDULE), timers.cancelledAll.toSet())
    }

    @Test
    fun `a schedule stored without its next switch gets one when alarms are set`() {
        File(dir, "state.json").writeText(
            """{"deviceId": "airlan-1", "units": [{"airconId": "$ID", "name": "Woonkamer", "host": "127.0.0.1",
               "schedule": {"rules": [{"id": "on", "action": "on", "minuteOfDay": 420, "days": ["THURSDAY"]}]}}]}""",
        )
        repository().rescheduleAll()
        assertEquals(ScheduleRun("on", sevenAm), storedSchedule().run)
        assertEquals(listOf(Triple(ID, Alarm.SCHEDULE, sevenAm)), timers.all)
    }

    @Test
    fun `the switch-on timer of AirLAN 0_4 loads as a one-time rule, pending with its attempts`() {
        val retryAt = sevenAm + 30_000L
        File(dir, "state.json").writeText(
            """{"deviceId": "airlan-1", "units": [{"airconId": "$ID", "name": "Woonkamer", "host": "127.0.0.1", "onAt": $sevenAm, "onFailedAttempts": 1, "onRetryAt": $retryAt, "offAt": 1234}]}""",
        )
        val schedule = storedSchedule()
        assertEquals(listOf(ScheduleRule(LEGACY_ON_RULE_ID, TimerAction.ON, 7 * 60, emptySet())), schedule.rules)
        assertEquals(ScheduleRun(LEGACY_ON_RULE_ID, sevenAm, 1, retryAt), schedule.run)
        assertEquals(UnitTimer(1234), storedTimer())
        repository().rescheduleAll()
        assertEquals(setOf(Triple(ID, Alarm.OFF_TIMER, 1234L), Triple(ID, Alarm.SCHEDULE, retryAt)), timers.all.toSet())
    }

    @Test
    fun `naming, forgetting and address validation`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.rename("e81656cb0d45", "  Woonkamer ")
        assertEquals("Woonkamer", repo.units.value.units.single().name)
        repo.forget("e81656cb0d45")
        assertTrue(repo.units.value.units.isEmpty())

        for (bad in listOf("", "256.1.1.1", "1.2.3", "example.com", "1.2.3.4.5")) assertFalse(bad, Repository.isIpv4(bad))
    }

    @Test
    fun `the demo unit is stored with its marker and survives a restart`() = runBlocking {
        val demo = repository().addDemo("Demo unit")
        assertEquals(StoredUnit(Repository.DEMO_AIRCON_ID, "Demo unit", host = demo.host, demo = true), demo)
        assertEquals(demo, repository().addDemo("Another name"))
        assertEquals(listOf(demo), repository().units.value.units)
        assertEquals(true, JSONObject(File(dir, "state.json").readText()).getJSONArray("units").getJSONObject(0).getBoolean("demo"))
    }

    @Test
    fun `state files from before the demo unit load as real units`() {
        File(dir, "state.json").writeText(
            """{"deviceId": "airlan-1", "operatorId": "op", "units": [{"airconId": "e81656cb0d45", "name": "Woonkamer", "host": "127.0.0.1", "scheme": "HTTP"}]}""",
        )
        assertEquals(StoredUnit("e81656cb0d45", "Woonkamer", "127.0.0.1", Scheme.HTTP), repository().units.value.units.single())
    }

    @Test
    fun `the demo unit is operated like a real one, timer included`() = runBlocking {
        val repo = repository()
        val id = repo.addDemo("Demo unit").airconId
        val on = repo.apply(id) { it.copy(power = true, mode = Mode.HEAT, presetTemp = 24.0) }
        assertTrue(on.power)
        assertEquals(on, repo.state(id))

        repo.setOffTimer(id, 30)
        assertEquals(id to clock + 30 * 60_000L, timers.scheduled.last())
        clock += 30 * 60_000L
        assertEquals(Repository.TimerOutcome.Switched, repo.fireOffTimer(id))
        assertFalse(repo.state(id).power)
        assertEquals(Mode.HEAT, repo.state(id).mode)
        assertNull(repo.units.value.units.single().offTimer)
    }

    @Test
    fun `scans never find the demo unit and leave it alone`() = runBlocking {
        val repo = repository()
        val demo = repo.addDemo("Demo unit")
        repo.add("127.0.0.1")
        // The real unit is confirmed through its own client; the demo unit is not counted.
        assertEquals(1, repo.scan())
        assertEquals(listOf(demo.airconId, "e81656cb0d45"), repo.units.value.units.map { it.airconId })
        assertEquals(demo, repo.units.value.units.first())
        assertFalse(unit.commands.isEmpty())
    }

    @Test
    fun `forgetting the demo unit removes it and its timer, and a new one starts afresh`() = runBlocking {
        val repo = repository()
        val id = repo.addDemo("Demo unit").airconId
        repo.apply(id) { it.copy(power = true) }
        repo.setOffTimer(id, 60)
        repo.forget(id)
        assertTrue(repo.units.value.units.isEmpty())
        assertEquals(listOf(id), timers.cancelled)

        repo.addDemo("Demo unit")
        assertFalse(repo.state(id).power)
    }

    @Test
    fun `without the local network permission real units are left alone and the demo works`() = runBlocking {
        repository().add("127.0.0.1")
        unit.commands.clear()
        networkAllowed = false
        val repo = repository()

        assertTrue(repo.needsNetworkPermission(repo.units.value.units.single()))
        for (action in listOf<suspend () -> Unit>(
            { repo.state(ID) },
            { repo.apply(ID) { it.copy(power = true) } },
            { repo.scan() },
            { repo.add("127.0.0.1") },
        )) {
            assertTrue(runCatching { action() }.exceptionOrNull() is LocalNetworkNotAllowedException)
        }
        assertEquals(emptyList<String>(), unit.commands)

        val demo = repo.addDemo("Demo unit")
        assertFalse(repo.needsNetworkPermission(demo))
        assertTrue(repo.apply(demo.airconId) { it.copy(power = true) }.power)

        networkAllowed = true
        assertFalse(repo.needsNetworkPermission(repo.units.value.units.first()))
        repo.state(ID)
        assertEquals(listOf("getAirconStat"), unit.commands)
    }

    private fun code(e: Throwable?) = (e as? WfRacException)?.code

    @Test
    fun `a unit with all account slots taken is written as the cloud operator, without taking a slot`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        unit.accounts.clear()
        unit.accounts += listOf("a", "b", "c", "d")
        repo.claim(ID)
        assertEquals(Writer.CLOUD, repository().stored().writer)

        assertTrue(repo.apply(ID) { it.copy(power = true) }.power)
        assertTrue(unit.state.power)
        assertEquals("aws", unit.lastWriter)
        assertEquals(4, unit.accounts.size)
        assertTrue(repo.diagnostics(ID, "1.0.1", "16", null).contains("Writes as: the cloud operator"))
    }

    @Test
    fun `a slot that has come free puts the unit back on AirLAN's account at the next start`() = runBlocking {
        unit.accounts += listOf("a", "b", "c", "d")
        repository().run { add("127.0.0.1"); claim(ID) }
        assertEquals(Writer.CLOUD, repository().stored().writer)

        unit.accounts -= "d"
        val restarted = repository()
        restarted.apply(ID) { it.copy(power = true) }
        assertEquals(Writer.AIRLAN, restarted.stored().writer)
        assertEquals(AIRLAN_OPERATOR_ID, unit.lastWriter)
        assertTrue(AIRLAN_OPERATOR_ID in unit.accounts)
    }

    @Test
    fun `a full unit that refuses the cloud operator too says it has no free slot`() = runBlocking {
        unit.acceptsCloud = false
        val repo = repository()
        repo.add("127.0.0.1")
        unit.accounts.clear()
        unit.accounts += listOf("a", "b", "c", "d")
        assertEquals(WfRacException.NO_ACCOUNT_SLOT, code(runCatching { repo.apply(ID) { it.copy(power = true) } }.exceptionOrNull()))
        assertFalse(unit.state.power)
    }

    @Test
    fun `claiming registers, and a claim that cannot reach the unit is left for the first write`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.claim(ID)
        assertEquals(setOf("updateAccountInfo"), unit.commands.filter { it == "updateAccountInfo" }.toSet())
        unit.close()
        repository().claim(ID) // no exception
    }

    @Test
    fun `another client holding the write lock is unit_busy, with the seconds it has left`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.claim(ID)
        unit.otherWrite()
        val e = runCatching { repo.apply(ID) { it.copy(power = true) } }.exceptionOrNull() as WfRacException
        assertEquals(WfRacException.UNIT_BUSY, e.code)
        assertTrue("${e.retryAfterS}", e.retryAfterS!! in 55..60)
        assertFalse(unit.state.power)
        assertTrue(slept.isEmpty())
    }

    @Test
    fun `a write lock that lapses soon is waited out, and the write goes through`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.claim(ID)
        unit.clock = clock / 1000
        unit.otherWrite(lockSeconds = 5)
        val waited = mutableListOf<Int>()
        assertTrue(repo.apply(ID, onWait = { waited += it }) { it.copy(power = true) }.power)
        assertEquals(listOf(5), waited)
        assertEquals(listOf(6_000L), slept)
        assertTrue(unit.state.power)
    }

    @Test
    fun `our own write lock does not keep us out`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID, waitUpToS = 0) { it.copy(power = true) }
        assertTrue(repo.apply(ID, waitUpToS = 0) { it.copy(presetTemp = 24.0) }.power)
        assertEquals(24.0, unit.state.presetTemp, 0.0)
    }

    @Test
    fun `an account removed behind our back is registered again`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = true) }
        unit.accounts.clear() // e.g. freed from another phone
        assertFalse(repo.apply(ID) { it.copy(power = false) }.power)
        assertEquals(2, unit.commands.count { it == "updateAccountInfo" })
    }

    @Test
    fun `a timer that meets a write lock retries once the lock has lapsed`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repo.apply(ID) { it.copy(power = true) }
        repo.setOffTimer(ID, 1)
        clock += 60_000L
        unit.clock = clock / 1000
        unit.otherWrite(lockSeconds = 50)
        assertEquals(Repository.TimerOutcome.Retrying(1), repo.fireOffTimer(ID))
        assertEquals(clock + 52_000L, storedTimer()!!.retryAt)
        clock = storedTimer()!!.dueAt
        assertEquals(Repository.TimerOutcome.Switched, repo.fireOffTimer(ID))
        assertFalse(unit.state.power)
    }

    @Test
    fun `every installation registers the one shared account, and forgetting leaves it`() = runBlocking {
        repository().add("127.0.0.1")
        repository().claim(ID)
        // A second phone: its own deviceId, the same account.
        val other = Files.createTempDirectory("airlan").toFile()
        try {
            val phone2 = Repository(
                UnitStore(File(other, "state.json")), RecordingTimers(), { emptyList() }, unit.port,
                clientIntervalMs = 0, now = { clock },
            )
            phone2.add("127.0.0.1")
            phone2.claim(ID)
        } finally {
            other.deleteRecursively()
        }
        assertEquals(setOf(AIRLAN_OPERATOR_ID), unit.accounts.toSet())
        repository().forget(ID)
        assertEquals(setOf(AIRLAN_OPERATOR_ID), unit.accounts.toSet())
        assertFalse(unit.commands.contains("deleteAccountInfo"))
    }

    /** A state file as AirLAN 0.1.1 left it: an account of its own, registered with the named unit. */
    private fun legacyInstall(name: String? = "Woonkamer") {
        File(dir, "state.json").writeText(
            JSONObject().put("deviceId", "airlan-1").put("operatorId", "legacy-op").put(
                "units",
                org.json.JSONArray().put(JSONObject().put("airconId", ID).put("name", name ?: JSONObject.NULL).put("host", "127.0.0.1").put("scheme", "HTTP")),
            ).toString(),
        )
        unit.accounts += "legacy-op"
    }

    @Test
    fun `an upgrade moves a unit from the old account to the shared one, even on a full unit`() = runBlocking {
        legacyInstall()
        unit.accounts += listOf("other-1", "other-2", "other-3")
        val repo = repository()
        repo.migrateAccounts()
        assertEquals(setOf("other-1", "other-2", "other-3", AIRLAN_OPERATOR_ID), unit.accounts.toSet())
        assertTrue(repository().units.value.units.single().accountMigrated)
        // Done once: later calls leave the unit alone.
        unit.commands.clear()
        repository().migrateAccounts()
        assertTrue(unit.commands.isEmpty())
        assertTrue(repo.apply(ID) { it.copy(power = true) }.power)
    }

    @Test
    fun `a unit out of reach is migrated when it is back`() = runBlocking {
        legacyInstall()
        val port = unit.port
        val accounts = unit.accounts.toSet()
        unit.close()
        repository().migrateAccounts()
        assertFalse(repository().units.value.units.single().accountMigrated)

        val back = FakeUnit(Codec.decode(liveFrame), port = port)
        try {
            back.accounts += accounts
            repository(port).migrateAccounts()
            assertEquals(setOf(AIRLAN_OPERATOR_ID), back.accounts.toSet())
            assertTrue(repository().units.value.units.single().accountMigrated)
        } finally {
            back.close()
        }
    }

    @Test
    fun `an old account that is gone already does not stop the migration, and unnamed units wait`() = runBlocking {
        legacyInstall(name = null)
        unit.accounts.clear()
        repository().migrateAccounts()
        assertTrue(unit.accounts.isEmpty())
        repository().rename(ID, "Woonkamer")
        repository().migrateAccounts()
        assertEquals(setOf(AIRLAN_OPERATOR_ID), unit.accounts.toSet())
    }

    @Test
    fun `a unit that moved is found again by mDNS`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        repository().units.value.units // stored
        // The unit is remembered at an address where nothing answers; mDNS knows better.
        UnitStore(File(dir, "state.json")).updateUnit(ID) { it.copy(host = "127.0.0.2") }
        announced = listOf(Announced(ID, "127.0.0.1"))
        val moved = repository()
        assertEquals(Codec.decode(liveFrame).presetTemp, moved.state(ID).presetTemp, 0.0)
        assertEquals("127.0.0.1", moved.units.value.units.single().host)
    }

    @Test
    fun `a scan adopts units that announce themselves by mDNS`() = runBlocking {
        announced = listOf(Announced(ID, "127.0.0.1"))
        assertEquals(1, repository().scan())
        assertEquals(listOf(ID), repository().units.value.units.map { it.airconId })
    }

    @Test(expected = NoUnitAtAddressException::class)
    fun `adding an address where no unit answers fails clearly`(): Unit = runBlocking {
        val closedPort = ServerSocket(0).use { it.localPort }
        repository(port = closedPort).add("127.0.0.1")
    }

    // Regression: a unit that answered slowly was searched for (mDNS, then a port scan of the
    // whole network every minute), which adds traffic to a module that takes one connection
    // at a time. A unit that accepts the connection is where it was.
    @Test
    fun `a unit that is slow to answer is not searched for`() = runBlocking {
        val silent = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (!silent.isClosed) {
                val s = try { silent.accept() } catch (e: IOException) { break }
                thread(isDaemon = true) { s.use { Thread.sleep(3000) } }
            }
        }
        try {
            repository().add("127.0.0.1")
            val repo = repository(port = silent.localPort, readTimeoutMs = 300)
            try {
                repo.state(ID)
                org.junit.Assert.fail("expected no answer")
            } catch (e: io.github.erdtsieck.airlan.wfrac.NoAnswerException) {
                // As expected.
            }
            assertEquals(0, announceCalls)
        } finally {
            silent.close()
        }
    }

    // Regression: a scan port-probed and re-adopted known units too, through connections of
    // its own, cutting across the requests their own clients were making.
    @Test
    fun `a scan leaves the addresses of known units to their own clients`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        val before = unit.connections
        val beforeCommands = unit.commands.size
        // A /30 around 127.0.0.2 makes 127.0.0.1 one of the addresses to probe.
        localAddresses = listOf(io.github.erdtsieck.airlan.discovery.LocalAddress("127.0.0.2", 30))
        announced = listOf(Announced(ID, "127.0.0.1"))
        assertEquals(1, repo.scan())
        // One connection: the known unit's own client asking its state, no probe, no getDeviceInfo.
        assertEquals(1, unit.connections - before)
        assertEquals(listOf("getAirconStat"), unit.commands.drop(beforeCommands))
    }

    @Test
    fun `a search from a unit that is gone does not count or touch the known units`() = runBlocking {
        val repo = repository()
        repo.add("127.0.0.1")
        localAddresses = listOf(io.github.erdtsieck.airlan.discovery.LocalAddress("127.0.0.2", 30))
        val before = unit.connections
        assertEquals(0, repo.scan(verifyKnown = false))
        assertEquals(before, unit.connections)
    }
}
