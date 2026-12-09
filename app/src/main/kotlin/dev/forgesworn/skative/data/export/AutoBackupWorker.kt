package dev.forgesworn.skative.data.export

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.flow.first

/**
 * WorkManager's own adapter around [AutoBackupRunner] (decisions-v0.2 §35
 * session 4): read the rider's settings, build the one [BackupTarget] this
 * build knows ([SafFolderTarget]), run the backup, and write the result back
 * to [AutoBackupPreferences]. [AutoBackupScheduler.runNow] enqueues this same
 * worker for "Back up now"; there is one code path either way.
 *
 * Deliberately thin: everything that decides success, skip and failure is
 * [AutoBackupRunner]'s, which is what [dev.forgesworn.skative.data.export
 * .AutoBackupRunnerTest] exercises directly, with a fake [BackupTarget] and
 * no WorkManager involved at all.
 */
class AutoBackupWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = SkativeContainer.get(applicationContext)
        val owner = inputData.getString("rider") ?: return Result.success()
        if (container.storage.owner != owner) return Result.success()
        val prefs = container.autoBackupPreferences

        // Both a defensive check -- the schedule should already be cancelled
        // the moment either goes missing (see AutoBackupScheduler) -- and the
        // one place "Back up now" from a screen that raced the toggle off
        // is quietly a no-op rather than a stray write.
        if (!prefs.enabled.first()) return Result.success()
        val folderUri = prefs.folderUri.first()?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: return Result.success()

        // Whose scrapbook this is, as a pubkey; never a key (§45).
        val identity = container.signers.activePubkey.value?.let { BackupIdentity(it) }
        val enabledSports = container.onboardingPreferences.enabledSports.first().map { it.id }.toSet()

        val runner = AutoBackupRunner(container.database, container.mediaStorage, owner)
        val target = SafFolderTarget(applicationContext, folderUri)
        val now = System.currentTimeMillis()

        return when (
            val outcome = runner.run(
                target = target,
                enabledSports = enabledSports,
                identity = identity,
                lastFingerprint = prefs.lastFingerprint.first(),
                lastBackupFileName = prefs.lastBackupFileName.first(),
                lastBackupIncludedIdentity = prefs.lastBackupIncludedIdentity.first(),
                now = now,
            )
        ) {
            is AutoBackupRunner.Outcome.Success -> {
                prefs.recordSuccess(
                    at = now,
                    fileName = outcome.fileName,
                    folderName = outcome.targetLabel,
                    fingerprint = outcome.fingerprint,
                    includedIdentity = outcome.includedIdentity,
                )
                Result.success()
            }
            is AutoBackupRunner.Outcome.Skipped -> {
                prefs.recordSkipped(now)
                Result.success()
            }
            is AutoBackupRunner.Outcome.Failed -> {
                prefs.recordFailure(now, outcome.message)
                // Not Result.retry(): WorkManager will try again on its own
                // schedule regardless, and a lost SAF permission or a full
                // folder does not fix itself by trying again in ten minutes.
                Result.failure()
            }
        }
    }
}
