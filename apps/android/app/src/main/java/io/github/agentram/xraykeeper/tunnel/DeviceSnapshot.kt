package io.github.agentram.xraykeeper.tunnel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyManager
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/** Public resolvers that may be named in a report. Other public addresses are not. */
private val KNOWN_RESOLVERS = mapOf(
    "1.1.1.1" to "Cloudflare", "1.0.0.1" to "Cloudflare", "2606:4700:4700::1111" to "Cloudflare",
    "2606:4700:4700::1001" to "Cloudflare", "8.8.8.8" to "Google", "8.8.4.4" to "Google",
    "2001:4860:4860::8888" to "Google", "2001:4860:4860::8844" to "Google", "9.9.9.9" to "Quad9",
    "149.112.112.112" to "Quad9", "2620:fe::fe" to "Quad9", "94.140.14.14" to "AdGuard",
    "94.140.15.15" to "AdGuard", "77.88.8.8" to "Yandex", "77.88.8.1" to "Yandex",
    "208.67.222.222" to "OpenDNS", "208.67.220.220" to "OpenDNS",
)

private val KNOWN_PRIVATE_DNS = setOf(
    "dns.google", "one.one.one.one", "1dot1dot1dot1.cloudflare-dns.com", "security.cloudflare-dns.com",
    "family.cloudflare-dns.com", "dns.quad9.net", "dns.adguard-dns.com", "dns.adguard.com",
    "family.adguard-dns.com", "common.dot.dns.yandex.net", "dns.mullvad.net",
)

/**
 * Describes a DNS server without exposing the user's own or carrier addresses:
 * private ranges and well-known public resolvers are kept, others are reduced
 * to their family.
 */
internal fun dnsServerLabel(address: InetAddress): String {
    val text = address.hostAddress?.substringBefore('%') ?: return "unknown"
    KNOWN_RESOLVERS[text]?.let { return "$text ($it)" }
    return when {
        address.isLoopbackAddress -> "loopback"
        address.isLinkLocalAddress -> "link-local ${if (address is Inet6Address) "IPv6" else "IPv4"}"
        address.isSiteLocalAddress -> text
        address is Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc -> "unique-local IPv6"
        address is Inet4Address && text.startsWith("100.") &&
            (text.split('.').getOrNull(1)?.toIntOrNull() ?: 0) in 64..127 -> "carrier-grade NAT IPv4"
        address is Inet4Address -> "other public IPv4"
        else -> "other public IPv6"
    }
}

internal fun privateDnsLabel(name: String?): String? = when {
    name == null -> null
    name.lowercase(Locale.ROOT) in KNOWN_PRIVATE_DNS -> name.lowercase(Locale.ROOT)
    else -> "custom"
}

internal fun networkTransport(caps: NetworkCapabilities?): String = when {
    caps == null -> "none"
    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
    caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
    else -> "other"
}

/** Link facts of one network. Interface addresses are reduced to the families present. */
internal fun linkJson(caps: NetworkCapabilities?, link: LinkProperties?): JSONObject {
    val addresses = link?.linkAddresses.orEmpty().map { it.address }
    val routes = link?.routes.orEmpty().filter { it.isDefaultRoute }
    return JSONObject()
        .put("transport", networkTransport(caps))
        .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        .put("captivePortal", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL))
        .put("metered", caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) })
        .put("roaming", caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) })
        .put("downstreamKbps", caps?.linkDownstreamBandwidthKbps?.takeIf { it > 0 })
        .put("upstreamKbps", caps?.linkUpstreamBandwidthKbps?.takeIf { it > 0 })
        .put("ipv4Address", addresses.any { it is Inet4Address })
        .put("ipv6GlobalAddress", addresses.any { it is Inet6Address && !it.isLinkLocalAddress && !it.isSiteLocalAddress &&
            (it.address[0].toInt() and 0xfe) != 0xfc })
        .put("ipv4DefaultRoute", routes.any { it.destination.address is Inet4Address })
        .put("ipv6DefaultRoute", routes.any { it.destination.address is Inet6Address })
        .put("mtu", link?.mtu?.takeIf { it in 68..65535 })
        .put("dnsServers", JSONArray(link?.dnsServers.orEmpty().take(8).map(::dnsServerLabel)))
        .put("privateDns", link?.let {
            JSONObject().put("active", it.isPrivateDnsActive)
                .put("mode", when {
                    it.privateDnsServerName != null -> "strict"
                    it.isPrivateDnsActive -> "opportunistic"
                    else -> "off_or_inactive"
                })
                .put("server", privateDnsLabel(it.privateDnsServerName))
        })
}

/** The physical network the VPN uses, or Android's default when no VPN is up. */
@Suppress("DEPRECATION") // getAllNetworks is the only API that lists non-default networks without a callback.
private fun underlyingNetwork(cm: ConnectivityManager): Network? {
    val candidates = cm.allNetworks.mapNotNull { network -> cm.getNetworkCapabilities(network)?.let { network to it } }
        .filter { (_, caps) ->
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    return candidates.maxWithOrNull(compareBy<Pair<Network, NetworkCapabilities>> {
        it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.thenBy {
        it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.second.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    })?.first
}

internal fun networkSnapshot(context: Context, ipv4Only: Boolean, vpnInterface: String): JSONObject {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val underlying = underlyingNetwork(cm)
    val caps = underlying?.let(cm::getNetworkCapabilities)
    @Suppress("DEPRECATION")
    val vpn = cm.allNetworks.firstOrNull { network ->
        vpnInterface.isNotEmpty() && cm.getLinkProperties(network)?.interfaceName == vpnInterface
    }
    val telephony = context.getSystemService(TelephonyManager::class.java)
    val carrier = if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
        runCatching { telephony?.networkOperatorName }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.take(40)
    } else null
    return JSONObject()
        .put("ipMode", if (ipv4Only) "ipv4_compatibility" else "ipv4_and_ipv6")
        .put("underlying", linkJson(caps, underlying?.let(cm::getLinkProperties)).put("carrier", carrier))
        .put("vpn", vpn?.let { linkJson(cm.getNetworkCapabilities(it), cm.getLinkProperties(it)) })
        .put("defaultIsVpn", cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
}

internal fun deviceSnapshot(context: Context): JSONObject {
    val power = context.getSystemService(PowerManager::class.java)
    val locales = context.resources.configuration.locales
    return JSONObject()
        .put("manufacturer", Build.MANUFACTURER.take(40))
        .put("model", Build.MODEL.take(60))
        .put("androidVersion", Build.VERSION.RELEASE.take(16))
        .put("androidApi", Build.VERSION.SDK_INT)
        .put("securityPatch", Build.VERSION.SECURITY_PATCH.take(16))
        .put("locale", if (locales.isEmpty) null else locales[0].toLanguageTag())
        .put("appLanguage", AppCompatDelegate.getApplicationLocales()[0]?.toLanguageTag() ?: "system")
        .put("powerSaver", power?.isPowerSaveMode)
        .put("batteryOptimizationExempt", power?.isIgnoringBatteryOptimizations(context.packageName))
        .put("vpnPermission", runCatching { VpnService.prepare(context) == null }.getOrNull())
        .put("alwaysOnVpn", TunnelRuntime.alwaysOn)
        .put("blockWithoutVpn", TunnelRuntime.lockdown)
}

internal fun appSnapshot(context: Context, appVersion: String, versionCode: Int, coreCommit: String, engine: String): JSONObject {
    val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    val installer = runCatching {
        if (Build.VERSION.SDK_INT >= 30) context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        else @Suppress("DEPRECATION") context.packageManager.getInstallerPackageName(context.packageName)
    }.getOrNull()
    return JSONObject()
        .put("appVersion", safeVersion(appVersion))
        .put("versionCode", versionCode.takeIf { it in 1..2_100_000_000 })
        .put("build", if (debuggable) "debug" else "release")
        .put("installSource", when (installer) {
            null -> "direct"
            "com.android.vending" -> "google_play"
            "com.android.packageinstaller", "com.google.android.packageinstaller" -> "package_installer"
            "com.android.shell" -> "adb"
            else -> "other"
        })
        .put("coreCommit", coreCommit.takeIf { it.matches(Regex("[0-9a-f]{40}")) })
        .put("engineVersion", safeVersion(engine))
}
