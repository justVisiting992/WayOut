// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.wayout.engine.Announcements
import app.wayout.engine.Engine
import app.wayout.proxy.Countries

/**
 * The Quick Settings tile, following the WireGuard tile pattern: the
 * tile is bound by SystemUI, so a tap is a user action even when the
 * app process was killed, and it drives the same service actions the
 * activity and the notification use. Tap while off starts the
 * connection with the user's last selection; tap while connecting or
 * connected stops. The one forced exception is VPN consent: if
 * VpnService.prepare returns an intent, the tap opens MainActivity to
 * ask, because Android requires that dialog from an activity.
 *
 * Tile state is read from the Engine at listening time. When the
 * process is dead the tile binds a fresh process whose engine is off,
 * which is truthful: the VPN died with the old process.
 *
 * Failure discipline follows ZedSecure's ZedTileService: every tap
 * step is guarded, a failed start opens the app instead of crashing
 * SystemUI's binding or stranding the tile, a locked device must
 * unlock before a stop and opens the app to start, and the subtitle
 * names no exit country while the device is secure. Named
 * adaptation: ZedSecure collects a state flow while listening;
 * WayOut has no flow here, so listening repaints on a short cadence
 * for a bounded window only, and the service's requestListeningState
 * on phase changes covers the rest. An unbounded 2 s poll for as
 * long as the panel happened to stay bound was a leak, not a watch.
 * The loop also stops itself once the phase is stable (off,
 * connected or failed) and a repaint whose display key matches the
 * last painted one never reaches SystemUI, so a bound panel costs
 * no repeated icon builds or tile updates, and nothing re-arms the
 * loop except a fresh listening window, a tap, or the service's
 * phase-change request.
 */
class WayOutTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())

    // Bounded repaint: at most LISTENING_REPAINTS ticks per listening
    // window or tap, then the loop stops itself. One runnable, always
    // removed before it is rescheduled, so taps and re-listens can
    // never stack parallel loops.
    private var repaintsLeft = 0

    /** True while the bounded window belongs to a tap, whose phase may still be settling from a stable one. */
    private var tapWindow = false

    /** Last display key actually painted; a matching repaint is skipped whole. */
    private var lastPaintedKey: String? = null

    private val repaint = object : Runnable {
        override fun run() {
            val phase = updateTile()
            repaintsLeft--
            val transitional = phase == Engine.Phase.ENTRY || phase == Engine.Phase.LIST ||
                phase == Engine.Phase.TESTING || phase == Engine.Phase.PROVING ||
                (Engine.powerDesiredActive && phase == Engine.Phase.OFF) ||
                (!Engine.powerDesiredActive && phase != Engine.Phase.OFF)
            if (repaintsLeft > 0 && (transitional || tapWindow)) {
                handler.postDelayed(this, REPAINT_MS)
            } else {
                tapWindow = false
            }
        }
    }

    private fun repaintSoon() {
        handler.removeCallbacks(repaint)
        repaintsLeft = TAP_REPAINTS
        tapWindow = true
        handler.postDelayed(repaint, 500)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        // A fresh binding may hold a default tile; never dedupe
        // the first paint of a binding against the last one.
        lastPaintedKey = null
        updateTile()
    }

    override fun onStartListening() {
        L10n.load(this)
        super.onStartListening()
        handler.removeCallbacks(repaint)
        lastPaintedKey = null
        tapWindow = false
        repaintsLeft = LISTENING_REPAINTS
        handler.post(repaint)
    }

    override fun onStopListening() {
        handler.removeCallbacks(repaint)
        repaintsLeft = 0
        tapWindow = false
        super.onStopListening()
    }

    // ---------------------------------------------------------- tap handling
    // Direction follows standing power intent, so a second tap
    // during startup or teardown reverses it, last tap wins.
    // Stop sends the same ACTION_STOP as app and notification,
    // source logged as tile. Consent, lock and always-on open
    // the app, which owns those dialogues and explanations.
    override fun onClick() {
        super.onClick()
        // A tap must never crash: prepare, startService and
        // startForegroundService can all throw (consent state,
        // background-start refusal, a dead binding), and an
        // uncaught throw here kills the tile and reads as the
        // app crashing. ZedSecure guards the same steps and
        // opens the app when a start does not land.
        runCatching {
            val phase = Engine.phase
            // Direction is the standing power intent, not the
            // settling phase: a second tap during teardown
            // reverses to a pending start, a second tap during
            // startup cancels it. Last tap wins, generation
            // claimed in the service. A plain failure is truth:
            // the tap starts again.
            val intentActive = Engine.powerDesiredActive &&
                !(phase == Engine.Phase.FAILED && !Engine.blockingHold)
            if (Engine.blockingHold && intentActive && !Engine.alwaysOnActive) {
                // Held traffic: tile tap disconnects and
                // releases, Retry lives on the main screen
                // pill and the notification.
                if (isLocked) unlockAndRun { stopFromTile() } else stopFromTile()
                return
            }
            if (intentActive && phase != Engine.Phase.FAILED) {
                // Always-on is Android's switch: a tile stop
                // would only be restarted by the system, so
                // open the app, which explains and offers VPN
                // settings.
                if (Engine.alwaysOnActive) {
                    openApp()
                    return
                }
                // ZedSecure's runSafely: stopping the VPN from a
                // locked panel takes an unlock first.
                if (isLocked) {
                    unlockAndRun { stopFromTile() }
                } else {
                    stopFromTile()
                }
                return
            }
            if (isLocked) {
                openApp()
                return
            }
            // A blocking announcement standing unresolved
            // holds power here too: the tap opens the app,
            // where the dialogue stands before any connect,
            // instead of starting around it. Stopping above
            // never waits. The read is the persisted cache
            // only, no fetch beside the tunnel.
            if (Announcements.nextBlocking(
                    this, BuildConfig.VERSION_NAME,
                ) != null
            ) {
                openApp()
                return
            }
            val consent = VpnService.prepare(this)
            if (consent != null) {
                openApp()
                return
            }
            val started = runCatching {
                startForegroundService(
                    Intent(this, WayOutVpnService::class.java)
                        .setAction(WayOutVpnService.ACTION_START),
                )
            }.isSuccess
            if (!started) {
                openApp()
                return
            }
            repaintSoon()
        }.onFailure {
            runCatching { openApp() }
            repaintSoon()
        }
    }

    private fun stopFromTile() {
        runCatching {
            startService(
                Intent(this, WayOutVpnService::class.java)
                    .setAction(WayOutVpnService.ACTION_STOP)
                    .putExtra(WayOutVpnService.EXTRA_STOP_SOURCE, "tile"),
            )
        }
        repaintSoon()
    }

    private fun openApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                val pending = PendingIntent.getActivity(
                    this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    // ---------------------------------------------------------- tile painting
    // Apparent state, deduped by display key: an unchanged
    // repaint builds no icon and makes no binder call. No
    // exit country on a locked panel. Repaint windows are
    // bounded; phase changes re-listen through the service.
    /** Paints the tile if its display changed; returns the phase judged, for the repaint loop. */
    private fun updateTile(): Engine.Phase {
        val phase = Engine.phase
        runCatching {
            val tile = qsTile ?: return phase
            // Apparent state, same as the main screen: the
            // standing intent paints at once, teardown and
            // startup behind it. A plain failure stands.
            val apparentOff = !Engine.powerDesiredActive &&
                phase != Engine.Phase.OFF
            val apparentConnecting = Engine.powerDesiredActive &&
                phase == Engine.Phase.OFF
            val connected = phase == Engine.Phase.CONNECTED && !apparentOff
            val on = apparentConnecting ||
                (!apparentOff &&
                    ((phase != Engine.Phase.OFF && phase != Engine.Phase.FAILED) ||
                        Engine.blockingHold))
            val state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            val subtitle = when {
                // ZedSecure's secure rule: no exit country on a
                // locked panel, the phase word only.
                connected && isSecure -> "Connected"
                connected && Engine.exitCountry.isNotEmpty() ->
                    Countries.nameOf(Engine.exitCountry)
                connected -> "Connected"
                apparentOff -> "Off"
                apparentConnecting -> "Connecting"
                Engine.blockingHold -> "Traffic blocked"
                phase == Engine.Phase.OFF -> "Off"
                // FAILED carries its retained reason; connecting
                // phases carry their honest status, never
                // Connected before TUN plus proof (slice 3).
                else -> Engine.statusLine
            }
            // Dedupe before building anything: an unchanged
            // repaint costs no icon, no tile mutation and no
            // updateTile binder call into SystemUI.
            val key = "$state|$subtitle|${if (Build.VERSION.SDK_INT >= 30) 1 else 0}"
            if (key == lastPaintedKey) return phase
            lastPaintedKey = key
            tile.state = state
            tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_power)
            tile.label = "WayOut"
            if (Build.VERSION.SDK_INT >= 30) {
                tile.subtitle = L10n.t(subtitle)
            }
            tile.updateTile()
        }
        return phase
    }

    private companion object {
        const val REPAINT_MS = 2_000L

        // 15 ticks at 2 s: a 30 s listening window, then quiet.
        // Phase changes re-listen through the service, which
        // starts a fresh bounded window.
        const val LISTENING_REPAINTS = 15

        // A tap repaints for 10 s, long enough for the phase to
        // land, then stops.
        const val TAP_REPAINTS = 5
    }
}
