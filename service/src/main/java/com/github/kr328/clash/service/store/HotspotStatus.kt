package com.github.kr328.clash.service.store

enum class HotspotState {
    OFF, START, AUTH, WAIT, READY, REPAIR, UNKNOWN, ERROR, CLEANUP_FAILED, STOPPING, VPN
}

data class HotspotStatus(val state: HotspotState, val time: Long = 0, val detail: String = "") {
    fun encode(session: String) = "$session|$state|$time|${detail.take(240)}"

    companion object {
        fun read(raw: String, session: String, enabled: Boolean, vpn: Boolean, now: Long): HotspotStatus {
            val parts = raw.split('|', limit = 4)
            val state = HotspotState.values().find { it.name == parts.getOrNull(1) }
            val time = parts.getOrNull(2)?.toLongOrNull() ?: 0
            val status = HotspotStatus(state ?: HotspotState.UNKNOWN, time, parts.getOrNull(3).orEmpty())
            return when {
                state == HotspotState.CLEANUP_FAILED -> status
                state == HotspotState.STOPPING && now - time in 0..12000 -> status
                !enabled -> HotspotStatus(HotspotState.OFF)
                !vpn -> HotspotStatus(HotspotState.VPN)
                parts.first() != session || state == null -> HotspotStatus(HotspotState.START)
                state != HotspotState.ERROR && now - time !in 0..45000 -> status.copy(state = HotspotState.UNKNOWN)
                else -> status
            }
        }
    }
}
