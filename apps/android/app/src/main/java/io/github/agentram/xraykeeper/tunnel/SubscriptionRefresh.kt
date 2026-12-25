package io.github.agentram.xraykeeper.tunnel

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import io.github.agentram.xraykeeper.androidbridge.Androidbridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val REFRESH_JOB = 62
private const val FOREGROUND_INTERVAL = 15 * 60 * 1000L
private const val BACKGROUND_INTERVAL = 6 * 60 * 60 * 1000L

internal class SubscriptionRefresh(private val context: Context) {
    private val store get() = context.profiles
    private val lock = Mutex()
    private val direct = SubscriptionClient()

    suspend fun client(): SubscriptionClient {
        val state = TunnelRuntime.state.value
        if (state.profileId == null) return direct
        if (state.vpnInterface.isEmpty()) throw TunnelIssue("subscription_network")
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val vpn = vpnNetwork(cm, state.vpnInterface) ?: throw TunnelIssue("subscription_network")
        return SubscriptionClient(vpnHttpBuilder(vpn).build())
    }

    suspend fun refresh(source: Subscription): Unit = lock.withLock {
        update(source)
    }

    suspend fun refreshDue() = lock.withLock {
        val sources = store.load().subscriptions.filter {
            !it.disabled && System.currentTimeMillis() - maxOf(it.attemptedAt, it.updatedAt) >= FOREGROUND_INTERVAL
        }
        for (source in sources) {
            try {
                update(source)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A background failure preserves the last usable list.
            }
        }
    }

    fun schedule() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (store.load().subscriptions.none { !it.disabled }) {
            scheduler.cancel(REFRESH_JOB)
        } else if (scheduler.getPendingJob(REFRESH_JOB) == null) {
            scheduler.schedule(JobInfo.Builder(REFRESH_JOB, ComponentName(context, SubscriptionRefreshJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(BACKGROUND_INTERVAL)
                .build())
        }
    }

    private suspend fun update(source: Subscription) {
        val attempted = System.currentTimeMillis()
        try {
            val url = subscriptionUrl(source.url) ?: throw TunnelIssue("invalid_url")
            val download = client().download(url)
            if (download.text == null && (download.access?.state == ACCESS_EXPIRED || download.access?.state == ACCESS_QUOTA)) {
                store.update { it.noteAccess(source, download) }
                return
            }
            val preview = download.text?.let { decodePreview(Androidbridge.inspect(it), source.url) }
            if (preview != null && preview.compatible.isEmpty()) {
                store.update { it.noteRejected(source, preview.rejected) }
                throw TunnelIssue("no_compatible")
            }
            val rows = preview?.compatible.orEmpty()
            store.update { it.replace(source, rows, download, rejected = preview?.rejected.orEmpty()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val issue = (e as? TunnelIssue)?.code ?: "unknown"
            if (issue == "subscription_disabled") {
                store.update { it.replace(source, emptyList(), SubscriptionDownload(null, null, null,
                    attempted), disabled = true, rejected = emptyList()).noteRefreshFailure(source, attempted, issue) }
                schedule()
            } else {
                // Preserve the profiles and their last successful update time.
                store.update { it.noteRefreshFailure(source, attempted, issue) }
            }
            throw e
        }
    }
}

class SubscriptionRefreshJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        task = scope.launch {
            try {
                (application as TunnelApp).subscriptionRefresh.refreshDue()
            } finally {
                if (coroutineContext[Job]?.isActive == true) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
