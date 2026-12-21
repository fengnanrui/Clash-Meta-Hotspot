package com.github.kr328.clash.design

import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.service.store.HotspotState
import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignAboutBinding
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    enum class Request {
        ToggleStatus,
        ToggleHotspot,
        OpenProxy,
        OpenProfiles,
        OpenProviders,
        OpenLogs,
        OpenSettings,
        OpenHelp,
        OpenAbout,
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    suspend fun setHotspot(enabled: Boolean, status: HotspotState) = withContext(Dispatchers.Main) {
        binding.hotspotSwitch.isChecked = enabled
        binding.hotspotStatus.text = context.getString(status.label())
        binding.hotspotCard.contentDescription = context.getString(R.string.hotspot_home_title) + ", " + binding.hotspotStatus.text
    }

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            binding.forwarded = value.trafficTotal()
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }
        }
    }

    suspend fun setHasProviders(has: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasProviders = has
        }
    }

    suspend fun showAbout(versionName: String, store: UiStore, checkForUpdate: () -> Unit) {
        withContext(Dispatchers.Main) {
            val binding = DesignAboutBinding.inflate(context.layoutInflater).apply {
                this.versionName = versionName
                autoUpdate.isChecked = store.autoUpdate
                autoUpdate.setOnCheckedChangeListener { _, enabled -> store.autoUpdate = enabled }
            }

            AlertDialog.Builder(context)
                .setView(binding.root)
                .setPositiveButton(R.string.update_check) { _, _ -> checkForUpdate() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    init {
        binding.self = this
        binding.hotspotCard.setOnClickListener { request(Request.ToggleHotspot) }
        binding.hotspotSwitch.setOnClickListener { request(Request.ToggleHotspot) }

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}

internal fun HotspotState.label() = when (this) {
    HotspotState.OFF -> R.string.hotspot_home_off
    HotspotState.VPN -> R.string.hotspot_home_wait
    HotspotState.READY -> R.string.hotspot_home_active
    HotspotState.ERROR -> R.string.hotspot_home_error
    HotspotState.CLEANUP_FAILED -> R.string.hotspot_cleanup_failed
    HotspotState.STOPPING -> R.string.hotspot_stopping
    HotspotState.AUTH -> R.string.hotspot_authorizing
    HotspotState.WAIT -> R.string.hotspot_waiting
    HotspotState.UNKNOWN, HotspotState.REPAIR -> R.string.hotspot_uncertain
    HotspotState.START -> R.string.hotspot_home_pending
}
