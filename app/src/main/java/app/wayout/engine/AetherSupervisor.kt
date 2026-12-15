package app.wayout.engine

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Supervises the Aether core as a subprocess, following PattNG's practice:
 * the binary from the app native library directory, identity files in a
 * private working directory named through environment variables, explicit
 * arguments, readiness judged by a SOCKS greeting answer on one held
 * connection, and no app-level reconnect loop (Aether owns reconnect,
 * cooldown and reprovisioning). The MASQUE SNI is rotated through the
 * working list on start failure. The author's channel post 258 split
 * the first name by firewall: grok.com first on MCI, chatgpt.com
 * first on Irancell (and everywhere the network is not known MCI).
 *
 * Every start and stop is serialized on one fair lock, PattNG's
 * single-thread lifecycle executor reduced to our single process: a
 * start asked for while another is running queues behind it instead of
 * spawning a rival. The 2026-12-10 01:02 log showed why: the health
 * check's dead-process restart and the user's connect ran two start
 * loops at once, each killing the other's process about every half
 * second, twelve starts in three seconds, entry declared down on a
 * network where Aether only needed to be left alone.
 */
object AetherSupervisor {
    const val PORT = 10819

    /**
     * One (SNI, fingerprint) attempt's budget before the rotation moves
     * on. Healthy networks in the session logs established in 7 to 50 s;
     * 120 s leaves a slow hunt more than twice the worst of those, while
     * a refused shape is not left hunting for the five minutes the
     * 2026-12-10 01:36 log showed. The data-plane drop evidence below
     * usually ends a refused attempt long before the budget does.
     */
    private const val ATTEMPT_BUDGET_MS = 120_000L

    /**
     * Smart rotation evidence windows, read from the device logs
     * (2026-12-09 to 2026-12-13, 206 scans). When the SNI and
     * fingerprint pass the firewall, the prober's candidate-ok
     * ping lines appear almost at once: first candidate median
     * 1.5 s after the scan line, nine of ten inside 10 s. When
     * they do not pass, Aether usually declares it itself inside
     * a second ("no usable MASQUE gateway found"), and the rest
     * produce no candidate at all. So a scan with no candidate
     * after two per-probe cycles (per_probe=6 s in its own scan
     * line) is a refused hello, not a slow one, and the rotation
     * moves to the next SNI instead of burning the attempt
     * budget. The deep pass below retests the leading names
     * with a long window for the rare slow network (first
     * candidate at 45 s once in the logs), so a quick refusal
     * is a deferral, never a final verdict on a name.
     */
    private const val NO_CANDIDATE_QUICK_MS = 12_000L
    private const val NO_CANDIDATE_DEEP_MS = 45_000L

    /**
     * A quick attempt with no positive evidence at all (no
     * candidate ping, no TLS) ends here even when the scan has
     * not started, for example identity provisioning retrying
     * against a refused hello. Positive evidence earns the
     * full attempt budget: selection finalizing alone takes
     * about 20 s in the logs after the candidate target.
     */
    private const val NO_EVIDENCE_QUICK_MS = 45_000L

    /**
     * The whole start's bound across every rotation attempt.
     * Eight SNIs times five fingerprints at the attempt budget
     * alone was a worst case near an hour of connecting with
     * no verdict. Ten minutes is five full attempt budgets:
     * the learned winner and the early evidence (process death,
     * data-plane drops) end most attempts far sooner, and a
     * network refusing everything gets an honest failure
     * inside this bound instead of an hour of hunting. Named
     * adaptation: PattNG leaves the pick to its user and has
     * no rotation to bound.
     */
    private const val TOTAL_BUDGET_MS = 600_000L

    /**
     * The pinned-endpoint attempt's budget. PattNG's session command
     * names the profile endpoint with --peer and the core connects
     * straight to it, no scan: that is its 2 to 3 second reconnect.
     * WayOut keeps the endpoint the same way, per network, from the
     * core's own selected-gateway line, exactly as PattNG's scanner
     * saves it into the profile. The one seam adaptation: PattNG's
     * user rescans by hand when the endpoint dies, WayOut has no hand
     * in the loop, so a pinned attempt that has not greeted inside
     * this budget is killed and respawned endpoint-less, the scan
     * PattNG's scanner runs, and the gateway it selects becomes the
     * remembered endpoint. A live endpoint greets in seconds; 20 s
     * leaves validation its full room and still bounds a corpse.
     */
    private const val PINNED_BUDGET_MS = 20_000L

    /** Data-plane drop reports in one attempt that end it early for the rotation. */
    private const val DROP_ROTATE_THRESHOLD = 2

    /**
     * Asha Scanner's winner gate, exact constant: a greeting
     * alone never learns. The pending winner commits only
     * after 4096 received bytes through the serving chain,
     * RX only, TX proves nothing. The 2026-12-15 logs are
     * why: grok.com plus Firefox greeted, validated, then
     * the data plane blackholed about 14 s later, and the
     * greeting-time save relearned the dying combination
     * every round. 4096 clears keepalive drip and proves
     * the road carries.
     */
    private const val RX_GATE_BYTES = 4096L

    /**
     * Asha's proven clean-peer list, bounded adaptation: at
     * most four proven gateways per network, tried in order
     * inside the one existing pinned budget, so the worst
     * peer phase costs no more than the single pin did.
     */
    private const val MAX_PROVEN_PEERS = 4

    private val SOCKS_GREETING = byteArrayOf(0x05, 0x01, 0x00)

    /**
     * The rotation list in its non-MCI order: chatgpt.com first (the
     * Irancell name, post 258), grok.com second so a network whose
     * firewall is MCI's while its SIM or Wi-Fi says otherwise still
     * reaches the MCI name on the second SNI instead of after the
     * whole chatgpt family, www.chess.com third (the author's
     * standing MASQUE SNI in the edited post 223, and PattNG's
     * current default; added 2026-12-15 on the user's order, the
     * proven firewall names keep their places ahead of it). On a
     * known MCI network the start moves grok.com to the front; see
     * [mciNetwork].
     */
    private val SNIS = listOf(
        "chatgpt.com",
        "grok.com",
        "www.chess.com",
        "www.chatgpt.com",
        "chat.openai.com",
        "ws.chatgpt.com",
        "android.chat.openai.com",
        "chess.com",
    )

    @Volatile
    private var process: Process? = null

    /**
     * The one lifecycle lock serializing every start and stop (see the
     * class doc). Fair, so queued callers run in arrival order, the way
     * PattNG's single-thread lifecycle executor queues its tasks.
     */
    private val lifecycleLock = java.util.concurrent.locks.ReentrantLock(true)

    // Slice 3 generation-scoped cancel: every start() call takes
    // a sequence number before it queues on the lifecycle lock.
    // A stop cancels exactly the starts begun up to its call
    // (cancelUpTo) and, once it holds the lock, kills the process
    // only if no newer start has begun since. A stop aimed at an
    // old session therefore can neither be erased by a new start
    // resetting a flag, nor kill the new session's process when
    // it finally acquires the lock. PattNG's ownership identity
    // (ReloadOutcome.goesOn) with a sequence as the named
    // adaptation, the same shape Engine's epochs use.
    private val startSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val cancelUpTo = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var currentStartSeq = 0

    private fun cancelRequestedFor(seq: Int): Boolean = seq <= cancelUpTo.get()

    // Stale-stop ownership (finding 20): a stop that arrives
    // while a newer start is queued or running is deferred,
    // not dropped. If that newer start then dies queued,
    // cancelled or failed without taking ownership, the
    // deferred stop kills the old process it was aimed at, so
    // no Aether is left ownerless. If the newer start succeeds
    // and owns the entry, the deferred stop is spent.
    private val ownershipLock = Any()
    private var startsInFlight = 0
    private var deferredStopTarget = 0
    private var deferredStopForSeq = 0
    @Volatile
    private var lastStartSucceededSeq = 0

    /**
     * Audit C1: entry death callback. Fired when the running
     * process exits on its own (output stream ends, process dead,
     * not an intentional stop). PattNG leaves Aether reconnect to
     * Aether; a dead process cannot reconnect, so the engine
     * restarts the entry. Named adaptation.
     */
    @Volatile
    var deathListener: (() -> Unit)? = null
    @Volatile
    private var intentionalStop = false

    /**
     * Ownership gate for the death callback (slice 1): a process
     * that dies inside a start, one rotation attempt of a start
     * the supervisor itself owns, is not an entry death for the
     * engine to recover. PattNG's claim rule copied in spirit:
     * only the current owner acts (ReloadOutcome.goesOn, askedBy
     * still current). Here the owner is the spawn generation:
     * the callback fires only for the latest spawn, outside any
     * start or rotation, and not after an intentional stop.
     * Named adaptation: PattNG has no death callback at all,
     * Aether reconnects itself there; a dead process cannot.
     */
    @Volatile
    private var startInProgress = false
    private val spawnGen = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * One spawn's own reader state. Gateway, data-plane drops and
     * stage belong to the spawn that printed them, never to shared
     * fields a stale reader can still write after its process was
     * replaced: the reader checks its state is still the current
     * spawn before applying a line, and drains the pipe either way
     * so a dead reader can never block the core on a full pipe.
     * The network key is captured at spawn, so a gateway is saved
     * only for the network and spawn that selected it.
     */
    private class SpawnState(val gen: Int, val networkKey: String?) {
        @Volatile var gatewayEndpoint: String? = null
        @Volatile var dataPlaneDrops: Int = 0
        @Volatile var stage: String? = null
        @Volatile var interrupted: Boolean = false
        // Identity evidence for the greeting: this spawn has
        // printed, and has not reported a bind failure. A
        // greeting with neither is a stranger's listener until
        // proven otherwise (see awaitGreeting).
        @Volatile var sawOutput: Boolean = false
        @Volatile var bindFailed: Boolean = false
        // Smart rotation evidence, this spawn only, monotonic
        // stamps: when its scan began, when the first candidate
        // ping answered, whether TLS established, and Aether's
        // own refusal verdicts. See NO_CANDIDATE_QUICK_MS.
        @Volatile var scanStartedAtMs: Long = 0L
        @Volatile var firstCandidateAtMs: Long = 0L
        @Volatile var candidateCount: Int = 0
        @Volatile var tlsEstablished: Boolean = false
        @Volatile var noGatewayVerdict: Boolean = false
        @Volatile var tunnelEndedBeforeValidation: Int = 0
        // connect-ip 400 is the gateway refusing this session
        // before validation (device logs 2026-12-13/14, three
        // times). Left alone the core retries the same dead
        // gateway internally for seconds, then rescans with
        // the same forced peer. First 400 ends the attempt;
        // the start retries the same SNI and fingerprint
        // endpoint-less, the road that cured log 2.
        @Volatile var connectIp400: Boolean = false
        // Aether's own exitloc road figure, milliseconds to
        // Cloudflare through the MASQUE exit. Log 1 read
        // 2400 ms and every candidate handshake timed out;
        // log 2 read 382 ms and spares filled in 3 s. The
        // engine reads this before burning a selection batch
        // on a seconds-class road.
        @Volatile var entryRttMs: Long = -1L
    }

    /** Running entry's exitloc road figure, or -1 before Aether prints it. */
    fun entryRttMs(): Long = currentSpawn?.entryRttMs ?: -1L

    @Volatile
    private var currentSpawn: SpawnState? = null

    /** A greeted winner waiting for its 4096 received bytes. */
    private class PendingWinner(
        val workDir: File,
        val key: String,
        val fingerprint: AetherFingerprint,
        val sni: String,
        val gateway: String?,
        val spawnGen: Int,
        var baselineRx: Long,
    )

    private val pendingLock = Any()
    private var pendingWinner: PendingWinner? = null

    /**
     * Serving downlink total from the service stats poll.
     * Commits the pending winner once 4096 bytes arrived
     * since its greeting, judged against the same spawn and
     * network; anything else discards it. Entry, list and
     * candidate bytes never reach this counter.
     */
    fun noteReceivedBytes(totalDownBytes: Long) {
        synchronized(pendingLock) {
            val pending = pendingWinner ?: return
            if (networkKey != pending.key ||
                currentSpawn?.gen != pending.spawnGen ||
                process?.isAlive != true
            ) {
                pendingWinner = null
                LivingLog.log(
                    "ENTRY", "pending winner discarded, spawn or network moved",
                    mapOf("sni" to pending.sni, "fingerprint" to pending.fingerprint.type),
                )
                return
            }
            if (totalDownBytes < pending.baselineRx) {
                // Counter reset under the same spawn: rebase,
                // never let the reset itself fake the gate.
                pending.baselineRx = totalDownBytes
                return
            }
            val delta = totalDownBytes - pending.baselineRx
            if (delta < RX_GATE_BYTES) return
            pendingWinner = null
            // Gateway attribution: Aether may have reconnected
            // internally to another gateway since greeting.
            // Bytes cannot be credited to either peer then, so
            // fingerprint and SNI commit and the peer list
            // stands preserved.
            val currentGateway = currentSpawn?.gatewayEndpoint
            val gatewayMoved = pending.gateway != null &&
                currentGateway != null && currentGateway != pending.gateway
            if (gatewayMoved) {
                LivingLog.log(
                    "ENTRY", "gateway moved since greeting, peer not credited",
                    mapOf("sni" to pending.sni),
                )
            }
            saveLearned(
                pending.workDir, pending.key, pending.fingerprint,
                pending.sni, if (gatewayMoved) null else pending.gateway,
            )
            LivingLog.log(
                "ENTRY", "pending winner committed after received bytes",
                mapOf(
                    "sni" to pending.sni,
                    "fingerprint" to pending.fingerprint.type,
                    "rxDelta" to delta.toString(),
                    "rxGate" to RX_GATE_BYTES.toString(),
                ),
            )
        }
    }

    private fun discardPendingWinner(reason: String) {
        synchronized(pendingLock) {
            val pending = pendingWinner ?: return
            pendingWinner = null
            LivingLog.log(
                "ENTRY", "pending winner discarded",
                mapOf(
                    "reason" to reason, "sni" to pending.sni,
                    "fingerprint" to pending.fingerprint.type,
                ),
            )
        }
    }

    private fun isCurrentSpawn(state: SpawnState, proc: Process): Boolean =
        currentSpawn === state && state.gen == spawnGen.get() && process === proc

    @Volatile
    var runningSni: String? = null
        private set

    /**
     * The ENTRY stage callback: invoked with a short human status text
     * whenever Aether's own output moves to a new stage (provisioning,
     * registration, gateway hunt, tunnel setup). The engine installs it
     * and surfaces the text as the status line during ENTRY, so a long
     * entry narrates what Aether is doing instead of sitting on one
     * frozen word. Unrecognized lines never fire it: the last stage
     * text stands until a later stage replaces it.
     */
    @Volatile
    var stageListener: ((String) -> Unit)? = null

    /**
     * Maps one Aether 2.4.0 output line to its stage text, or null when
     * the line carries no stage change. The patterns are the lines
     * Aether actually prints (checked against exported session logs):
     * the account ladder's registration and key-enrollment lines, the
     * identity-ready lines, the gateway hunt and selection lines, and
     * the connect-ip / data-plane validation lines. Enrollment is
     * checked before registration, and the full "connect-ip request
     * sent" phrase is used so the hunt banner (which mentions
     * connect-ip in passing) cannot match it.
     */
    private fun stageOf(line: String): String? = when {
        line.contains("no masque identity found; provisioning") -> "Provisioning WARP identity"
        line.contains("enrolling MASQUE key") || line.contains("key enrollment") -> "Enrolling MASQUE key"
        line.contains("registration") -> "Registering with Cloudflare"
        line.contains("enabling warp") -> "Enabling WARP"
        line.contains("identity ready") ||
            line.contains("loaded existing masque identity") ||
            line.contains("provisioned and saved new masque identity") -> "Identity ready"
        line.contains("hunting for a working MASQUE gateway") ||
            line.contains("rescanning") ||
            line.contains("scanning fresh") -> "Hunting for a working gateway"
        line.contains("connect-ip request sent") -> "Opening the tunnel"
        line.contains("validating data-plane") -> "Validating tunnel"
        line.contains("selected MASQUE gateway") ||
            line.contains("using cloudflare edge") ||
            line.contains("connecting tcp to") ||
            line.contains("cached gateway") ||
            line.contains("retrying last known-good gateway") ||
            line.contains("verifying cached gateway") -> "Connecting to gateway"
        else -> null
    }

    /**
     * The MASQUE gateway Aether last selected, captured from its own
     * output line. The Diagnose ladder's raw-network layer uses it as a
     * direct-connect target: an address Aether itself uses, learned from
     * Aether, never hardcoded here.
     */
    @Volatile
    var lastGatewayHost: String? = null
        private set

    // Both lines name the serving gateway: a fresh scan selects it,
    // a remembered-gateway reuse only says which edge it is using.
    // Capturing the first alone left the endpoint unknown on every
    // cached connect, so nothing was ever saved to pin.
    private val gatewayReg = Regex("""(?:selected MASQUE gateway|using cloudflare edge) ([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+:\d+)""")

    // "[+] masque exit: <ip>, IR via FRA, 2400ms to cloudflare, warp on"
    private val exitlocReg = Regex("""masque exit:.*?, (\d+)ms to cloudflare""")

    /** The full endpoint (host:port) of the gateway last selected, PattNG's scanner capture. */
    @Volatile
    var lastGatewayEndpoint: String? = null
        private set

    fun isRunning(): Boolean = process?.isAlive == true

    /**
     * PattNG awaitListening copy: process alive is not readiness.
     * Aether reconnects internally after a tunnel drop while its
     * SOCKS listener is down (device log 2026-12-12: batch dialed
     * a dead listener, 16 workers hung the full test budget, the
     * rest were refused at the hung cap and counted tested).
     * Poll the SOCKS greeting until it answers or the budget ends.
     */
    fun awaitListening(timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) return isRunning() && answersSocks()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (isRunning()) {
            if (answersSocks()) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun answersSocks(): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", PORT), 1_000)
                // PattNG SocksAnswers self-connect guard: a
                // connect given our own port as its source port
                // would read its own greeting back as an answer.
                if (socket.localSocketAddress == socket.remoteSocketAddress) return false
                socket.soTimeout = 1_000
                socket.getOutputStream().write(SOCKS_GREETING)
                socket.getOutputStream().flush()
                val input = socket.getInputStream()
                input.read() == 0x05 && input.read() == 0x00
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * A full start: any current process is stopped and Aether is
     * launched fresh. Serialized on the lifecycle lock; a caller that
     * arrives while another start or stop holds it queues behind that
     * work instead of racing it.
     */
    fun start(
        context: Context,
        reason: String = "unspecified",
        forgetRememberedGateway: Boolean = false,
    ): Boolean {
        val callerFn = LivingLog.callerName(1)
        val seq = startSeq.incrementAndGet()
        synchronized(ownershipLock) { startsInFlight++ }
        LivingLog.log(
            "ENTRY", "aether start requested",
            mapOf(
                "seq" to seq.toString(), "reason" to reason, "callerFn" to callerFn,
                "running" to isRunning().toString(),
                "spawnGen" to spawnGen.get().toString(),
                "cancelUpTo" to cancelUpTo.get().toString(),
                "startInProgress" to startInProgress.toString(),
            ),
        )
        try {
            // A start queued behind another lifecycle operation
            // must still answer its caller's shutdown: interrupt
            // while waiting aborts this start before any spawn,
            // flag restored. Stop, by contrast, locks
            // uninterruptibly below, because cleanup must run.
            lifecycleLock.lockInterruptibly()
        } catch (e: InterruptedException) {
            LivingLog.log(
                "ENTRY", "aether start interrupted while queued",
                mapOf("seq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
            )
            // A stop deferred behind this start must not be
            // lost with it: if this start never owned the
            // entry and the process still running is the one
            // that stop was aimed at, kill it now.
            runDeferredStopIfOwnerless(seq, reason)
            synchronized(ownershipLock) { startsInFlight-- }
            Thread.currentThread().interrupt()
            return false
        }
        try {
            if (cancelRequestedFor(seq)) {
                LivingLog.log(
                    "ENTRY", "aether start cancelled before it began",
                    mapOf("seq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
                )
                runDeferredStopLocked(seq, reason)
                return false
            }
            currentStartSeq = seq
            startInProgress = true
            val started = startBody(context, seq, reason, callerFn, forgetRememberedGateway)
            // A process that died during the start, after the
            // greeting but before this return, had its death
            // suppressed by the reader's startInProgress gate.
            // It is not swallowed: the start reports failure
            // instead of success on a dead process, and says so
            // in the log. The death callback is not fired here:
            // the caller already gets the failure, and firing it
            // under the lifecycle lock would start a second
            // recovery beside the caller's own.
            if (started && process != null && !isRunning() && !intentionalStop &&
                !cancelRequestedFor(seq)
            ) {
                LivingLog.log(
                    "ENTRY", "aether died during start, after greeting",
                    mapOf("seq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
                )
                runDeferredStopLocked(seq, reason)
                return false
            }
            if (started) {
                lastStartSucceededSeq = seq
                synchronized(ownershipLock) {
                    if (deferredStopForSeq == seq) {
                        deferredStopTarget = 0
                        deferredStopForSeq = 0
                    }
                }
            } else {
                runDeferredStopLocked(seq, reason)
            }
            return started
        } finally {
            startInProgress = false
            synchronized(ownershipLock) { startsInFlight-- }
            lifecycleLock.unlock()
        }
    }

    /**
     * Runs a deferred stop when [seq] ended without owning the
     * entry. Caller holds the lifecycle lock. The process is
     * killed only when it still belongs to a start at or
     * before the stop's target and no newer start has begun:
     * a newer session's entry is never this stop's to kill.
     */
    private fun runDeferredStopLocked(seq: Int, reason: String) {
        val target = synchronized(ownershipLock) {
            if (deferredStopForSeq == seq) deferredStopTarget else 0
        }
        if (target == 0) return
        synchronized(ownershipLock) {
            deferredStopTarget = 0
            deferredStopForSeq = 0
        }
        if (startSeq.get() != seq || currentStartSeq > target || !isRunning()) return
        LivingLog.log(
            "ENTRY", "deferred aether stop running, newer start never owned the entry",
            mapOf("seq" to seq.toString(), "targetSeq" to target.toString(), "reason" to reason),
        )
        intentionalStop = true
        stopProcess("deferred stale stop: $reason")
    }

    /** runDeferredStopLocked for a start that never took the lifecycle lock. */
    private fun runDeferredStopIfOwnerless(seq: Int, reason: String) {
        val owed = synchronized(ownershipLock) { deferredStopForSeq == seq }
        if (!owed) return
        lifecycleLock.lock()
        try {
            runDeferredStopLocked(seq, reason)
        } finally {
            lifecycleLock.unlock()
        }
    }

    private fun startBody(
        context: Context,
        seq: Int,
        reason: String,
        callerFn: String,
        forgetRememberedGateway: Boolean = false,
    ): Boolean {
        val startStartedAt = SystemClock.elapsedRealtime()
        if (!stopProcess("aether restart before spawn: $reason")) {
            LivingLog.log(
                "ENTRY", "aether start aborted, previous process did not stop",
                mapOf("seq" to seq.toString(), "reason" to reason, "callerFn" to callerFn),
            )
            return false
        }
        intentionalStop = false
        reapStale(context)
        // Slice 3 foreign-listener guard: readiness is a greeting
        // on our port, so a listener already holding the port
        // before we spawn, an orphan reap could not kill or a
        // foreign process, would fake it while our process dies
        // on bind. Prove the port free first; if it stays held,
        // fail honestly instead of greeting a stranger.
        if (!portFree()) {
            LivingLog.log("ENTRY", "aether port held by a foreign listener, not spawning")
            return false
        }
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        if (!binary.exists()) {
            LivingLog.log("ENTRY", "aether binary missing", mapOf("path" to binary.absolutePath))
            return false
        }
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        // The attempt space is (SNI, fingerprint): a network can refuse
        // either one. The fingerprint rotation is the part PattNG leaves
        // to its user (a per-profile pick, chrome by default) and the
        // user's standing order for WayOut is that the system rotates
        // and learns instead: the winner on this network, read from the
        // learned store, goes first, and a validated tunnel writes the
        // winner back. An attempt ends early only on evidence: the
        // process died, the core itself reported its data plane being
        // dropped twice (the IR-MCI signature: control answers, traffic
        // does not), or the attempt budget ran out. Nothing here
        // declares the entry failed until every combination has had
        // its attempt.
        // One network key for the whole start: learned lookup,
        // spawn capture and the winner save all name the same
        // network, even if the engine's key moves mid-start.
        val startNetworkKey = networkKey
        val startMciNetwork = mciNetwork
        val learned = startNetworkKey?.let { learnedFor(workDir, it) }
        val fingerprints = AetherFingerprint.ROTATION.toMutableList()
        learned?.fingerprint?.let { winner ->
            fingerprints.remove(winner)
            fingerprints.add(0, winner)
        }
        val snis = SNIS.toMutableList()
        learned?.sni?.let { winner ->
            if (snis.remove(winner)) snis.add(0, winner)
        }
        if (startMciNetwork) {
            // Post 258: grok.com is the MCI firewall's name, first
            // on MCI even over an SNI learned there before the
            // prescription changed. The learned winner stays
            // second, so a grok refusal falls back to what last
            // passed on this network before the rest of the list.
            snis.remove("grok.com")
            snis.add(0, "grok.com")
        }
        // PattNG's profile endpoint: the gateway this network last
        // served through, named with --peer on the first attempt so
        // the core connects straight to it with no scan. Only the
        // first attempt pins; a pin that does not greet inside its
        // budget falls through to the endpoint-less scan below, and
        // the gateway that scan selects is saved in its place.
        // Entry-dead verdict recovery forgets it instead: the
        // remembered gateway is the one that just died, and
        // forcing it again with the probe skipped cost the
        // 2026-12-12 log a data-plane validation timeout, the
        // core's own last-known-good retry, and a 20 s pinned
        // budget kill mid-recovery before the scan that cured
        // it. PattNG's scan shape names no peer; the scan here
        // selects and saves the replacement gateway the same way.
        var provenPeers: List<String> =
            if (forgetRememberedGateway) emptyList() else learned?.peers ?: emptyList()
        if (forgetRememberedGateway && learned?.peers?.isNotEmpty() == true) {
            LivingLog.log(
                "ENTRY", "remembered gateway forgotten, scanning endpoint-less",
                mapOf("seq" to seq.toString(), "reason" to reason),
            )
        }
        var attempt = 0
        // Smart rotation order: fingerprint outer, SNI inner, so
        // the learned fingerprint walks every SNI name before any
        // other fingerprint is tried. The old SNI-outer order
        // burned every fingerprint on one refused name first,
        // and at the attempt budget the second name might never
        // be reached. Pass 0 is the quick evidence pass over
        // every combination; pass 1 is the deep pass, leading
        // names and fingerprints only, long evidence window,
        // for a slow network the quick pass misjudged.
        for (pass in 0..1) {
          val passSnis = if (pass == 0) snis else snis.take(2)
          val passFingerprints = if (pass == 0) fingerprints else fingerprints.take(2)
          for (fingerprint in passFingerprints) {
            for (sni in passSnis) {
              // A pinned attempt that fails retries this same winning
              // combination endpoint-less before any rotation: the
              // endpoint died, not the fingerprint or the SNI.
              // Proven peers ride only the first combination,
              // in order, inside one pinned budget total.
              val peerQueue = provenPeers.toMutableList()
              provenPeers = emptyList()
              var pinRetry = peerQueue.isNotEmpty()
              var gatewayRetry = true
              var peerPhaseDeadlineMs = 0L
              var peerAttempt = 0
              while (true) {
                val elapsedMs = SystemClock.elapsedRealtime() - startStartedAt
                if (elapsedMs >= TOTAL_BUDGET_MS) {
                    LivingLog.log(
                        "ENTRY", "aether rotation bound reached, giving up this start",
                        mapOf(
                            "seq" to seq.toString(), "attempts" to attempt.toString(),
                            "totalMs" to elapsedMs.toString(),
                            "budgetMs" to TOTAL_BUDGET_MS.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                        ),
                    )
                    return false
                }
                if (cancelRequestedFor(seq)) {
                    LivingLog.log(
                        "ENTRY", "aether start cancelled",
                        mapOf(
                            "seq" to seq.toString(), "reason" to reason,
                            "callerFn" to callerFn, "attempt" to attempt.toString(),
                        ),
                    )
                    return false
                }
                attempt++
                var peer: String? = null
                if (peerQueue.isNotEmpty()) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (peerPhaseDeadlineMs == 0L) {
                        peerPhaseDeadlineMs = nowMs + PINNED_BUDGET_MS
                    }
                    if (nowMs < peerPhaseDeadlineMs) {
                        peer = peerQueue.removeAt(0)
                        peerAttempt++
                    } else {
                        LivingLog.log(
                            "ENTRY", "proven peer phase budget spent, scanning endpoint-less",
                            mapOf("seq" to seq.toString(), "attempt" to attempt.toString()),
                        )
                        peerQueue.clear()
                    }
                }
                LivingLog.log(
                    "ENTRY",
                    "starting aether",
                    mapOf(
                        "sni" to sni,
                        "mciNetwork" to startMciNetwork.toString(),
                        "fingerprint" to fingerprint.type,
                        "port" to PORT.toString(),
                        "peer" to if (peer != null) "remembered" else "scan",
                        "peerAttempt" to peerAttempt.toString(),
                        "peersLeft" to peerQueue.size.toString(),
                        "seq" to seq.toString(), "attempt" to attempt.toString(),
                        "reason" to reason, "callerFn" to callerFn,
                        "spawnGen" to spawnGen.get().toString(),
                    ),
                )
                val attemptStartedAt = SystemClock.elapsedRealtime()
                val spawned = spawn(
                    context, binary, workDir, sni, fingerprint, peer, startNetworkKey,
                    seq, attempt, reason, callerFn,
                ) ?: run {
                    // A spawn failure is local (binary, resources),
                    // not a fingerprint or SNI refusal: rotating
                    // thirty combinations cannot fix it, and the
                    // failed spawn has already cleaned up any
                    // process it started.
                    LivingLog.log(
                        "ENTRY", "aether spawn failed, not rotating",
                        mapOf(
                            "seq" to seq.toString(), "attempt" to attempt.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                        ),
                    )
                    return false
                }
                val proc = spawned.first
                val spawnState = spawned.second
                val remainingMs = TOTAL_BUDGET_MS -
                    (SystemClock.elapsedRealtime() - startStartedAt)
                val peerRemainingMs = if (peer != null) {
                    (peerPhaseDeadlineMs - SystemClock.elapsedRealtime())
                        .coerceAtLeast(1L)
                } else {
                    ATTEMPT_BUDGET_MS
                }
                val attemptBudgetMs = minOf(
                    peerRemainingMs,
                    remainingMs.coerceAtLeast(1L),
                )
                val end = awaitGreeting(
                    proc, spawnState, PORT, seq, attemptBudgetMs,
                    noCandidateMs = if (pass == 0) NO_CANDIDATE_QUICK_MS else NO_CANDIDATE_DEEP_MS,
                    noEvidenceMs = if (pass == 0 && peer == null) NO_EVIDENCE_QUICK_MS else attemptBudgetMs,
                    dropThreshold = if (pass == 0) 1 else DROP_ROTATE_THRESHOLD,
                )
                if (end == AttemptEnd.GREETING) {
                    if (!proc.isAlive || process !== proc) {
                        LivingLog.log(
                            "ENTRY", "aether died right after greeting, rotating",
                            mapOf(
                                "seq" to seq.toString(), "attempt" to attempt.toString(),
                                "spawnGen" to spawnState.gen.toString(),
                                "reason" to reason, "callerFn" to callerFn,
                            ),
                        )
                        if (!stopProcess("aether died after greeting: $reason")) {
                            return false
                        }
                        break
                    }
                    runningSni = sni
                    runningFingerprint = fingerprint
                    // Saved only for the network this spawn ran on,
                    // and only the gateway this spawn selected (or
                    // the peer it was pinned to). If the network
                    // moved during the start, nothing is learned
                    // under either name from this tunnel.
                    if (startNetworkKey != null && networkKey == startNetworkKey) {
                        // RX gate: greeting holds the winner
                        // pending only. It commits after 4096
                        // received serving bytes, or is
                        // discarded with this spawn. The old
                        // learned winner stands until then.
                        synchronized(pendingLock) {
                            pendingWinner = PendingWinner(
                                workDir, startNetworkKey, fingerprint, sni,
                                spawnState.gatewayEndpoint ?: peer,
                                spawnState.gen, Engine.trafficDownTotalBytes,
                            )
                        }
                        LivingLog.log(
                            "ENTRY", "winner pending received-bytes gate",
                            mapOf(
                                "sni" to sni,
                                "fingerprint" to fingerprint.type,
                                "rxGate" to RX_GATE_BYTES.toString(),
                                "spawnGen" to spawnState.gen.toString(),
                            ),
                        )
                    } else if (startNetworkKey != null) {
                        LivingLog.log("ENTRY", "network changed during aether start, winner not saved")
                    }
                    LivingLog.log(
                        "ENTRY",
                        "aether tunnel up",
                        mapOf(
                            "sni" to sni,
                            "fingerprint" to fingerprint.type,
                            "attemptMs" to (SystemClock.elapsedRealtime() - attemptStartedAt).toString(),
                            "totalMs" to (SystemClock.elapsedRealtime() - startStartedAt).toString(),
                            "seq" to seq.toString(), "attempt" to attempt.toString(),
                            "spawnGen" to spawnState.gen.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                            "dataPlaneDrops" to spawnState.dataPlaneDrops.toString(),
                        ),
                    )
                    return true
                }
                LivingLog.log(
                    "ENTRY",
                    "aether attempt ended, rotating",
                    mapOf(
                        "sni" to sni,
                        "fingerprint" to fingerprint.type,
                        "attemptMs" to (SystemClock.elapsedRealtime() - attemptStartedAt).toString(),
                        "outcome" to end.name.lowercase(),
                        "seq" to seq.toString(), "attempt" to attempt.toString(),
                        "spawnGen" to spawnState.gen.toString(),
                        "reason" to reason, "callerFn" to callerFn,
                        "dataPlaneDrops" to spawnState.dataPlaneDrops.toString(),
                        "candidates" to spawnState.candidateCount.toString(),
                        "pass" to pass.toString(),
                    ),
                )
                if (!stopProcess("aether attempt ended ${end.name.lowercase()}, rotating: $reason")) {
                    LivingLog.log(
                        "ENTRY", "aether rotation aborted, attempt process did not stop",
                        mapOf(
                            "seq" to seq.toString(), "attempt" to attempt.toString(),
                            "reason" to reason, "callerFn" to callerFn,
                        ),
                    )
                    return false
                }
                if (end == AttemptEnd.CANCELLED) {
                    LivingLog.log(
                        "ENTRY", "aether start cancelled",
                        mapOf(
                            "seq" to seq.toString(), "reason" to reason,
                            "callerFn" to callerFn, "attempt" to attempt.toString(),
                        ),
                    )
                    // Cleanup is done; only now restore the
                    // interrupt that ended the greeting wait.
                    if (spawnState.interrupted) Thread.currentThread().interrupt()
                    return false
                }
                if (peer != null && peerQueue.isNotEmpty() &&
                    SystemClock.elapsedRealtime() < peerPhaseDeadlineMs
                ) {
                    // Gateway verdict, not a name verdict: the
                    // next proven peer, same combination, same
                    // bounded peer phase.
                    LivingLog.log(
                        "ENTRY", "proven peer did not greet, trying next proven peer",
                        mapOf(
                            "peerAttempt" to peerAttempt.toString(),
                            "peersLeft" to peerQueue.size.toString(),
                            "seq" to seq.toString(),
                            "attempt" to attempt.toString(), "reason" to reason,
                        ),
                    )
                    continue
                }
                if (peer != null && pinRetry) {
                    pinRetry = false
                    peerQueue.clear()
                    LivingLog.log(
                        "ENTRY", "pinned gateway did not greet, rescanning endpoint-less",
                        mapOf(
                            "peer" to "remembered", "seq" to seq.toString(),
                            "attempt" to attempt.toString(), "reason" to reason,
                        ),
                    )
                    continue
                }
                if (end == AttemptEnd.CONNECT_IP_400 && gatewayRetry) {
                    // The gateway refused, not the name: same
                    // SNI and fingerprint, endpoint-less scan,
                    // never the core's internal retry of the
                    // dead gateway and never a name rotation
                    // for a gateway verdict.
                    gatewayRetry = false
                    LivingLog.log(
                        "ENTRY", "connect-ip 400, rescanning endpoint-less same name",
                        mapOf(
                            "sni" to sni, "seq" to seq.toString(),
                            "attempt" to attempt.toString(), "reason" to reason,
                        ),
                    )
                    continue
                }
                runCatching { stageListener?.invoke("Trying a different name") }
                break
              }
            }
          }
        }
        LivingLog.log(
            "ENTRY", "aether failed on every sni and fingerprint",
            mapOf(
                "seq" to seq.toString(), "attempts" to attempt.toString(),
                "reason" to reason, "callerFn" to callerFn,
                "totalMs" to (SystemClock.elapsedRealtime() - startStartedAt).toString(),
            ),
        )
        return false
    }

    /** How one greeting wait ended; every value but GREETING rotates to the next attempt. */
    private enum class AttemptEnd { GREETING, DIED, CANCELLED, BUDGET, DROPPED, REFUSED, NO_CANDIDATE, CONNECT_IP_400 }

    // ------------------------------------------------------------ per-network learning

    /**
     * The current network's key, set by the engine before a start (a
     * cellular operator name, a Wi-Fi name, or a bare transport word
     * when nothing finer is readable). The learned store is keyed by
     * it, so each network keeps the fingerprint and SNI that passed
     * on it, and only there.
     */
    @Volatile
    var networkKey: String? = null

    /**
     * Whether the current network is known MCI cellular, set by the
     * engine beside [networkKey] (the key itself is a hash and
     * cannot name the carrier). True puts grok.com first in the SNI
     * rotation (post 258); false keeps chatgpt.com first, the
     * Irancell name. Wi-Fi and unknown networks read false: their
     * firewall cannot be named from the transport, and grok.com
     * still sits second in the list for them.
     */
    @Volatile
    var mciNetwork: Boolean = false

    /** The fingerprint the running tunnel was established with. */
    @Volatile
    var runningFingerprint: AetherFingerprint? = null
        private set

    private fun learnedFile(workDir: File) = File(workDir, "aether-networks.json")

    /** One network's learned winner and its proven peer list, newest first. */
    private class Learned(
        val fingerprint: AetherFingerprint,
        val sni: String?,
        val peers: List<String>,
    )

    private fun validGateway(gateway: String): Boolean =
        gatewayReg.matchEntire("selected MASQUE gateway $gateway") != null

    /** The learned winner for [key], or null when this network has none yet. */
    private fun learnedFor(workDir: File, key: String): Learned? {
        val file = learnedFile(workDir)
        if (!file.exists()) return null
        if (file.length() > 256 * 1024) {
            // Not a store this supervisor wrote: reset it the
            // same way as a corrupt one, never read it whole.
            runCatching { file.copyTo(File(workDir, "aether-networks.json.corrupt"), overwrite = true) }
            runCatching { file.delete() }
            LivingLog.log("ENTRY", "learned network store oversized, backed up and reset")
            return null
        }
        if (runCatching { org.json.JSONObject(file.readText()) }.isFailure) {
            // Corrupt learned store (slice 3): back it up and
            // start fresh, never fail every future save on it.
            runCatching { file.copyTo(File(workDir, "aether-networks.json.corrupt"), overwrite = true) }
            runCatching { file.delete() }
            LivingLog.log("ENTRY", "learned network store corrupt, backed up and reset")
            return null
        }
        return runCatching {
            val root = org.json.JSONObject(file.readText())
            val entry = root.optJSONObject(key) ?: return null
            val fingerprint = AetherFingerprint.fromString(entry.optString("fingerprint")) ?: return null
            // Proven peers, newest first. Only endpoint shapes
            // this supervisor itself captures may be pinned
            // with --peer. A pre-list store's single gateway
            // migrates to the head of the list.
            val peers = ArrayList<String>()
            val array = entry.optJSONArray("peers")
            if (array != null) {
                for (i in 0 until array.length()) {
                    val gateway = array.optString(i)
                    if (validGateway(gateway) && gateway !in peers) peers.add(gateway)
                    if (peers.size >= MAX_PROVEN_PEERS) break
                }
            }
            entry.optString("gateway").takeIf { validGateway(it) }?.let { gateway ->
                if (gateway !in peers) peers.add(0, gateway)
            }
            Learned(
                fingerprint,
                entry.optString("sni").takeIf { it in SNIS },
                peers.take(MAX_PROVEN_PEERS),
            )
        }.getOrNull()
    }

    /** Records [fingerprint], [sni] and the serving [gateway] endpoint as the winners on the network named [key]. */
    private fun saveLearned(workDir: File, key: String, fingerprint: AetherFingerprint, sni: String, gateway: String?) {
        runCatching {
            val file = learnedFile(workDir)
            val root = if (file.exists()) {
                runCatching { org.json.JSONObject(file.readText()) }.getOrElse {
                    runCatching {
                        file.copyTo(File(workDir, "aether-networks.json.corrupt"), overwrite = true)
                    }
                    LivingLog.log("ENTRY", "learned network store corrupt at save, backed up and reset")
                    org.json.JSONObject()
                }
            } else {
                org.json.JSONObject()
            }
            // Proven peer list: the newly proven gateway takes
            // the head, older proven peers keep their order
            // behind it, bounded. A commit with no captured
            // gateway preserves the standing list.
            val peers = ArrayList<String>()
            if (!gateway.isNullOrEmpty() && validGateway(gateway)) peers.add(gateway)
            val old = root.optJSONObject(key)
            val oldArray = old?.optJSONArray("peers")
            if (oldArray != null) {
                for (i in 0 until oldArray.length()) {
                    val peer = oldArray.optString(i)
                    if (validGateway(peer) && peer !in peers) peers.add(peer)
                }
            }
            old?.optString("gateway")?.takeIf { validGateway(it) }?.let { peer ->
                if (peer !in peers) peers.add(peer)
            }
            val boundedPeers = peers.take(MAX_PROVEN_PEERS)
            val entry = org.json.JSONObject()
                .put("fingerprint", fingerprint.type)
                .put("sni", sni)
                .put("learnedAtMs", System.currentTimeMillis())
                .put("peers", org.json.JSONArray(boundedPeers))
            if (boundedPeers.isNotEmpty()) entry.put("gateway", boundedPeers.first())
            root.put(key, entry)
            // Bounded store: at most 32 networks remembered, the
            // oldest learned entries pruned first, so a life of
            // Wi-Fi names cannot grow the file without limit.
            while (root.length() > 32) {
                var oldestKey: String? = null
                var oldestAt = Long.MAX_VALUE
                val keys = root.keys()
                while (keys.hasNext()) {
                    val candidate = keys.next()
                    if (candidate == key) continue
                    val at = root.optJSONObject(candidate)?.optLong("learnedAtMs", 0L) ?: 0L
                    if (at < oldestAt) {
                        oldestAt = at
                        oldestKey = candidate
                    }
                }
                val prune = oldestKey ?: break
                root.remove(prune)
            }
            // Atomic write (slice 3): temp file plus rename, so a
            // kill mid-save can never tear the learned store.
            val temp = File(
                workDir,
                "aether-networks.json.${Thread.currentThread().id}.tmp",
            )
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                temp.delete()
                LivingLog.log("ENTRY", "learned network save failed, previous store kept")
                return@runCatching
            }
            LivingLog.log(
                "ENTRY",
                "learned network winner",
                // The network key is a Wi-Fi name or carrier and
                // the gateway is an address: neither enters the
                // log verbatim, only that a gateway was learned.
                mapOf(
                    "fingerprint" to fingerprint.type, "sni" to sni,
                    "gatewayLearned" to (!gateway.isNullOrEmpty()).toString(),
                    "provenPeers" to boundedPeers.size.toString(),
                ),
            )
        }
    }

    private fun spawn(
        context: Context,
        binary: File,
        workDir: File,
        sni: String,
        fingerprint: AetherFingerprint,
        peer: String? = null,
        spawnNetworkKey: String? = null,
        seq: Int = 0,
        attempt: Int = 0,
        reason: String = "unspecified",
        callerFn: String = "unknown",
    ): Pair<Process, SpawnState>? {
        var spawnedProc: Process? = null
        var spawnedState: SpawnState? = null
        return try {
            val builder = ProcessBuilder(
                buildList {
                    add(binary.absolutePath)
                    // The command is PattNG's own session command for
                    // this profile shape, in its buildArguments order:
                    // bind, protocol, scan, ip, masque-sni, h2, the
                    // fingerprint arguments, quick-reconnect, log level.
                    // Two parts of it are load-bearing and were missing
                    // or wrong here until 2026-12-10:
                    //
                    // --ip both: PattNG always passes the profile's IP
                    // version; without it the core scans IPv4 only. On
                    // IR-MCI the IPv4 road to Cloudflare is filtered:
                    // the 09:28 log walks eight remembered gateways at
                    // 5 s each, none answers, then scans ip=ipv4 for
                    // 80 s and finds nothing, while PattNG on the same
                    // network, passing both, connects at once over the
                    // family that answers.
                    //
                    // No --fragment: the user's working PattNG profile
                    // leaves fragmentation off, so its command sends
                    // the ClientHello whole. WayOut passed the flag
                    // unconditionally from build abe304d5 on a judgment
                    // call; that call is reversed, the profile rules.
                    addAll(
                        listOf(
                            "--bind", "127.0.0.1:$PORT",
                            "--protocol", "masque",
                            "--scan", "balanced",
                            "--ip", "both",
                            "--masque-sni", sni,
                            "--h2",
                        ),
                    )
                    // The attempt's ClientHello shape: PattNG's
                    // fingerprint arguments, in its MASQUE section,
                    // shaping the MASQUE handshakes and the WARP API
                    // calls alike.
                    addAll(fingerprint.arguments)
                    // PattNG's endpoint, in its buildArguments place:
                    // after the fingerprint arguments, before
                    // quick-reconnect. Named, the core skips the scan
                    // and connects straight to the remembered gateway.
                    if (peer != null) addAll(listOf("--peer", peer))
                    addAll(listOf("--quick-reconnect", "--log-level", "info"))
                },
            )
            builder.directory(workDir)
            builder.redirectErrorStream(true)
            val env = builder.environment()
            env["AETHER_CONFIG"] = File(workDir, "aether.toml").absolutePath
            env["AETHER_MASQUE_CONFIG"] = File(workDir, "aether-masque.toml").absolutePath
            env["AETHER_WG_CONFIG"] = File(workDir, "aether-wg.toml").absolutePath
            env["HOME"] = workDir.absolutePath
            env["TMPDIR"] = context.cacheDir.absolutePath
            env["WAYOUT_AETHER_OWNER"] = android.os.Process.myPid().toString()
            LivingLog.log(
                "ENTRY", "aether spawn",
                mapOf(
                    "sni" to sni,
                    "fingerprint" to fingerprint.name,
                    "peer" to if (peer != null) "remembered" else "scan",
                    "args" to "bind,masque,scan-balanced,ip-both,masque-sni,h2,fingerprint,quick-reconnect",
                    "seq" to seq.toString(), "attempt" to attempt.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            val proc = builder.start()
            spawnedProc = proc
            val state = SpawnState(spawnGen.incrementAndGet(), spawnNetworkKey)
            spawnedState = state
            LivingLog.log(
                "ENTRY", "aether spawned",
                mapOf(
                    "alive" to proc.isAlive.toString(),
                    "seq" to seq.toString(), "attempt" to attempt.toString(),
                    "spawnGen" to state.gen.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            // Published before the reader starts, so its first
            // lines already belong to the current spawn.
            process = proc
            currentSpawn = state
            intentionalStop = false
            Thread({
                // The reader drains to end of stream no matter
                // what: a line handler failure, a stale spawn, a
                // stopped session, none of them may stop the
                // draining and leave the core blocked on a full
                // pipe. Stale lines are read and discarded; only
                // the current spawn's lines mutate state, log, or
                // narrate a stage.
                runCatching {
                    // One line is capped: a core printing without
                    // a newline must not grow a string without
                    // bound in this reader. The rest of an
                    // overlong line is discarded to its newline
                    // and the truncation is named in the line
                    // that reaches the log.
                    val reader = proc.inputStream.bufferedReader()
                    while (true) {
                        val line = readCappedLine(reader) ?: break
                        runCatching {
                            if (!isCurrentSpawn(state, proc)) return@runCatching
                            state.sawOutput = true
                            if (line.contains("address already in use", ignoreCase = true)) {
                                state.bindFailed = true
                            }
                            gatewayReg.find(line)?.let {
                                state.gatewayEndpoint = it.groupValues[1]
                                lastGatewayEndpoint = it.groupValues[1]
                                lastGatewayHost = it.groupValues[1].substringBefore(':')
                            }
                            // The core's own verdict that this
                            // ClientHello's traffic is being dropped
                            // while its control plane answers: the
                            // rotation's early evidence, counted on
                            // this spawn alone.
                            if (line.contains("data-plane validation timed out")) {
                                state.dataPlaneDrops++
                            }
                            // Smart rotation evidence (see
                            // NO_CANDIDATE_QUICK_MS): the scan
                            // line starts the evidence clock,
                            // candidate-ok pings are the hello
                            // passing, and Aether's own no-gateway
                            // verdict ends the attempt at once
                            // instead of rescanning the same
                            // refused name inside one process.
                            if (line.contains("scan mode=")) {
                                if (state.scanStartedAtMs == 0L) {
                                    state.scanStartedAtMs = SystemClock.elapsedRealtime()
                                }
                            }
                            if (line.contains("candidate ok")) {
                                state.candidateCount++
                                if (state.firstCandidateAtMs == 0L) {
                                    state.firstCandidateAtMs = SystemClock.elapsedRealtime()
                                }
                            }
                            if (line.contains("tls established")) {
                                state.tlsEstablished = true
                            }
                            if (line.contains("no usable MASQUE gateway found") ||
                                line.contains("scan deadline reached")
                            ) {
                                state.noGatewayVerdict = true
                            }
                            if (line.contains("tunnel failed before validation")) {
                                state.tunnelEndedBeforeValidation++
                            }
                            if (line.contains("connect-ip status: 400")) {
                                state.connectIp400 = true
                            }
                            exitlocReg.find(line)?.let {
                                state.entryRttMs = it.groupValues[1].toLong()
                            }
                            // Never verbatim: Aether lines carry
                            // gateway addresses and can carry
                            // identity paths and tokens. Redacted
                            // and capped before the living log,
                            // the same rule CoreManager applies
                            // to core tails.
                            LivingLog.log(
                                "ENTRY", "aether: " + LivingLog.redact(line.take(1_024)),
                                mapOf(
                                    "spawnGen" to state.gen.toString(),
                                    "dataPlaneDrops" to state.dataPlaneDrops.toString(),
                                ),
                            )
                            val stage = stageOf(line)
                            if (stage != null && stage != state.stage && isCurrentSpawn(state, proc)) {
                                state.stage = stage
                                runCatching { stageListener?.invoke(stage) }
                            }
                        }
                    }
                }
                // Output ended: the entry died (C1) only when this
                // spawn is still the latest, no start or rotation
                // owns the lifecycle, no newer start has begun, and
                // nobody stopped it. A death mid-recovery or
                // mid-rotation is the start loop's own attempt
                // ending, never a second recovery trigger.
                if (isCurrentSpawn(state, proc) &&
                    !startInProgress && !proc.isAlive && !intentionalStop &&
                    startSeq.get() == currentStartSeq && !cancelRequestedFor(currentStartSeq)
                ) {
                    LivingLog.log(
                        "ENTRY", "aether process died on its own",
                        mapOf(
                            "spawnGen" to state.gen.toString(),
                            "seq" to currentStartSeq.toString(),
                            "dataPlaneDrops" to state.dataPlaneDrops.toString(),
                        ),
                    )
                    runCatching { deathListener?.invoke() }
                }
            }, "aether-output").apply { isDaemon = true }.start()
            proc to state
        } catch (e: Throwable) {
            // A failure after builder.start() (reader thread,
            // logging) must not leak a running Aether nobody
            // holds: kill it and unpublish it before returning.
            spawnedProc?.let { proc ->
                if (process === proc) process = null
                if (currentSpawn === spawnedState) currentSpawn = null
                runCatching { proc.destroy() }
                if (!waitForExit(proc, 2_000L) { }) {
                    runCatching { proc.destroyForcibly() }
                    waitForExit(proc, 2_000L) { }
                }
                LivingLog.log(
                    "ENTRY", "aether spawn failure cleaned up its process",
                    mapOf("aliveAfter" to proc.isAlive.toString()),
                )
            }
            LivingLog.log(
                "ENTRY", "aether spawn failed",
                mapOf(
                    "error" to LivingLog.redact((e.message ?: e.javaClass.simpleName).take(512)),
                    "seq" to seq.toString(), "attempt" to attempt.toString(),
                    "reason" to reason, "callerFn" to callerFn,
                ),
            )
            null
        }
    }

    /** One output line, capped at 4096 chars, the rest of the line discarded. Null at end of stream. */
    private fun readCappedLine(reader: java.io.BufferedReader): String? {
        val builder = StringBuilder()
        var truncated = false
        while (true) {
            val c = reader.read()
            if (c < 0) {
                return if (builder.isEmpty() && !truncated) null else builder.toString()
            }
            if (c == '\n'.code) {
                if (truncated) builder.append("...[line truncated]")
                return builder.toString().trimEnd('\r')
            }
            if (builder.length < 4_096) {
                builder.append(c.toChar())
            } else {
                truncated = true
            }
        }
    }

    /**
     * PattNG's readiness rule: hold one probe connection and wait for the
     * greeting on that same connection. A listener bound before its tunnel
     * is up accepts into its backlog and says nothing, so reconnecting in a
     * loop would only queue dead probes.
     *
     * The wait itself has no failure deadline, the way PattNG repeats its
     * 30 s warm-up rounds for as long as its core runs. It ends early only
     * for the rotation: when the core has twice reported this hello's data
     * plane being dropped (DROPPED), or when the attempt budget runs out
     * (BUDGET), the caller rotates to the next fingerprint instead of
     * letting one refused shape hunt forever, which is what a network
     * that filters by ClientHello otherwise gets (the 2026-12-10 01:36
     * log: five minutes inside one process, every gateway dropping the
     * same hello's traffic). The budget is a rotation trigger, never a
     * failure verdict: the start fails only when every SNI and
     * fingerprint combination has had its attempt.
     */
    private fun awaitGreeting(
        proc: Process,
        state: SpawnState,
        port: Int,
        seq: Int,
        budgetMs: Long = ATTEMPT_BUDGET_MS,
        noCandidateMs: Long = NO_CANDIDATE_QUICK_MS,
        noEvidenceMs: Long = NO_EVIDENCE_QUICK_MS,
        dropThreshold: Int = DROP_ROTATE_THRESHOLD,
    ): AttemptEnd {
        // Monotonic deadline (slice 3): a wall-clock jump must
        // not stretch or shrink an attempt budget. Every socket
        // operation is capped at what remains of the budget, so
        // the rotation bound is real: no connect, read or sleep
        // inside the wait can carry the attempt past it by more
        // than the scheduling instant after the last check.
        val attemptStartedAt = SystemClock.elapsedRealtime()
        fun remainingMs(): Long = budgetMs - (SystemClock.elapsedRealtime() - attemptStartedAt)
        var socket: Socket? = null
        // Greeting state: 0 expects the version byte, 1 expects
        // the method byte. A read timeout keeps the state, so a
        // method byte arriving after the timeout is read as the
        // method, never as a fresh version byte; an unexpected
        // byte closes the probe and reconnects instead of
        // desyncing the stream one byte at a time.
        var greetingStage = 0
        fun dropProbe() {
            runCatching { socket?.close() }
            socket = null
            greetingStage = 0
        }
        try {
            while (true) {
                if (cancelRequestedFor(seq)) return AttemptEnd.CANCELLED
                if (!proc.isAlive) return AttemptEnd.DIED
                if (state.dataPlaneDrops >= dropThreshold) return AttemptEnd.DROPPED
                // Aether's own verdicts end the attempt now:
                // no usable gateway, or its tunnel failing
                // before validation twice under the same hello.
                // Left alone the core rescans and reconnects
                // with the same refused name indefinitely.
                if (state.noGatewayVerdict) return AttemptEnd.REFUSED
                if (state.connectIp400) return AttemptEnd.CONNECT_IP_400
                if (state.tunnelEndedBeforeValidation >= 2) return AttemptEnd.REFUSED
                val nowMs = SystemClock.elapsedRealtime()
                if (state.scanStartedAtMs != 0L && state.candidateCount == 0 &&
                    !state.tlsEstablished &&
                    nowMs - state.scanStartedAtMs >= noCandidateMs
                ) {
                    return AttemptEnd.NO_CANDIDATE
                }
                if (state.candidateCount == 0 && !state.tlsEstablished &&
                    nowMs - attemptStartedAt >= noEvidenceMs
                ) {
                    return AttemptEnd.NO_CANDIDATE
                }
                if (remainingMs() <= 0) return AttemptEnd.BUDGET
                if (socket == null) {
                    socket = Socket()
                    try {
                        socket!!.connect(
                            InetSocketAddress("127.0.0.1", port),
                            minOf(2_000L, remainingMs()).coerceAtLeast(1L).toInt(),
                        )
                        if (socket!!.localSocketAddress == socket!!.remoteSocketAddress) {
                            // Self-connect, PattNG SocksAnswers:
                            // our own greeting read back is not
                            // a listener answering.
                            dropProbe()
                            if (!sleepOrInterrupt(state, minOf(300L, remainingMs()).coerceAtLeast(1L))) {
                                return AttemptEnd.CANCELLED
                            }
                            continue
                        }
                        socket!!.soTimeout = minOf(500L, remainingMs()).coerceAtLeast(1L).toInt()
                        socket!!.getOutputStream().write(SOCKS_GREETING)
                        socket!!.getOutputStream().flush()
                        greetingStage = 0
                    } catch (e: InterruptedException) {
                        state.interrupted = true
                        return AttemptEnd.CANCELLED
                    } catch (e: Exception) {
                        dropProbe()
                        if (remainingMs() <= 0) return AttemptEnd.BUDGET
                        if (!sleepOrInterrupt(state, minOf(500L, remainingMs()).coerceAtLeast(1L))) {
                            return AttemptEnd.CANCELLED
                        }
                        continue
                    }
                }
                try {
                    socket!!.soTimeout = minOf(500L, remainingMs()).coerceAtLeast(1L).toInt()
                    val byte = socket!!.getInputStream().read()
                    if (byte < 0) {
                        dropProbe()
                        continue
                    }
                    if (greetingStage == 0) {
                        if (byte != 0x05) {
                            // Not a SOCKS greeting at all: this
                            // listener is not answering as one.
                            dropProbe()
                            if (!sleepOrInterrupt(state, minOf(300L, remainingMs()).coerceAtLeast(1L))) {
                                return AttemptEnd.CANCELLED
                            }
                            continue
                        }
                        greetingStage = 1
                        continue
                    }
                    // Method byte.
                    if (byte != 0x00) return AttemptEnd.DIED
                    // The greeting counts only from our own
                    // still-living process, and only with
                    // identity evidence: this spawn has printed
                    // and has not reported a bind failure. A
                    // SOCKS greeting itself carries no identity,
                    // so a foreign listener that took the port
                    // in the race after portFree could otherwise
                    // answer for a tunnel that is not ours while
                    // our process hunts on. Without evidence
                    // yet, drop the probe and ask again inside
                    // the attempt budget. Named limit: a foreign
                    // listener plus our process printing
                    // normally and never binding cannot be told
                    // apart by greeting alone; the bind-failure
                    // line and the process-death check are the
                    // evidence available, and both are required
                    // here.
                    if (state.bindFailed) return AttemptEnd.DIED
                    if (!state.sawOutput) {
                        dropProbe()
                        if (!sleepOrInterrupt(state, minOf(250L, remainingMs()).coerceAtLeast(1L))) {
                            return AttemptEnd.CANCELLED
                        }
                        continue
                    }
                    return if (proc.isAlive && process === proc) {
                        AttemptEnd.GREETING
                    } else {
                        AttemptEnd.DIED
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    // The listener is holding the probe until the
                    // tunnel is up. Keep waiting on it, greeting
                    // stage preserved. At the budget the loop
                    // head returns BUDGET.
                    if (remainingMs() <= 0) return AttemptEnd.BUDGET
                } catch (e: Exception) {
                    // The listener went away under the probe (the
                    // core exited or reset the connection). Drop
                    // the probe and let the loop notice the dead
                    // process; never throw out of here.
                    dropProbe()
                    if (!proc.isAlive) return AttemptEnd.DIED
                    if (remainingMs() <= 0) return AttemptEnd.BUDGET
                    if (!sleepOrInterrupt(state, minOf(300L, remainingMs()).coerceAtLeast(1L))) {
                        return AttemptEnd.CANCELLED
                    }
                }
            }
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Sleeps, or records the interrupt on [state] and returns
     * false. The flag itself is restored by the caller only after
     * cleanup, so the shutdown signal ends the wait without
     * aborting the kill that follows it.
     */
    private fun sleepOrInterrupt(state: SpawnState, ms: Long): Boolean =
        try {
            Thread.sleep(ms)
            true
        } catch (e: InterruptedException) {
            state.interrupted = true
            false
        }

    /**
     * A user stop: cancel any start in progress, then kill the process.
     * The cancel flag is set before the lock is taken, so a start
     * holding the lock aborts its greeting wait within one read cycle
     * and frees the lock; the kill itself is serialized behind it.
     */
    fun stop(reason: String = "unspecified") {
        val callerFn = LivingLog.callerName(1)
        LivingLog.log(
            "ENTRY", "aether stop requested",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "running" to isRunning().toString(),
                "seq" to startSeq.get().toString(),
                "spawnGen" to spawnGen.get().toString(),
                "startInProgress" to startInProgress.toString(),
            ),
        )
        // Cancel the starts begun up to now, and only those.
        val target = startSeq.get()
        cancelUpTo.accumulateAndGet(target) { a, b -> maxOf(a, b) }
        lifecycleLock.lock()
        try {
            if (startSeq.get() != target) {
                val newest = startSeq.get()
                val newerInFlight = synchronized(ownershipLock) { startsInFlight > 0 }
                val newerOwns = lastStartSucceededSeq == newest &&
                    currentStartSeq == newest && isRunning()
                if (newerOwns) {
                    // A newer start succeeded and owns the entry:
                    // it is a new session's process, not this
                    // stop's to kill, and its death must not be
                    // muted either (slice 3).
                    LivingLog.log(
                        "ENTRY", "stale aether stop ignored, newer start owns the entry",
                        mapOf(
                            "reason" to reason, "callerFn" to callerFn,
                            "targetSeq" to target.toString(),
                            "seq" to newest.toString(),
                        ),
                    )
                    return
                }
                if (newerInFlight) {
                    // The newer start is queued or running and
                    // may yet own the entry, or may die queued
                    // and leave the old process ownerless. Defer
                    // this stop to its ending instead of
                    // dropping it.
                    synchronized(ownershipLock) {
                        deferredStopTarget = target
                        deferredStopForSeq = newest
                    }
                    LivingLog.log(
                        "ENTRY", "stale aether stop deferred behind newer start",
                        mapOf(
                            "reason" to reason, "callerFn" to callerFn,
                            "targetSeq" to target.toString(),
                            "seq" to newest.toString(),
                        ),
                    )
                    return
                }
                // The newer start already ended without owning
                // the entry: whatever process remains is the
                // one this stop was aimed at, ownerless. Kill
                // it below instead of ignoring the stop.
                LivingLog.log(
                    "ENTRY", "stale aether stop proceeding, newer start never owned the entry",
                    mapOf(
                        "reason" to reason, "callerFn" to callerFn,
                        "targetSeq" to target.toString(),
                        "seq" to newest.toString(),
                    ),
                )
            }
            intentionalStop = true
            stopProcess(reason, callerFn)
        } finally {
            lifecycleLock.unlock()
        }
    }

    /**
     * True when nothing listens on the entry port. A bind probe
     * with a short wait for a just-reaped orphan to release the
     * port; the probe socket closes before the spawn binds.
     */
    private fun portFree(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        while (true) {
            val free = runCatching {
                java.net.ServerSocket().use { probe ->
                    probe.reuseAddress = true
                    probe.bind(java.net.InetSocketAddress("127.0.0.1", PORT))
                }
                true
            }.getOrDefault(false)
            if (free) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(200)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    /**
     * Kill the process without touching the cancel flag, for
     * start() cleanup and SNI rotation. An interrupt during the
     * wait never aborts the kill: the wait continues to its
     * deadline, forcibly if needed, and the flag is restored at
     * the end.
     */
    private fun stopProcess(reason: String = "unspecified", callerFn: String = "unknown"): Boolean {
        discardPendingWinner("process stop: $reason")
        val stopStartedAt = SystemClock.elapsedRealtime()
        intentionalStop = true
        val genAfter = spawnGen.incrementAndGet()
        currentSpawn = null
        val proc = process ?: run {
            LivingLog.log(
                "ENTRY", "aether stop no-op, no process",
                mapOf(
                    "reason" to reason, "callerFn" to callerFn,
                    "spawnGen" to genAfter.toString(),
                ),
            )
            return true
        }
        runningSni = null
        runningFingerprint = null
        var interrupted = false
        runCatching { proc.destroy() }
        if (!waitForExit(proc, 2_000L) { interrupted = true }) {
            runCatching { proc.destroyForcibly() }
            waitForExit(proc, 2_000L) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        val stopped = !proc.isAlive
        if (stopped) {
            if (process === proc) process = null
        } else {
            // Keep the handle: a survivor still holds the port,
            // isRunning must keep saying so, and a later stop
            // must be able to retry on the same process instead
            // of meeting it as a foreign listener.
            process = proc
        }
        LivingLog.log(
            "ENTRY", if (stopped) "aether stopped" else "aether did not stop, handle kept",
            mapOf(
                "reason" to reason, "callerFn" to callerFn,
                "spawnGen" to genAfter.toString(),
                "aliveAfter" to proc.isAlive.toString(),
                "stopMs" to (SystemClock.elapsedRealtime() - stopStartedAt).toString(),
            ),
        )
        return stopped
    }

    /** Waits up to [timeoutMs] for [proc] to exit, through interrupts. True when it exited. */
    private fun waitForExit(proc: Process, timeoutMs: Long, onInterrupt: () -> Unit): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (proc.isAlive) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            try {
                if (proc.waitFor(remaining, TimeUnit.MILLISECONDS)) return true
            } catch (e: InterruptedException) {
                onInterrupt()
            }
        }
        return true
    }

    /**
     * Kill aether processes left behind by an earlier app process
     * (PattNG's reapStale, widened after the 2026-12-10 01:36 log).
     * This runs at the top of a start, right after the tracked process
     * was stopped, so no living process can be ours: any process whose
     * command line is this app's own aether binary is an orphan of an
     * earlier run, whatever marker it carries. One such orphan held
     * the listener port that night and the first fresh spawn died on
     * "Address already in use" in 79 ms. The binary path lives under
     * this app's private native library directory, so no other app's
     * process can match it.
     */
    private fun reapStale(context: Context) {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so").absolutePath
        val myPid = android.os.Process.myPid()
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == myPid) continue
            try {
                // Exact argv[0], not a substring: a process that
                // merely mentions the binary path in an argument
                // is not our orphan. The owner marker, when
                // readable, must name another app process: a
                // process owned by this process is the tracked
                // one or its sibling, never stale here, since
                // reap runs after the tracked process stopped.
                if (!isOurAether(entry, binary, myPid)) continue
                val startTime = processStartTime(entry) ?: continue
                // PID-reuse guard: re-prove identity immediately
                // before the kill. The pid could have exited and
                // been reused between the scan and the signal;
                // the start time from /proc/<pid>/stat names the
                // exact process instance, and a reused pid has a
                // different one. Named limit: the recheck and the
                // signal still cannot be one atomic step, so a
                // reuse inside that instant remains theoretically
                // possible; it needs the orphan to die and its
                // pid to recycle within microseconds.
                if (!isOurAether(entry, binary, myPid) ||
                    processStartTime(entry) != startTime
                ) {
                    LivingLog.log(
                        "ENTRY", "stale aether identity changed before reap, not killing",
                        mapOf("pid" to entry.name),
                    )
                    continue
                }
                android.os.Process.killProcess(pid)
                // Verify the orphan actually died: a survivor
                // still holds the port, and the foreign-listener
                // guard after this reap is what then fails the
                // start honestly. Survival is judged by the same
                // start time, so a reused pid is not a survivor.
                val deadline = SystemClock.elapsedRealtime() + 2_000L
                while (processStartTime(entry) == startTime &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    try {
                        Thread.sleep(100)
                    } catch (e: InterruptedException) {
                        // The orphan is already signalled; restore
                        // and let the port guard judge the result.
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                LivingLog.log(
                    "ENTRY",
                    if (processStartTime(entry) == startTime) {
                        "stale aether survived reap"
                    } else {
                        "reaped stale aether"
                    },
                    mapOf("pid" to entry.name),
                )
            } catch (e: Exception) {
                // Not ours or already gone.
            }
        }
    }

    /** True when /proc/[entry] is this app's Aether binary owned by another app process. */
    private fun isOurAether(entry: File, binary: String, myPid: Int): Boolean {
        val argv0 = runCatching {
            File(entry, "cmdline").readBytes()
                .decodeToString().substringBefore('\u0000')
        }.getOrNull() ?: return false
        if (argv0 != binary) return false
        val owner = runCatching {
            File(entry, "environ").readBytes().decodeToString()
                .split('\u0000')
                .firstOrNull { it.startsWith("WAYOUT_AETHER_OWNER=") }
                ?.substringAfter('=')?.toIntOrNull()
        }.getOrNull()
        // Unreadable owner (older build, permission) still
        // counts: the exact binary path is under this app's
        // private native library directory. Our own owner does
        // not count.
        return owner == null || owner != myPid
    }

    /** Field 22 of /proc/<pid>/stat, the process start time: one process instance's identity. */
    private fun processStartTime(entry: File): String? = runCatching {
        val stat = File(entry, "stat").readText()
        // The command name in parentheses can hold spaces and
        // parentheses; fields after the last ')' start at
        // field 3, so start time (field 22) is index 19 there.
        val close = stat.lastIndexOf(')')
        if (close < 0) return@runCatching null
        stat.substring(close + 1).trim().split(' ').getOrNull(19)
    }.getOrNull()
}
