package com.paa.assistant.services

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.paa.assistant.core.shell.PhonePowers
import com.paa.assistant.core.shell.PowersSetup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "PAA powers" quick-settings tile: one tap after a restart turns on Wireless debugging, PAA's helper and its accessibility. */
class PowersTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartListening() {
        scope.launch {
            val on = PhonePowers.helperAlive(this@PowersTileService)
            withContext(Dispatchers.Main) { show(if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE, if (on) "On" else "Tap to turn on") }
        }
    }

    override fun onClick() {
        if (!PhonePowers.isPaired(this)) { PowersSetup.start(applicationContext); return }
        show(Tile.STATE_UNAVAILABLE, "Turning on…")
        scope.launch {
            val status = PhonePowers.bringUp(applicationContext)
            val on = PhonePowers.helperAlive(applicationContext)
            withContext(Dispatchers.Main) { show(if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE, if (on) "On" else status.take(40)) }
        }
    }

    private fun show(state: Int, sub: String) {
        qsTile?.apply {
            this.state = state
            label = "PAA powers"
            if (android.os.Build.VERSION.SDK_INT >= 29) subtitle = sub
            updateTile()
        }
    }
}
