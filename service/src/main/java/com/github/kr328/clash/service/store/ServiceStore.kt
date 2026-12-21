package com.github.kr328.clash.service.store

import android.content.Context
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.model.AccessControlMode
import java.util.*

class ServiceStore(context: Context) {
    private val store = Store(
        PreferenceProvider
            .createSharedPreferencesFromContext(context)
            .asStoreProvider()
    )

    var activeProfile: UUID? by store.typedString(
        key = "active_profile",
        from = { if (it.isBlank()) null else UUID.fromString(it) },
        to = { it?.toString() ?: "" }
    )

    var bypassPrivateNetwork: Boolean by store.boolean(
        key = "bypass_private_network",
        defaultValue = true
    )

    var accessControlMode: AccessControlMode by store.enum(
        key = "access_control_mode",
        defaultValue = AccessControlMode.AcceptAll,
        values = AccessControlMode.values()
    )

    var accessControlPackages by store.stringSet(
        key = "access_control_packages",
        defaultValue = emptySet()
    )

    var dnsHijacking by store.boolean(
        key = "dns_hijacking",
        defaultValue = true
    )

    var systemProxy by store.boolean(
        key = "system_proxy",
        defaultValue = true
    )

    var allowBypass by store.boolean(
        key = "allow_bypass",
        defaultValue = true
    )

    var allowIpv6 by store.boolean(
        key = "allow_ipv6",
        defaultValue = false
    )

    private var shareEnabled by store.boolean(key = "hotspot_sharing", defaultValue = false)

    private var request by store.string(key = "hotspot_request", defaultValue = "")
    var hotspotSharing: Boolean
        get() = shareEnabled
        set(value) {
            shareEnabled = value
            request = UUID.randomUUID().toString()
        }
    var hotspotSession by store.string(key = "hotspot_session", defaultValue = "")
    val hotspotRequest get() = "$request:$hotspotInterface:$shareEnabled"

    fun hotspotStatus(vpn: Boolean = true) = HotspotStatus.read(
        hotspotSharingStatus, "$hotspotRequest:$hotspotSession", hotspotSharing, vpn, System.currentTimeMillis()
    )

    var hotspotInterface by store.string(key = "hotspot_interface", defaultValue = "")

    var hotspotSharingStatus by store.string(key = "hotspot_sharing_status", defaultValue = "")

    var tunStackMode by store.string(
        key = "tun_stack_mode",
        defaultValue = "mips"
    )

    var dynamicNotification by store.boolean(
        key = "dynamic_notification",
        defaultValue = true
    )
}
