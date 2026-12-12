package app.wayout.engine

import app.wayout.proxy.ProxyLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Speed test, copied from Bettbox (appshubcc/Bettbox,
 * core/toolbox/speedtest.go and lib/pages/speed_test.dart, read line
 * by line) and adapted at the seam, golden rule:
 *
 * Copied: providers Apple (default), Cloudflare, Speedtest by Ookla;
 * Apple mensura config fetch and endpoint country/colo parse;
 * Cloudflare trace colo and __down/__up roads; Ookla server list,
 * parallel latency pick of the fastest server, latency.txt /
 * download?size= / upload roads; 20 latency samples, median delay,
 * jitter as mean absolute successive difference; 8 streams, 10 second
 * download and upload phases, 100 ms sampling, 1 second window live
 * speed, stable speed after the 0.3 ramp-up cut, loaded latency probe
 * every 400 ms; 25,000,000 byte transfer size; 8 second request
 * timeout; state pushed every 200 ms; gauge marks 0, 5, 10, 50, 100,
 * 250, 500, 750, 1000 Mbps piecewise.
 *
 * Upload counting follows LibreSpeed (librespeed/speedtest
 * speedtest_worker.js ulTest, read line by line): 3 upload streams
 * staggered 300 ms, 4 MiB upload blobs (its Chrome-mobile size), a
 * 3 second grace time for buffers to fill before measuring, then
 * the counter and clock reset so only steady-state wire rate
 * counts, never the socket-buffer fill spike. Download takes its
 * 1.5 second grace the same way. Bettbox's 8 simultaneous 25 MB
 * uploads counted as written measured the loopback SOCKS and core
 * buffers on device, 1.89 Gbps spike and hundreds of megabytes
 * written that the wire never carried at that rate.
 *
 * Iran data-frugal adaptation (user order, 2026-12-12): metered
 * Iranian data cannot carry Bettbox/LibreSpeed full-size tests
 * (the old shape wrote 200 MB upload rounds). Hard caps count
 * every byte actually moved, grace bytes included: download at
 * most 12 MiB, upload at most 6 MiB, one whole test under about
 * 18 MiB plus small latency/config bodies. Streams drop to
 * 4 download / 2 upload, upload blobs to 1 MiB, transfer
 * requests to 4 MB, grace to 0.8 s / 1.0 s, phases to 8 s max,
 * and a phase stops early once it holds enough measured
 * samples (2 s measured with 4 MiB download / 1.5 MiB upload
 * counted, or 4 s measured with 1 MiB counted). Constants
 * otherwise stay Bettbox/LibreSpeed as copied above.
 *
 * Named adaptations: Bettbox dials through its mihomo core; WayOut
 * dials every connection through the serving chain's internal SOCKS
 * inbound (CoreManager.SOCKS_PORT, domain targets only, no phone DNS),
 * so the test measures the chained exit and never leaks beside it.
 * HTTP/1.1 keep-alive connections replace Bettbox's Go client pool
 * (its h2/h3 roads are not copied; the SOCKS seam carries TCP only).
 * Latency is request-written to first response byte on a warm
 * connection, Bettbox's httptrace measure, minus its server-timing
 * dur when present. No direct mode: disconnected means no test.
 */
object SpeedTest {
    enum class Provider(val label: String) {
        APPLE("Apple"), CLOUDFLARE("Cloudflare"), SPEEDTEST("Speedtest"),
    }

    enum class Phase { CONNECTING, LATENCY, DOWNLOAD, UPLOAD, DONE, FAILED }

    data class State(
        val phase: Phase = Phase.CONNECTING,
        val speedBps: Double = 0.0,
        val progress: Float = 0f,
        val latencyMs: Double = 0.0,
        val jitterMs: Double = 0.0,
        val downloadBps: Double = 0.0,
        val uploadBps: Double = 0.0,
        val serverCountry: String = "",
        val serverCity: String = "",
        val serverColo: String = "",
        val serverSponsor: String = "",
        val error: String = "",
    )

    // Bettbox constants, unchanged, except the LibreSpeed load
    // shape below.
    // LibreSpeed xhr_dlMultistream / xhr_ulMultistream /
    // xhr_multistreamDelay / time_dlGraceTime / time_ulGraceTime /
    // xhr_ul_blob_megabytes (Chrome-mobile 4), unchanged.
    // Iran data-frugal shape, named adaptation above.
    private const val DOWNLOAD_STREAMS = 4
    private const val UPLOAD_STREAMS = 2
    private const val STREAM_STAGGER_MS = 300L
    private const val DOWNLOAD_GRACE_MS = 800L
    private const val UPLOAD_GRACE_MS = 1_000L
    private const val UPLOAD_BLOB_BYTES = 1L * 1024 * 1024
    private const val DOWNLOAD_CAP_BYTES = 12L * 1024 * 1024
    private const val UPLOAD_CAP_BYTES = 6L * 1024 * 1024
    private const val DOWNLOAD_ENOUGH_BYTES = 4L * 1024 * 1024
    private const val UPLOAD_ENOUGH_BYTES = 1_572_864L
    private const val ENOUGH_MEASURED_MS = 2_000L
    private const val ENOUGH_LATE_MS = 4_000L
    private const val ENOUGH_LATE_BYTES = 1L * 1024 * 1024
    private const val LATENCY_COUNT = 12
    private const val REQUEST_TIMEOUT_MS = 8_000
    private const val SAMPLE_INTERVAL_MS = 100L
    private const val PUSH_INTERVAL_MS = 200L
    private const val LOADED_INTERVAL_MS = 1_000L
    private const val RAMP_UP = 0.3
    private const val TRANSFER_BYTES = 4_000_000L
    private const val DURATION_MS = 8_000L
    private const val APPLE_CONFIG_URL = "https://mensura.cdn-apple.com/api/v1/gm/config"
    private const val CLOUDFLARE_HOST = "https://speed.cloudflare.com"
    private const val SPEEDTEST_SERVERS_URL =
        "https://www.speedtest.net/api/js/servers?engine=js&limit=10&https_functional=true"

    @Volatile
    var running: Boolean = false
        private set

    // Cancellation is generation-scoped: starting a new test
    // cancels the old generation only, and a finishing old test
    // can never clear the new test's running flag, close its
    // sockets, or push state over it.
    private val stateLock = Any()

    @Volatile
    private var generation = 0
    private val openSockets = ConcurrentHashMap<Socket, Int>()
    private var worker: Thread? = null

    private fun isCancelled(gen: Int): Boolean = gen != generation

    /** Starts one test through the serving SOCKS. [onState] fires on a worker thread. */
    fun start(provider: Provider, onState: (State) -> Unit) {
        synchronized(stateLock) {
            cancelLocked()
            val gen = ++generation
            running = true
            worker = thread(name = "wayout-speedtest", isDaemon = true) {
                Tester(provider, onState, gen).run()
            }
        }
    }

    /** Bettbox HandleCancelSpeedTest: cancel and close every road at once. */
    fun cancel() {
        synchronized(stateLock) { cancelLocked() }
    }

    private fun cancelIfCurrent(gen: Int) {
        synchronized(stateLock) {
            if (gen == generation) cancelLocked()
        }
    }

    private fun cancelLocked() {
        val old = generation
        generation++
        for ((socket, gen) in openSockets) {
            if (gen == old) {
                runCatching { socket.close() }
                openSockets.remove(socket)
            }
        }
        worker?.interrupt()
        worker = null
        running = false
    }

    private class Blocked : IOException("speed test blocked")

    private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

    private data class Target(
        val latencyUrl: String,
        val downloadUrl: String,
        val uploadUrl: String,
        val country: String = "",
        val city: String = "",
        val colo: String = "",
        val sponsor: String = "",
    )

    private class Tester(
        private val provider: Provider,
        private val onState: (State) -> Unit,
        private val gen: Int,
    ) {
        private fun isCancelled(): Boolean = SpeedTest.isCancelled(gen)

        private fun push(state: State) {
            if (!isCancelled()) runCatching { onState(state) }
        }
        @Volatile
        private var state = State()
        private val totalBytes = AtomicLong(0)
        // One deadline for the whole prepare road, redirects and
        // the Ookla retry included: a trickling provider cannot
        // hold CONNECTING past two request timeouts.
        private val prepareDeadlineMs = System.currentTimeMillis() + REQUEST_TIMEOUT_MS * 2L

        private fun prepareRemainingMs(): Int {
            val remaining = prepareDeadlineMs - System.currentTimeMillis()
            if (remaining <= 0) throw Blocked()
            return remaining.coerceAtMost(REQUEST_TIMEOUT_MS.toLong()).toInt()
        }

        fun run() {
            val pusher = thread(name = "wayout-speedtest-push", isDaemon = true) {
                while (!isCancelled() && running) {
                    push(state)
                    try {
                        Thread.sleep(PUSH_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
            try {
                execute()
                if (!isCancelled()) {
                    state = state.copy(phase = Phase.DONE, speedBps = 0.0, progress = 1f)
                }
            } catch (e: Exception) {
                if (!isCancelled()) {
                    state = state.copy(
                        phase = Phase.FAILED,
                        speedBps = 0.0,
                        error = when (e) {
                            is Blocked -> "Test server refused the test."
                            else -> "Speed test failed. Check the connection and try again."
                        },
                    )
                }
            } finally {
                pusher.interrupt()
                synchronized(stateLock) {
                    if (gen == generation) running = false
                }
                push(state)
            }
        }

        private fun execute() {
            val target = prepare()
            checkAlive()
            state = state.copy(
                serverCountry = target.country,
                serverCity = target.city,
                serverColo = target.colo,
                serverSponsor = target.sponsor,
            )

            state = state.copy(phase = Phase.LATENCY, progress = 0f, speedBps = 0.0)
            val samples = measureLatency(target)
            checkAlive()
            if (samples.isEmpty()) throw Blocked()
            val (latency, jitter) = latencyStats(samples)
            state = state.copy(latencyMs = latency, jitterMs = jitter)

            state = state.copy(phase = Phase.DOWNLOAD, progress = 0f, speedBps = 0.0)
            val download = measureLoad(target, upload = false) { conn, counter ->
                downloadWorker(conn, target.downloadUrl, counter)
            }
            checkAlive()
            if (download <= 0) throw Blocked()
            state = state.copy(downloadBps = download)

            state = state.copy(phase = Phase.UPLOAD, progress = 0f, speedBps = 0.0)
            val upload = measureLoad(target, upload = true) { conn, counter ->
                uploadWorker(conn, target.uploadUrl, counter)
            }
            checkAlive()
            // An empty upload is a failed test said plainly,
            // never a DONE sheet with a blank upload tile.
            if (upload <= 0) throw Blocked()
            state = state.copy(uploadBps = upload)
        }

        private fun checkAlive() {
            if (isCancelled()) throw IOException("cancelled")
            // Disconnect mid-test cancels: the serving SOCKS road is
            // gone, and nothing may fall back to a direct road.
            if (Engine.phase != Engine.Phase.CONNECTED) {
                cancelIfCurrent(gen)
                throw IOException("disconnected")
            }
        }

        // ---- Bettbox prepare roads ----

        private fun prepare(): Target = when (provider) {
            Provider.APPLE -> prepareApple()
            Provider.CLOUDFLARE -> prepareCloudflare()
            Provider.SPEEDTEST -> prepareSpeedtest()
        }

        private fun prepareApple(): Target {
            val (status, body) = fetchText(APPLE_CONFIG_URL, 64 * 1024)
            val config = runCatching { JSONObject(body) }.getOrNull()
            val urls = config?.optJSONObject("urls")
            val large = urls?.optString("large_https_download_url").orEmpty()
            val upload = urls?.optString("https_upload_url").orEmpty()
            if (status != 200 || large.isEmpty() || upload.isEmpty()) throw Blocked()
            val small = urls?.optString("small_https_download_url").orEmpty()
            val endpoint = config?.optString("test_endpoint").orEmpty()
            val (country, colo) = parseAppleEndpoint(endpoint)
            return Target(
                latencyUrl = small.ifEmpty { large },
                downloadUrl = large,
                uploadUrl = upload,
                country = country,
                colo = colo,
            )
        }

        private fun prepareCloudflare(): Target {
            val (status, body) = fetchText("$CLOUDFLARE_HOST/cdn-cgi/trace", 4096)
            val trace = parseTrace(body)
            if (status != 200 || trace["ip"].isNullOrEmpty()) throw Blocked()
            return Target(
                latencyUrl = "$CLOUDFLARE_HOST/__down?bytes=0",
                downloadUrl = "$CLOUDFLARE_HOST/__down?bytes=$TRANSFER_BYTES",
                uploadUrl = "$CLOUDFLARE_HOST/__up",
                colo = trace["colo"].orEmpty().uppercase(),
            )
        }

        private fun prepareSpeedtest(): Target {
            // Bettbox retries the whole pick once on failure.
            return try {
                prepareSpeedtestOnce()
            } catch (e: Exception) {
                checkAlive()
                prepareSpeedtestOnce()
            }
        }

        private fun prepareSpeedtestOnce(): Target {
            val (status, body) = fetchText(SPEEDTEST_SERVERS_URL, 256 * 1024)
            val servers = runCatching { JSONArray(body) }.getOrNull()
            if (status != 200 || servers == null || servers.length() == 0) throw Blocked()
            val hosts = ArrayList<JSONObject>()
            // Entry cap and thread cap are one: Bettbox asks for
            // limit=10, and a provider answering with thousands
            // of entries gets ten pick threads, never thousands.
            for (i in 0 until minOf(servers.length(), 10)) {
                val server = servers.optJSONObject(i) ?: continue
                // The host field is provider data: only a bare
                // hostname with an optional port may enter a URL,
                // never userinfo, a path, or a query smuggled in
                // to point the test at another road, and never a
                // private address in any spelling.
                if (isValidProviderHost(server.optString("host"))) hosts.add(server)
            }
            if (hosts.isEmpty()) throw Blocked()
            // Parallel latency pick, Bettbox measureSpeedtestNetServers.
            val latencies = DoubleArray(hosts.size) { -1.0 }
            val threads = hosts.mapIndexed { index, server ->
                thread(name = "wayout-speedtest-pick", isDaemon = true) {
                    runCatching {
                        val conn = Conn.open(
                            "https://${server.optString("host")}/latency.txt", gen,
                            prepareRemainingMs(),
                        )
                        conn.use {
                            val (rtt, code) = it.latencyOnce("https://${server.optString("host")}/latency.txt")
                            if (code == 200) latencies[index] = maxOf(rtt, 0.001)
                        }
                    }
                }
            }
            // One overall deadline for the pick, not one timeout
            // per server in sequence.
            val pickDeadline = minOf(
                System.currentTimeMillis() + REQUEST_TIMEOUT_MS, prepareDeadlineMs,
            )
            for (thread in threads) {
                val remaining = pickDeadline - System.currentTimeMillis()
                if (remaining <= 0) break
                thread.join(remaining)
            }
            if (threads.any { it.isAlive }) {
                for ((socket, socketGen) in openSockets) {
                    if (socketGen == gen) runCatching { socket.close() }
                }
                threads.forEach { it.join(500) }
            }
            var best = -1
            for (i in hosts.indices) {
                if (latencies[i] > 0 && (best < 0 || latencies[i] < latencies[best])) best = i
            }
            if (best < 0) throw Blocked()
            val server = hosts[best]
            val base = "https://${server.optString("host")}"
            return Target(
                latencyUrl = "$base/latency.txt",
                downloadUrl = "$base/download?size=$TRANSFER_BYTES",
                uploadUrl = "$base/upload",
                country = server.optString("cc").uppercase(),
                city = server.optString("name"),
                sponsor = server.optString("sponsor"),
            )
        }

        private fun isValidProviderHost(host: String): Boolean {
            if (host.isEmpty() || host.length > 259) return false
            val colon = host.lastIndexOf(':')
            val name = if (colon >= 0) host.substring(0, colon) else host
            if (colon >= 0) {
                val port = host.substring(colon + 1).toIntOrNull() ?: return false
                if (port !in 1..65535) return false
            }
            val lower = name.lowercase()
            return ProxyLink.isValidHost(lower) && !isPrivateProviderHost(lower)
        }

        private fun parseAppleEndpoint(host: String): Pair<String, String> {
            val label = host.substringBefore('-')
            if (label.length < 5 || label.take(5).any { it !in 'a'..'z' }) return "" to ""
            return label.substring(0, 2).uppercase() to label.substring(2, 5).uppercase()
        }

        private fun parseTrace(body: String): Map<String, String> {
            val result = HashMap<String, String>()
            for (rawLine in body.lineSequence()) {
                val line = rawLine.trim()
                val cut = line.indexOf('=')
                if (cut > 0) result[line.substring(0, cut)] = line.substring(cut + 1)
            }
            return result
        }

        private fun fetchText(url: String, limit: Int): Pair<Int, String> {
            // Bettbox's Go client follows redirects; the provider
            // config roads may answer with one. HTTPS only, five
            // hops, every hop through the serving SOCKS.
            var current = url
            var hops = 0
            while (true) {
                val conn = Conn.open(current, gen, prepareRemainingMs())
                val outcome = conn.use {
                    val head = it.request("GET", current, null, null)
                    val location = head.headers["location"]
                    if (head.status in REDIRECT_STATUSES && !location.isNullOrEmpty()) {
                        it.discardBody(head)
                        null to location
                    } else {
                        val body = it.readBodyBytes(head, limit)
                        totalBytes.addAndGet(body.size.toLong())
                        (head.status to body.toString(Charsets.UTF_8)) to null
                    }
                }
                outcome.first?.let { return it }
                if (++hops > 5) throw Blocked()
                current = runCatching { URI(current).resolve(outcome.second).toString() }
                    .getOrElse { throw Blocked() }
                if (!current.startsWith("https://")) throw Blocked()
            }
        }

        // ---- Bettbox measure roads ----

        private fun measureLatency(target: Target): List<Double> {
            val samples = ArrayList<Double>(LATENCY_COUNT)
            var conn: Conn? = null
            try {
                conn = Conn.open(target.latencyUrl, gen)
                for (i in 0 until LATENCY_COUNT) {
                    if (isCancelled()) break
                    try {
                        val (rtt, code) = conn!!.latencyOnce(target.latencyUrl)
                        if (code != 200) throw Blocked()
                        samples.add(rtt)
                    } catch (e: Exception) {
                        runCatching { conn?.close() }
                        conn = runCatching { Conn.open(target.latencyUrl, gen) }.getOrNull() ?: break
                    }
                    // Running median and jitter publish with
                    // every sample, so the delay phase shows
                    // its yellow data live instead of an empty
                    // gauge until the phase ends.
                    val (runningLatency, runningJitter) = latencyStats(samples)
                    state = state.copy(
                        progress = (i + 1).toFloat() / LATENCY_COUNT,
                        latencyMs = runningLatency,
                        jitterMs = runningJitter,
                    )
                }
            } finally {
                runCatching { conn?.close() }
            }
            return samples
        }

        /**
         * Phase byte counter with the LibreSpeed grace gate:
         * positive counts land only after the grace instant,
         * when write rate is wire rate and the buffer-fill
         * spike is past. Un-counts of rejected requests
         * always land. addAndGet returns the counted delta,
         * so a worker un-counts exactly what it counted and
         * the counter never dives below its true post-grace
         * total on a rejection.
         */
        /** Thrown when the Iran hard cap is reached: phase done, not failed. */
        private class BudgetReached : IOException("data cap reached")

        private class PhaseCounter(
            private val graceDoneAtNanos: Long,
            private val capBytes: Long,
        ) {
            private val value = AtomicLong(0)
            // Every byte actually moved, grace included: the
            // hard cap is on real data, not measured data.
            private val actual = AtomicLong(0)

            fun addAndGet(delta: Long): Long {
                if (delta > 0) {
                    if (actual.addAndGet(delta) > capBytes) throw BudgetReached()
                    if (System.nanoTime() < graceDoneAtNanos) return 0L
                } else if (delta < 0) {
                    // Rejected bytes were still moved on the
                    // wire, so actual never un-counts; only the
                    // measured counter backs out.
                }
                value.addAndGet(delta)
                return delta
            }

            fun get(): Long = value.get()
            fun actualBytes(): Long = actual.get()
            fun capReached(): Boolean = actual.get() >= capBytes
        }

        private fun measureLoad(
            target: Target,
            upload: Boolean,
            worker: (Conn, PhaseCounter) -> Unit,
        ): Double {
            // LibreSpeed grace: buffers fill first, counting
            // starts after. The counter the workers feed counts
            // only bytes moved after the grace instant, gated
            // here, so the buffer-fill spike never enters a
            // sample. Total session bytes still count every
            // byte actually written or read.
            val graceMs = if (upload) UPLOAD_GRACE_MS else DOWNLOAD_GRACE_MS
            val streamCount = if (upload) UPLOAD_STREAMS else DOWNLOAD_STREAMS
            val phaseUrl = if (upload) target.uploadUrl else target.downloadUrl
            val graceDoneAtNanos = System.nanoTime() + graceMs * 1_000_000L
            val counter = PhaseCounter(
                graceDoneAtNanos,
                if (upload) UPLOAD_CAP_BYTES else DOWNLOAD_CAP_BYTES,
            )
            val failures = AtomicInteger(0)
            val deadline = System.nanoTime() + DURATION_MS * 1_000_000L
            // Every connection of this phase is registered so the
            // phase end closes them all at once: a trickling
            // server cannot hold a stream thread past the phase.
            val phaseConns = ConcurrentHashMap.newKeySet<Conn>()
            // Phase-end sweep gate: once the sweep starts, no
            // stream may open a connection the sweep already
            // passed, or it would block past the phase unclosed.
            val phaseLock = Any()
            var phaseClosed = false
            fun openPhase(url: String): Conn {
                val conn = Conn.open(url, gen)
                synchronized(phaseLock) {
                    if (phaseClosed) {
                        runCatching { conn.close() }
                        throw IOException("phase over")
                    }
                    phaseConns.add(conn)
                }
                return conn
            }
            val streams = (0 until streamCount).map { streamIndex ->
                thread(name = "wayout-speedtest-load", isDaemon = true) {
                    // LibreSpeed xhr_multistreamDelay: streams
                    // stagger so they do not end together and
                    // the buffer fill spreads over the grace.
                    if (streamIndex > 0) {
                        try {
                            Thread.sleep(STREAM_STAGGER_MS * streamIndex)
                        } catch (ie: InterruptedException) {
                            return@thread
                        }
                    }
                    var conn: Conn? = null
                    try {
                        while (!isCancelled() && System.nanoTime() < deadline) {
                            try {
                                // The phase URL's own host: the
                                // upload phase opens the upload
                                // host, never posts the upload
                                // path to the download host.
                                val open = conn ?: openPhase(phaseUrl).also { conn = it }
                                worker(open, counter)
                            } catch (e: Exception) {
                                conn?.let { phaseConns.remove(it) }
                                runCatching { conn?.close() }
                                conn = null
                                if (e is BudgetReached || counter.capReached()) break
                                if (isCancelled() || System.nanoTime() >= deadline) break
                                if (failures.incrementAndGet() > streamCount * 3) break
                                try {
                                    Thread.sleep(200)
                                } catch (ie: InterruptedException) {
                                    break
                                }
                            }
                        }
                    } finally {
                        conn?.let { phaseConns.remove(it) }
                        runCatching { conn?.close() }
                    }
                }
            }
            // Loaded latency probe beside the load, Bettbox 400 ms.
            val probe = thread(name = "wayout-speedtest-probe", isDaemon = true) {
                var conn: Conn? = null
                try {
                    while (!isCancelled() && System.nanoTime() < deadline) {
                        Thread.sleep(LOADED_INTERVAL_MS)
                        try {
                            val open = conn ?: openPhase(target.latencyUrl).also { conn = it }
                            open.latencyOnce(target.latencyUrl)
                        } catch (e: Exception) {
                            conn?.let { phaseConns.remove(it) }
                            runCatching { conn?.close() }
                            conn = null
                        }
                    }
                } catch (e: InterruptedException) {
                    // Phase over.
                } finally {
                    conn?.let { phaseConns.remove(it) }
                    runCatching { conn?.close() }
                }
            }

            // LibreSpeed resets startT and totLoaded when the
            // grace ends: the sample clock starts at grace end,
            // progress still spans the whole phase.
            val start = graceDoneAtNanos
            val phaseStart = start - graceMs * 1_000_000L
            val samples = ArrayList<Pair<Long, Long>>()
            samples.add(0L to 0L)
            try {
                while (!isCancelled() && System.nanoTime() < deadline) {
                    Thread.sleep(SAMPLE_INTERVAL_MS)
                    val now = System.nanoTime()
                    val atMs = (now - start) / 1_000_000L
                    if (atMs >= 0) samples.add(atMs to counter.get())
                    state = state.copy(
                        speedBps = if (atMs < 0) 0.0 else windowSpeed(samples, 1000L),
                        progress = ((now - phaseStart) / 1_000_000L).toFloat()
                            .div(DURATION_MS).coerceIn(0f, 1f),
                    )
                    if (Engine.phase != Engine.Phase.CONNECTED) cancelIfCurrent(gen)
                    // Iran adaptive stop: hard cap, or enough
                    // measured samples to name a speed honestly.
                    val enoughBytes =
                        if (upload) UPLOAD_ENOUGH_BYTES else DOWNLOAD_ENOUGH_BYTES
                    if (counter.capReached() ||
                        (atMs >= ENOUGH_MEASURED_MS && counter.get() >= enoughBytes) ||
                        (atMs >= ENOUGH_LATE_MS && counter.get() >= ENOUGH_LATE_BYTES)
                    ) {
                        break
                    }
                }
            } finally {
                synchronized(phaseLock) { phaseClosed = true }
                samples.add(
                    ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(0L) to counter.get(),
                )
                for (conn in phaseConns) runCatching { conn.close() }
                phaseConns.clear()
                probe.interrupt()
                // One join budget for all streams together.
                val joinDeadline = System.currentTimeMillis() + 2_000
                for (stream in streams) {
                    val remaining = joinDeadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    stream.join(remaining)
                }
                probe.join(500)
                // Second sweep: anything registered while the
                // first sweep ran closes now, not at socket
                // timeout.
                for (conn in phaseConns) runCatching { conn.close() }
                phaseConns.clear()
            }
            val stable = stableSpeed(samples)
            if (stable > 0) return stable
            // Cap reached inside grace on a fast road: counted
            // samples hold almost nothing, but actual bytes over
            // elapsed phase time is a true lower-bound rate.
            val elapsedSec =
                ((System.nanoTime() - phaseStart) / 1_000_000L).coerceAtLeast(1L) / 1000.0
            return counter.actualBytes() * 8.0 / elapsedSec
        }

        private fun downloadWorker(conn: Conn, url: String, counter: PhaseCounter) {
            var current = url
            var hops = 0
            while (true) {
                val head = conn.request("GET", current, null, null)
                if (head.status in REDIRECT_STATUSES) {
                    conn.discardBody(head)
                    val location = head.headers["location"] ?: throw Blocked()
                    if (++hops > 5) throw Blocked()
                    val next = runCatching { URI(current).resolve(location) }
                        .getOrElse { throw Blocked() }
                    // The keep-alive road follows same-host hops
                    // only; a cross-host hop refuses plainly
                    // instead of dialing beside the test road.
                    if (next.scheme != "https" || next.host != conn.host ||
                        (if (next.port == -1) 443 else next.port) != conn.port
                    ) {
                        throw Blocked()
                    }
                    current = next.toString()
                    continue
                }
                if (head.status != 200) throw Blocked()
                conn.streamBody(head) { n ->
                    counter.addAndGet(n)
                    totalBytes.addAndGet(n)
                }
                return
            }
        }

        private fun uploadWorker(conn: Conn, url: String, counter: PhaseCounter) {
            // LibreSpeed blob size, counted as written after
            // the grace gate in measureLoad. A rejected upload
            // un-counts exactly the post-grace bytes it
            // counted: a 403 or 413 body of zeros is not
            // upload speed, and un-counting grace bytes that
            // never counted drove the counter negative and
            // the final upload tile blank on device.
            var counted = 0L
            var written = 0L
            val head = try {
                conn.request("POST", url, UPLOAD_BLOB_BYTES) { n ->
                    written += n
                    counted += counter.addAndGet(n)
                    totalBytes.addAndGet(n)
                }
            } catch (e: BudgetReached) {
                throw e
            } catch (e: Exception) {
                // A write that died mid-request was never
                // accepted either; un-count it the same way,
                // unless the phase itself ended under it.
                if (!isCancelled()) {
                    counter.addAndGet(-counted)
                    totalBytes.addAndGet(-written)
                }
                throw e
            }
            try {
                conn.discardBody(head)
            } catch (e: Exception) {
                if (head.status !in 200..299) {
                    counter.addAndGet(-counted)
                    totalBytes.addAndGet(-written)
                }
                throw e
            }
            if (head.status !in 200..299) {
                counter.addAndGet(-counted)
                totalBytes.addAndGet(-written)
                throw Blocked()
            }
        }

        private fun windowSpeed(samples: List<Pair<Long, Long>>, windowMs: Long): Double {
            if (samples.size < 2) return 0.0
            val last = samples.last()
            var first = samples.first()
            for (i in samples.size - 2 downTo 0) {
                first = samples[i]
                if (last.first - samples[i].first >= windowMs) break
            }
            val elapsed = (last.first - first.first) / 1000.0
            if (elapsed <= 0) return 0.0
            return ((last.second - first.second).coerceAtLeast(0L)) * 8.0 / elapsed
        }

        private fun stableSpeed(samples: List<Pair<Long, Long>>): Double {
            if (samples.size < 2) return 0.0
            val last = samples.last()
            val cut = (last.first * RAMP_UP).toLong()
            var first = samples.first()
            for (sample in samples) {
                if (sample.first >= cut) {
                    first = sample
                    break
                }
            }
            val elapsed = (last.first - first.first) / 1000.0
            if (elapsed <= 0) return 0.0
            return ((last.second - first.second).coerceAtLeast(0L)) * 8.0 / elapsed
        }

        private fun latencyStats(samples: List<Double>): Pair<Double, Double> {
            if (samples.size < 2) return median(samples) to 0.0
            var total = 0.0
            for (i in 1 until samples.size) total += abs(samples[i] - samples[i - 1])
            return median(samples) to total / (samples.size - 1)
        }

        private fun median(values: List<Double>): Double {
            if (values.isEmpty()) return 0.0
            val sorted = values.sorted()
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2 else sorted[middle]
        }
    }

    /**
     * Provider data may not point the test at the phone's own
     * network: private literals in every spelling a resolver
     * might reinterpret (inet_aton, hex, expanded or mapped
     * IPv6, NAT64) and local names refuse. The SOCKS road
     * resolves names at the exit, so a public name answering
     * private there is beyond this check; literals are not.
     */
    private fun isPrivateProviderHost(host: String): Boolean {
        val h = host.removeSuffix(".").removeSurrounding("[", "]")
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") ||
            h.endsWith(".internal") || h.endsWith(".home.arpa") ||
            h.endsWith(".lan") || !h.contains('.') && !h.contains(':')
        ) {
            // Single-label names included, unless the label
            // is a numeric address form handled below.
            if (parseInetAton(h) == null) return true
        }
        if (h.contains(':')) {
            val groups = parseIpv6Groups(h) ?: return true
            if (groups.all { it == 0 }) return true
            if (groups[7] == 1 && groups.take(7).all { it == 0 }) return true
            if (groups[0] in 0xFE80..0xFEBF || groups[0] in 0xFC00..0xFDFF ||
                groups[0] >= 0xFF00
            ) {
                return true
            }
            if (groups.take(5).all { it == 0 } && (groups[5] == 0xFFFF || groups[5] == 0)) {
                return isPrivateIpv4((groups[6].toLong() shl 16) or groups[7].toLong())
            }
            if (groups[0] == 0x0064 && groups[1] == 0xFF9B) {
                return isPrivateIpv4((groups[6].toLong() shl 16) or groups[7].toLong())
            }
            if (groups[0] == 0x2002) {
                return isPrivateIpv4((groups[1].toLong() shl 16) or groups[2].toLong())
            }
            return false
        }
        val v4 = parseInetAton(h)
        if (v4 != null) return isPrivateIpv4(v4)
        return h.all { it.isDigit() || it == '.' } ||
            (h.startsWith("0x") && h.drop(2).all { it in "0123456789abcdef" })
    }

    private fun isPrivateIpv4(v: Long): Boolean {
        val a = (v shr 24) and 0xFF
        val b = (v shr 16) and 0xFF
        return a == 0L || a == 10L || a == 127L || a >= 224L ||
            (a == 172L && b in 16L..31L) || (a == 192L && b == 168L) ||
            (a == 169L && b == 254L) || (a == 100L && b in 64L..127L) ||
            (a == 192L && b == 0L) || (a == 198L && b in 18L..19L)
    }

    private fun parseInetAton(host: String): Long? {
        if (host.isEmpty()) return null
        val parts = host.split('.')
        if (parts.size > 4) return null
        val values = LongArray(parts.size)
        for ((i, part) in parts.withIndex()) {
            if (part.isEmpty()) return null
            val value = when {
                part.startsWith("0x") -> part.drop(2).takeIf { it.isNotEmpty() }
                    ?.toLongOrNull(16)
                part.length > 1 && part[0] == '0' -> part.toLongOrNull(8)
                else -> part.takeIf { p -> p.all { it.isDigit() } }?.toLongOrNull()
            } ?: return null
            if (value < 0) return null
            values[i] = value
        }
        for (i in 0 until values.size - 1) if (values[i] > 0xFF) return null
        val lastBits = (4 - (values.size - 1)) * 8
        if (values.last() >= (1L shl lastBits)) return null
        var result = values.last()
        for (i in 0 until values.size - 1) {
            result = result or (values[i] shl (24 - i * 8))
        }
        return result
    }

    private fun parseIpv6Groups(host: String): IntArray? {
        var text = host
        var tail = IntArray(0)
        if (text.contains('.')) {
            val cut = text.lastIndexOf(':')
            if (cut < 0) return null
            val v4 = parseInetAton(text.substring(cut + 1)) ?: return null
            tail = intArrayOf(((v4 shr 16) and 0xFFFF).toInt(), (v4 and 0xFFFF).toInt())
            text = text.substring(0, cut)
            if (text.endsWith(":")) text += ":"
        }
        fun side(part: String): IntArray? {
            if (part.isEmpty()) return IntArray(0)
            val pieces = part.split(':')
            val out = IntArray(pieces.size)
            for ((i, piece) in pieces.withIndex()) {
                if (piece.isEmpty() || piece.length > 4) return null
                out[i] = piece.toIntOrNull(16) ?: return null
            }
            return out
        }
        val doubleAt = text.indexOf("::")
        if (doubleAt < 0) {
            val groups = side(text) ?: return null
            if (groups.size + tail.size != 8) return null
            return groups + tail
        }
        if (text.indexOf("::", doubleAt + 2) >= 0) return null
        val left = side(text.substring(0, doubleAt)) ?: return null
        val right = side(text.substring(doubleAt + 2)) ?: return null
        val missing = 8 - left.size - right.size - tail.size
        if (missing < 1) return null
        return left + IntArray(missing) + right + tail
    }


    /**
     * One keep-alive HTTPS connection through the serving SOCKS.
     * SOCKS greeting and domain CONNECT copied from SocksHttp, the
     * app's proven road; TLS SNI plus HTTPS endpoint identification
     * the same.
     */
    private class Conn private constructor(
        private val socket: SSLSocket,
        private val rawSocket: Socket,
        val host: String,
        val port: Int,
        private val gen: Int,
    ) : AutoCloseable {
        private val input = socket.getInputStream()
        private val output = socket.getOutputStream()
        private val buffer = ByteArray(64 * 1024)
        private var bufPos = 0
        private var bufLen = 0

        class Head(val status: Int, val headers: Map<String, String>)

        companion object {
            fun open(url: String, gen: Int, timeoutMs: Int = REQUEST_TIMEOUT_MS): Conn {
                val uri = URI(url)
                val host = uri.host ?: throw IOException("bad url")
                val port = if (uri.port == -1) 443 else uri.port
                if (uri.scheme != "https" || uri.userInfo != null || uri.fragment != null ||
                    port !in 1..65535 || !ProxyLink.isValidHost(host.lowercase()) ||
                    isPrivateProviderHost(host.lowercase())
                ) {
                    throw IOException("bad url")
                }
                val timeout = timeoutMs.coerceIn(1, REQUEST_TIMEOUT_MS)
                if (isCancelled(gen)) throw IOException("cancelled")
                val raw = Socket()
                try {
                    openSockets[raw] = gen
                    if (isCancelled(gen)) throw IOException("cancelled")
                    raw.connect(InetSocketAddress("127.0.0.1", CoreManager.SOCKS_PORT), timeout)
                    raw.soTimeout = timeout
                    val out = raw.getOutputStream()
                    val input = raw.getInputStream()
                    out.write(byteArrayOf(0x05, 0x01, 0x00))
                    out.flush()
                    val greeting = readRaw(input, 2)
                    if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
                        throw IOException("SOCKS greeting refused")
                    }
                    val hostBytes = host.toByteArray(Charsets.UTF_8)
                    if (hostBytes.isEmpty() || hostBytes.size > 255) throw IOException("host out of range")
                    val request = ByteArrayOutputStream()
                    request.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
                    request.write(hostBytes)
                    request.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
                    out.write(request.toByteArray())
                    out.flush()
                    val head = readRaw(input, 4)
                    if (head[1] != 0x00.toByte()) throw IOException("SOCKS connect failed")
                    when (head[3].toInt()) {
                        0x01 -> readRaw(input, 4 + 2)
                        0x03 -> {
                            val len = readRaw(input, 1)[0].toInt() and 0xFF
                            readRaw(input, len + 2)
                        }
                        0x04 -> readRaw(input, 16 + 2)
                        else -> throw IOException("SOCKS bad address type")
                    }
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(raw, host, port, true) as SSLSocket
                    val params: SSLParameters = ssl.sslParameters
                    if (!Cleanness.isValidIpLiteral(host)) {
                        params.serverNames = listOf(SNIHostName(host))
                    }
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                    ssl.soTimeout = timeout
                    ssl.startHandshake()
                    return Conn(ssl, raw, host, port, gen)
                } catch (e: Exception) {
                    openSockets.remove(raw)
                    runCatching { raw.close() }
                    throw e
                }
            }

            private fun readRaw(input: java.io.InputStream, count: Int): ByteArray {
                val buf = ByteArray(count)
                var read = 0
                while (read < count) {
                    val n = input.read(buf, read, count - read)
                    if (n < 0) throw IOException("stream closed early")
                    read += n
                }
                return buf
            }
        }

        override fun close() {
            // The registry key is the raw socket; removing the
            // TLS wrapper instead would leak one entry per
            // connection for the life of the process.
            openSockets.remove(rawSocket)
            runCatching { socket.close() }
        }

        private fun pathOf(url: String): String {
            val uri = URI(url)
            return buildString {
                append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.rawQuery?.let {
                    append('?')
                    append(it)
                }
            }
        }

        /**
         * Writes one request and reads the response head. With
         * [bodyBytes] set, streams that many payload bytes first and
         * counts them through [onBytes] as written, Bettbox's upload
         * reader counting.
         */
        fun request(method: String, url: String, bodyBytes: Long?, onBytes: ((Long) -> Unit)?): Head {
            writeRequestHead(method, url, bodyBytes)
            if (bodyBytes != null) writePayload(bodyBytes, onBytes)
            return readHead()
        }

        /** Bettbox latencyOnce: written to first byte, server-timing subtracted. */
        fun latencyOnce(url: String): Pair<Double, Int> {
            writeRequestHead("GET", url, null)
            val wrote = System.nanoTime()
            val first = readByte()
            if (first < 0) throw IOException("empty response")
            val firstAt = System.nanoTime()
            val head = readHeadRest(first)
            discardBody(head)
            var rtt = (firstAt - wrote) / 1_000_000.0 - parseServerTiming(head.headers["server-timing"])
            if (rtt <= 0) rtt = (firstAt - wrote) / 1_000_000.0
            return rtt to head.status
        }

        private fun parseServerTiming(header: String?): Double {
            if (header == null) return 0.0
            for (part in header.split(';', ',')) {
                val cut = part.trim().indexOf('=')
                if (cut > 0 && part.trim().substring(0, cut) == "dur") {
                    val dur = part.trim().substring(cut + 1).toDoubleOrNull() ?: return 0.0
                    return dur.coerceIn(0.0, REQUEST_TIMEOUT_MS.toDouble())
                }
            }
            return 0.0
        }

        private fun writeRequestHead(method: String, url: String, bodyBytes: Long?) {
            val hostForHeader = if (host.contains(':')) "[$host]" else host
            val hostHeader = if (port == 443) hostForHeader else "$hostForHeader:$port"
            val head = buildString {
                append("$method ${pathOf(url)} HTTP/1.1\r\n")
                append("Host: $hostHeader\r\n")
                append("User-Agent: WayOut\r\n")
                append("Accept: */*\r\n")
                append("Accept-Encoding: identity\r\n")
                if (bodyBytes != null) {
                    append("Content-Type: application/octet-stream\r\n")
                    append("Content-Length: $bodyBytes\r\n")
                }
                append("\r\n")
            }
            output.write(head.toByteArray(Charsets.UTF_8))
            output.flush()
        }

        private val payload = ByteArray(64 * 1024)

        private fun writePayload(total: Long, onBytes: ((Long) -> Unit)?) {
            var remaining = total
            while (remaining > 0) {
                if (isCancelled(gen)) throw IOException("cancelled")
                val chunk = minOf(payload.size.toLong(), remaining).toInt()
                output.write(payload, 0, chunk)
                remaining -= chunk
                onBytes?.invoke(chunk.toLong())
            }
            output.flush()
        }

        private fun readByte(): Int {
            if (bufPos >= bufLen) {
                bufLen = input.read(buffer)
                bufPos = 0
                if (bufLen < 0) return -1
            }
            return buffer[bufPos++].toInt() and 0xFF
        }

        private fun readInto(out: ByteArray, offset: Int, length: Int): Int {
            if (bufPos < bufLen) {
                val n = minOf(length, bufLen - bufPos)
                System.arraycopy(buffer, bufPos, out, offset, n)
                bufPos += n
                return n
            }
            if (length >= buffer.size) return input.read(out, offset, length)
            bufLen = input.read(buffer)
            bufPos = 0
            if (bufLen < 0) return -1
            val n = minOf(length, bufLen)
            System.arraycopy(buffer, 0, out, offset, n)
            bufPos = n
            return n
        }

        private fun readLine(firstByte: Int = -1): String? {
            val bytes = ByteArrayOutputStream()
            if (firstByte >= 0) bytes.write(firstByte)
            while (true) {
                val b = readByte()
                if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
                if (b == '\n'.code) break
                bytes.write(b)
                if (bytes.size() > 64 * 1024) throw IOException("header line too long")
            }
            return bytes.toString(Charsets.UTF_8.name()).trimEnd('\r')
        }

        private fun readHead(): Head {
            val statusLine = readLine() ?: throw IOException("empty response")
            return readHeadFrom(statusLine)
        }

        private fun readHeadRest(firstByte: Int): Head {
            val statusLine = readLine(firstByte) ?: throw IOException("empty response")
            return readHeadFrom(statusLine)
        }

        private fun readHeadFrom(statusLine: String): Head {
            // Interim 1xx heads carry no body and are not the
            // answer (100 Continue, 103 Early Hints): read past
            // them to the real head, a few at most.
            var line = statusLine
            var interim = 0
            while (true) {
                if (!line.startsWith("HTTP/")) throw IOException("bad status line")
                val status = line.split(' ').getOrNull(1)?.toIntOrNull()
                    ?.takeIf { it in 100..599 } ?: throw IOException("bad status line")
                val headers = readHeaders(line)
                if (status in 100..199) {
                    if (status == 101 || ++interim > 4) throw IOException("bad status line")
                    line = readLine() ?: throw IOException("empty response")
                    continue
                }
                return Head(status, headers)
            }
        }

        private fun readHeaders(statusLine: String): Map<String, String> {
            val headers = HashMap<String, String>()
            var lines = 0
            var headBytes = statusLine.length
            while (true) {
                if (++lines > 200) throw IOException("too many headers")
                val line = readLine() ?: throw IOException("head cut short")
                headBytes += line.length + 2
                if (headBytes > 256 * 1024) throw IOException("head too large")
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            return headers
        }

        fun readBodyBytes(head: Head, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            streamBodyFramed(head, limit.toLong()) { chunk, n -> out.write(chunk, 0, n) }
            return out.toByteArray()
        }

        fun discardBody(head: Head) {
            streamBody(head) { }
        }

        fun streamBody(head: Head, onBytes: (Long) -> Unit) {
            streamBodyFramed(head, Long.MAX_VALUE) { _, n -> onBytes(n.toLong()) }
        }

        private fun streamBodyFramed(head: Head, cap: Long, sink: (ByteArray, Int) -> Unit) {
            // 204, 205 and 304 carry no body by definition; a
            // Content-Length or chunked header beside them is
            // framing junk that must not eat the next response
            // on this keep-alive road.
            if (head.status == 204 || head.status == 205 || head.status == 304) return
            val encoding = head.headers["transfer-encoding"]?.lowercase().orEmpty()
            val scratch = ByteArray(64 * 1024)
            var total = 0L
            fun emit(n: Int) {
                total += n
                if (total > cap) throw IOException("body over cap")
                sink(scratch, n)
            }
            if (encoding.contains("chunked")) {
                while (true) {
                    val sizeLine = readLine() ?: throw IOException("chunk cut short")
                    val size = sizeLine.trim().substringBefore(';').toIntOrNull(16)
                        ?: throw IOException("bad chunk size")
                    if (size < 0) throw IOException("bad chunk size")
                    if (size == 0) {
                        var trailers = 0
                        while (true) {
                            if (++trailers > 200) throw IOException("too many trailers")
                            val trailer = readLine() ?: return
                            if (trailer.isEmpty()) return
                        }
                    }
                    var remaining = size
                    while (remaining > 0) {
                        val n = readInto(scratch, 0, minOf(scratch.size, remaining))
                        if (n < 0) throw IOException("body cut short")
                        emit(n)
                        remaining -= n
                    }
                    val end = readLine()
                    if (end == null || end.isNotEmpty()) throw IOException("bad chunk end")
                }
            }
            val length = head.headers["content-length"]?.toLongOrNull()
            if (length != null) {
                if (length < 0) throw IOException("bad content length")
                var remaining = length
                while (remaining > 0) {
                    val n = readInto(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                    if (n < 0) throw IOException("body cut short")
                    emit(n)
                    remaining -= n
                }
                return
            }
            while (true) {
                val n = readInto(scratch, 0, scratch.size)
                if (n < 0) return
                emit(n)
            }
        }
    }
}
