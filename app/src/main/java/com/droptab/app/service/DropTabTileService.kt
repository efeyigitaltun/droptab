package com.droptab.app.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Quick Settings toggle for the explicitly user-started local transfer server. */
class DropTabTileService : TileService() {
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        stateJob?.cancel()
        stateJob = tileScope.launch {
            DropTabService.state.collect(::renderState)
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (DropTabService.state.value is ServiceState.Running) {
            DropTabService.stop(this)
        } else {
            DropTabService.start(this)
        }
    }

    override fun onDestroy() {
        stateJob?.cancel()
        tileScope.cancel()
        super.onDestroy()
    }

    private fun renderState(state: ServiceState) {
        val tile = qsTile ?: return
        tile.label = getString(com.droptab.app.R.string.app_name)
        when (state) {
            ServiceState.Stopped -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "Sunucu kapalı"
                tile.contentDescription = "DropTab sunucusu kapalı. Başlatmak için dokunun."
            }
            is ServiceState.Error -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "Başlatılamadı"
                tile.contentDescription = "DropTab sunucusu başlatılamadı: ${state.message}"
            }
            is ServiceState.Running -> {
                val groupedPin = state.pin.take(3) + " " + state.pin.drop(3)
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "${state.ip}:${state.port} · PIN $groupedPin"
                tile.contentDescription = "DropTab açık: ${state.ip}:${state.port}, PIN $groupedPin. Durdurmak için dokunun."
            }
        }
        tile.updateTile()
    }
}
