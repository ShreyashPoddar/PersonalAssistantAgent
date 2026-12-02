package com.paa.assistant

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.paa.assistant.workers.EveningRetrospectiveWorker
import com.paa.assistant.workers.MorningBriefingWorker
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * PAA Application class.
 * Bootstraps Hilt dependency injection and WorkManager with Hilt integration.
 * Schedules proactive morning briefing and evening retrospective jobs.
 */
@HiltAndroidApp
class PAAApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        com.paa.assistant.services.DetectionLog.init(this)
        com.paa.assistant.core.profile.UserProfile.init(this)
        scheduleProactiveJobs()
        // "Oyee PA" on the owner's own calls (needs phone powers; does nothing without them)
        runCatching { callCompanion.watch() }
        // Keep 90 days of the action audit log
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { auditDao.deleteOlderThan(System.currentTimeMillis() - 90L * 24 * 60 * 60 * 1000) }
            runCatching { com.paa.assistant.core.agent.AutoReplyRules.sync(contactRuleDao, com.paa.assistant.core.profile.UserProfile.autoReplyContacts) }
            runCatching { taskRepository.backfillOrigins() }
            // Phone powers after a restart: Wireless debugging → PAA's helper → accessibility (the tile does the same)
            runCatching {
                val ctx = this@PAAApplication
                if (com.paa.assistant.core.shell.PhonePowers.isPaired(ctx) && !com.paa.assistant.core.shell.PhonePowers.helperAlive(ctx))
                    com.paa.assistant.core.shell.PhonePowers.bringUp(ctx)
            }
        }
        // Re-apply current alarm rules (e.g. the 7 AM–7 PM ringing window) to all pending tasks
        WorkManager.getInstance(this).enqueueUniqueWork(
            "paa_reschedule_alarms",
            androidx.work.ExistingWorkPolicy.KEEP,
            androidx.work.OneTimeWorkRequestBuilder<com.paa.assistant.workers.RescheduleAlarmsWorker>().build()
        )
    }

    @Inject
    lateinit var callCompanion: com.paa.assistant.core.skills.CallCompanion

    @Inject
    lateinit var taskRepository: com.paa.assistant.data.repository.TaskRepository

    @Inject
    lateinit var auditDao: com.paa.assistant.data.db.AuditDao

    @Inject
    lateinit var contactRuleDao: com.paa.assistant.data.db.ContactRuleDao

    @Inject
    lateinit var localLlm: com.paa.assistant.core.ai.LocalLlm

    /** Free the ~3 GB model before Android starts killing apps (it killed PAA for LOW_MEMORY before). */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) localLlm.releaseIfIdle()
    }

    private fun scheduleProactiveJobs() {
        val workManager = WorkManager.getInstance(this)

        val morningDelay = calculateInitialDelay(7, 0)
        val morningWork = PeriodicWorkRequestBuilder<MorningBriefingWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(morningDelay, TimeUnit.MILLISECONDS)
            .build()
        workManager.enqueueUniquePeriodicWork(
            "paa_morning_briefing",
            ExistingPeriodicWorkPolicy.UPDATE,
            morningWork
        )

        // Nudges for overdue chat tasks (the worker itself stays quiet outside 07:00–19:00)
        workManager.enqueueUniquePeriodicWork(
            "paa_followups",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<com.paa.assistant.workers.FollowUpWorker>(2, TimeUnit.HOURS).build()
        )

        // The owner's "Me" profile: new chat lines + screen text → the laptop's model (docs/ME_PROFILE.md)
        workManager.enqueueUniquePeriodicWork(
            "paa_me_profile",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<com.paa.assistant.workers.MeProfileWorker>(6, TimeUnit.HOURS).build()
        )

        // SRM Academia: timetable, attendance, marks, exams (no-op until the owner signs in on the College page)
        workManager.enqueueUniquePeriodicWork(
            "paa_srm_sync",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<com.paa.assistant.core.srm.SrmSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
        )

        // New bank statement PDFs in the owner's chosen folder → imported on the phone (no-op until a folder is picked)
        workManager.enqueueUniquePeriodicWork(
            "paa_statement_auto_import",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<com.paa.assistant.workers.StatementAutoImportWorker>(6, TimeUnit.HOURS).build()
        )

        val eveningDelay = calculateInitialDelay(21, 0)
        val eveningWork = PeriodicWorkRequestBuilder<EveningRetrospectiveWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(eveningDelay, TimeUnit.MILLISECONDS)
            .build()
        workManager.enqueueUniquePeriodicWork(
            "paa_evening_retrospective",
            ExistingPeriodicWorkPolicy.UPDATE,
            eveningWork
        )
    }

    private fun calculateInitialDelay(targetHour: Int, targetMinute: Int = 0): Long {
        val now = java.util.Calendar.getInstance()
        val target = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, targetHour)
            set(java.util.Calendar.MINUTE, targetMinute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        if (target.before(now)) {
            target.add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return target.timeInMillis - now.timeInMillis
    }
}
