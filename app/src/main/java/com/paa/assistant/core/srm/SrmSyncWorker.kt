package com.paa.assistant.core.srm

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** Every hour: refresh timetable, attendance, marks and exams from SRM Academia (no-op until the owner signs in). */
class SrmSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (StudentPortal.hasCookie()) runCatching { StudentPortal.sync(applicationContext) }   // only while the portal session lasts
        if (!Srm.signedIn() && Srm.data(applicationContext) == null) return Result.success()
        val r = when (Srm.sync(applicationContext)) {
            is Srm.Result.Failed -> if (runAttemptCount < 2) Result.retry() else Result.success()
            else -> Result.success()
        }
        runCatching { LectureSilencer.reschedule(applicationContext) }   // re-arm today's lecture-DND boundaries from the fresh timetable
        return r
    }
}
