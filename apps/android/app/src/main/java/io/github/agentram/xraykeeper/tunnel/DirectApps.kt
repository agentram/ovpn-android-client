package io.github.agentram.xraykeeper.tunnel

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Collator

/** An app on this phone. Android knows apps by [uid], so apps that share one go around the VPN together. */
internal data class InstalledApp(val name: String, val label: String, val uid: Int)

/** The apps that go around the VPN. The list stays in the storage of the app: no report or log has it. */
internal class DirectApps(private val context: Context) {
    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(settings.getStringSet(KEY, null).orEmpty().toSet())
    val chosen = mutable.asStateFlow()

    @Synchronized
    fun choose(names: Set<String>, direct: Boolean) {
        val next = if (direct) chosen.value + names else chosen.value - names
        settings.edit { putStringSet(KEY, next) }
        mutable.value = next
    }

    /** The chosen apps that are on the phone, with their user IDs. This app itself always uses the VPN. */
    fun installedUids(): Map<String, Int> = (chosen.value - context.packageName).mapNotNull { name ->
        try {
            name to context.packageManager.getApplicationInfo(name, 0).uid
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }.toMap()

    /** Every other app with an icon in the launcher; Android shows only these without a broad permission. */
    fun installed(): List<InstalledApp> {
        val manager = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = manager.queryIntentActivities(launcher, 0).map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }.filter { it.packageName != context.packageName }
            .map { InstalledApp(it.packageName, it.loadLabel(manager).toString(), it.uid) }
        return apps.inOrder(chosen.value)
    }

    private companion object {
        const val KEY = "apps_without_vpn"
    }
}

/** Chosen apps first, then by name in the order of the phone's language. */
internal fun List<InstalledApp>.inOrder(chosen: Set<String>): List<InstalledApp> {
    val names = Collator.getInstance()
    return sortedWith(compareBy<InstalledApp> { it.name !in chosen }.thenBy(names) { it.label }.thenBy { it.name })
}

internal fun List<InstalledApp>.matching(query: String): List<InstalledApp> {
    val text = query.trim()
    return filter { it.label.contains(text, ignoreCase = true) || it.name.contains(text, ignoreCase = true) }
}

/** What one switch changes: [app] and the apps that Android cannot tell from it. */
internal fun List<InstalledApp>.sharing(app: InstalledApp): Set<String> =
    filter { it.uid == app.uid }.mapTo(mutableSetOf(app.name)) { it.name }

/** Leaves the apps out of a new VPN interface. [exclude] is false for an app that is gone; it never stops a connection. */
internal fun excluded(apps: Map<String, Int>, exclude: (String) -> Boolean): Map<String, Int> = apps.filterKeys(exclude)

/**
 * Whether the running VPN still treats an app in the old way. [applied] is what its interface was built
 * with, null without a VPN; [installed] are the chosen apps on the phone now. An app that was removed needs nothing.
 */
internal fun needsReconnect(applied: Map<String, Int>?, chosen: Set<String>, installed: Map<String, Int>): Boolean =
    applied != null && (installed.any { (name, uid) -> applied[name] != uid } || applied.keys.any { it !in chosen })
