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
 */
class WayOutTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())

    // A tap only asks the service to start or stop; the phase
    // changes a moment later, in another component. Repainting
    // only at listening time left the tile showing Connected
    // after a stop tap until SystemUI happened to rebind it, so
    // a tap schedules its own repaints and reads the phase fresh
    // each time. The service also asks for a re-listen on phase
    // changes; this covers the gap before that lands.
    private fun repaintSoon() {
        handler.postDelayed({ updateTile() }, 500)
        handler.postDelayed({ updateTile() }, 2000)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    // While the panel is open the tile re-reads the phase on a
    // short cadence, so it cannot sit stale on a state the
    // engine left behind when no service listener is alive to
    // ask SystemUI for a re-listen (service destroyed, process
    // restarted). Listening is the panel being open, so this
    // costs nothing the rest of the time.
    private val listeningRepaint = object : Runnable {
        override fun run() {
            updateTile()
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        handler.removeCallbacks(listeningRepaint)
        handler.post(listeningRepaint)
    }

    override fun onStopListening() {
        handler.removeCallbacks(listeningRepaint)
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val phase = Engine.phase
        if (phase == Engine.Phase.CONNECTED || phase == Engine.Phase.ENTRY ||
            phase == Engine.Phase.LIST || phase == Engine.Phase.TESTING ||
            phase == Engine.Phase.PROVING
        ) {
            startService(Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_STOP))
            repaintSoon()
            return
        }
        val consent = VpnService.prepare(this)
        if (consent != null) {
            openApp()
            return
        }
        startForegroundService(
            Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_START),
        )
        repaintSoon()
    }

    private fun openApp() {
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

    private fun updateTile() {
        val tile = qsTile ?: return
        val connected = Engine.phase == Engine.Phase.CONNECTED
        // Connecting counts as on: a tap in that state stops, so
        // the tile must not read as off while it is coming up.
        val on = Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_power)
        tile.label = "WayOut"
        if (Build.VERSION.SDK_INT >= 30) {
            tile.subtitle = when {
                connected && Engine.exitCountry.isNotEmpty() -> Countries.nameOf(Engine.exitCountry)
                connected -> "Connected"
                Engine.phase == Engine.Phase.OFF -> "Off"
                // FAILED carries its retained reason; connecting
                // phases carry their honest status, never
                // Connected before TUN plus proof (slice 3).
                else -> Engine.statusLine
            }
        }
        tile.updateTile()
    }
}
