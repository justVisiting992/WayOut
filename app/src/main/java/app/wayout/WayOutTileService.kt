package app.wayout

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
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

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val phase = Engine.phase
        if (phase == Engine.Phase.CONNECTED || phase == Engine.Phase.ENTRY ||
            phase == Engine.Phase.LIST || phase == Engine.Phase.TESTING ||
            phase == Engine.Phase.PROVING
        ) {
            startService(Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_STOP))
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
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_power)
        tile.label = "WayOut"
        if (Build.VERSION.SDK_INT >= 30) {
            tile.subtitle = when {
                connected && Engine.exitCountry.isNotEmpty() -> Countries.nameOf(Engine.exitCountry)
                connected -> "Connected"
                Engine.phase == Engine.Phase.OFF -> "Off"
                else -> Engine.statusLine
            }
        }
        tile.updateTile()
    }
}
