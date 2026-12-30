package com.daydreamin.app.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.daydreamin.app.AppGraph
import com.daydreamin.app.MainActivity
import com.daydreamin.app.R
import com.daydreamin.app.data.download.DownloadStatus
import com.daydreamin.app.data.download.Downloads
import com.daydreamin.app.data.download.SmartDownloads
import com.daydreamin.app.data.recommend.NewReleases
import com.daydreamin.app.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What the app does by itself about once a day, open or not: looks for new releases, and on Wi-Fi
 * renews the smart downloads. Android picks the moment, to suit the battery.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DailyJob : JobService() {
    private val running = HashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        running[params.jobId] = AppGraph.appScope.launch {
            try {
                if (params.jobId == RELEASES) NewReleases.checkIfDue()
                else {
                    SmartDownloads.renewIfDue()
                    delay(5_000) // (they're queued a moment after they're chosen)
                    // Stay up until they're in; Android allows a job about ten minutes. What's left carries on next time.
                    withTimeoutOrNull(9 * 60_000L) { Downloads.items.first { all -> all.values.none { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING } } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("DailyJob", "job ${params.jobId} failed", e)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { running.remove(params.jobId)?.cancel(); return false }

    companion object {
        private const val RELEASES = 71
        private const val SMART = 72
        private const val CHANNEL = "releases"
        private const val DAY = 24 * 60 * 60_000L

        fun schedule(context: Context) {
            NewReleases.notify = { title, text -> show(context.applicationContext, title, text) }
            val jobs = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val waiting = jobs.allPendingJobs.map { it.id }
            fun plan(id: Int, network: Int) {
                // (Asking again would start the day over, so an app opened daily would never get there.)
                if (id in waiting) return
                val job = JobInfo.Builder(id, ComponentName(context, DailyJob::class.java)).setRequiredNetworkType(network).setPeriodic(DAY).setPersisted(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) job.setRequiresBatteryNotLow(true)
                runCatching { jobs.schedule(job.build()) }.onFailure { Log.w("DailyJob", "couldn't schedule", it) }
            }
            plan(RELEASES, JobInfo.NETWORK_TYPE_ANY)
            plan(SMART, JobInfo.NETWORK_TYPE_UNMETERED)
        }

        private fun show(context: Context, title: String, text: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(CHANNEL, "New releases", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "New music from artists you play a lot" },
                )
            }
            val open = PendingIntent.getActivity(context, CHANNEL.hashCode(), Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_music).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build()
            // (Notifications turned off: nothing to show it with, and that's their choice.)
            try { NotificationManagerCompat.from(context).notify(3001, n) } catch (e: SecurityException) { Log.d("DailyJob", "notifications are off") }
        }
    }
}
