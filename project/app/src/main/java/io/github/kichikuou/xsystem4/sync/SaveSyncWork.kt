package io.github.kichikuou.xsystem4.sync

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

internal enum class SyncRunResult {
    SUCCESS,
    RETRY,
    FAILURE
}

object SaveSyncCoordinator {
    const val ACTION_REQUEST_SAVE_SYNC = "io.github.kichikuou.xsystem4.ACTION_REQUEST_SAVE_SYNC"
    const val ACTION_SYNC_STATUS_CHANGED = "io.github.kichikuou.xsystem4.ACTION_SYNC_STATUS_CHANGED"

    const val EXTRA_GAME_NAME = "sync_game_name"
    const val EXTRA_SAVE_DIR = "sync_save_dir"
    const val EXTRA_REASON = "sync_reason"
    const val EXTRA_GAME_KEY = "sync_game_key"
    const val EXTRA_CONFLICT_COUNT = "sync_conflict_count"
    const val SYNC_WORK_TAG = "xsystem4_save_sync"

    private const val TAG = "SaveSyncCoordinator"
    private val gameLocks = ConcurrentHashMap<String, ReentrantLock>()

    /** API-21-safe replacement for ConcurrentHashMap.getOrPut (Java 8 computeIfAbsent). */
    private fun lockFor(gameKey: String): ReentrantLock {
        while (true) {
            gameLocks[gameKey]?.let { return it }
            val created = ReentrantLock()
            val existing = gameLocks.putIfAbsent(gameKey, created)
            if (existing == null) return created
            return existing
        }
    }

    /**
     * Safe to invoke from the `:game` process (which calls `Process.killProcess` in `onDestroy()`).
     * Never initializes `WorkManager` in `:game`; routes via an explicit unexported broadcast
     * to [SaveSyncTriggerReceiver] in the main process.
     */
    fun requestSyncFromAnyProcess(
        context: Context,
        gameName: String,
        saveDirPath: String,
        reason: String
    ): Boolean {
        val gameKey = try {
            SaveSyncRules.sanitizeGameKey(gameName)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val intent = Intent(ACTION_REQUEST_SAVE_SYNC).apply {
            component = ComponentName(context.packageName, SaveSyncTriggerReceiver::class.java.name)
            setPackage(context.packageName)
            putExtra(EXTRA_GAME_NAME, gameName)
            putExtra(EXTRA_GAME_KEY, gameKey)
            putExtra(EXTRA_SAVE_DIR, saveDirPath)
            putExtra(EXTRA_REASON, reason)
        }
        return try {
            context.applicationContext.sendBroadcast(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to dispatch save-sync broadcast ($reason): ${t.javaClass.simpleName}")
            false
        }
    }

    /** Must only be called in the main process (`LauncherActivity` / `SaveSyncTriggerReceiver`). */
    fun enqueueSyncInMainProcess(
        context: Context,
        gameName: String,
        saveDirPath: String,
        reason: String
    ) {
        val appContext = context.applicationContext
        val prefs = SyncPreferencesStore(appContext)
        if (!prefs.isSignedIn()) return

        val gameKey = try {
            SaveSyncRules.sanitizeGameKey(gameName)
        } catch (_: IllegalArgumentException) {
            return
        }

        val current = prefs.getGameStatus(gameKey)
        if (current.badge != SyncBadge.CONFLICT_BACKED_UP) {
            prefs.setGameStatus(gameKey, SyncBadge.PENDING, "Queued ($reason)")
            notifyStatusChanged(appContext, gameKey, conflictCount = 0)
        }

        val input = Data.Builder()
            .putString(EXTRA_GAME_NAME, gameName)
            .putString(EXTRA_SAVE_DIR, saveDirPath)
            .putString(EXTRA_REASON, reason)
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<SaveSyncWorker>()
            .setInputData(input)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(SYNC_WORK_TAG)
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            "save_sync_$gameKey",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    /**
     * Bounded pull-only pre-launch check in the main process before starting `XSystem4Activity`.
     * Never writes to Drive during the bounded wait so a timeout can never leave partial uploads;
     * a commit gate guarantees a timed-out IO thread cannot overwrite [saveDir] after this returns.
     */
    suspend fun runBoundedPreLaunchPull(
        context: Context,
        gameName: String,
        saveDir: File,
        timeoutMs: Long = 4000L
    ): Boolean {
        val appContext = context.applicationContext
        val prefs = SyncPreferencesStore(appContext)
        if (!prefs.isSignedIn()) return false

        val gameKey = try {
            SaveSyncRules.sanitizeGameKey(gameName)
        } catch (_: IllegalArgumentException) {
            return false
        }

        val cancelled = AtomicBoolean(false)
        val commitGate = Any()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        val cancelCheck: () -> Boolean = {
            cancelled.get() || System.nanoTime() >= deadlineNanos
        }

        val result = try {
            withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) {
                    runSyncForGame(
                        context = appContext,
                        prefs = prefs,
                        gameName = gameName,
                        gameKey = gameKey,
                        saveDir = saveDir,
                        pullOnly = true,
                        lockWaitMs = timeoutMs,
                        shouldCancel = cancelCheck,
                        commitGate = commitGate
                    )
                }
            }
        } finally {
            // Synchronize on the exact commitGate that wraps SaveSyncEngine.pullUnit's rename
            // loop so a timed-out IO thread can never mutate saveDir after this returns.
            synchronized(commitGate) {
                cancelled.set(true)
            }
        }
        if (result == null || result == SyncRunResult.RETRY) {
            enqueueSyncInMainProcess(appContext, gameName, saveDir.path, "prelaunch_followup")
            return false
        }
        return result == SyncRunResult.SUCCESS
    }

    internal fun runSyncForGame(
        context: Context,
        prefs: SyncPreferencesStore,
        gameName: String,
        gameKey: String,
        saveDir: File,
        pullOnly: Boolean,
        lockWaitMs: Long = 30_000L,
        shouldCancel: () -> Boolean = { false },
        commitGate: Any? = null
    ): SyncRunResult {
        if (shouldCancel()) throw CancellationException("Save sync cancelled")
        val lock = lockFor(gameKey)
        val acquired = try {
            lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return SyncRunResult.RETRY
        }
        if (!acquired) return SyncRunResult.RETRY

        return try {
            val auth = DriveAuthManager(prefs)
            if (!auth.isSignedIn()) {
                prefs.setGameStatus(gameKey, SyncBadge.NOT_CONNECTED, "Drive not connected")
                notifyStatusChanged(context, gameKey, conflictCount = 0)
                return SyncRunResult.FAILURE
            }
            val remote = DriveRestSaveStore(
                auth = auth,
                devFolderId = prefs.getDevFolderId(),
                connectTimeoutMs = if (pullOnly) {
                    DriveRestSaveStore.PRELAUNCH_CONNECT_TIMEOUT_MS
                } else {
                    DriveRestSaveStore.DEFAULT_CONNECT_TIMEOUT_MS
                },
                readTimeoutMs = if (pullOnly) {
                    DriveRestSaveStore.PRELAUNCH_READ_TIMEOUT_MS
                } else {
                    DriveRestSaveStore.DEFAULT_READ_TIMEOUT_MS
                },
                shouldCancel = shouldCancel
            )
            val engine = SaveSyncEngine(
                remote = remote,
                deviceId = prefs.getDeviceName(),
                extraExcludes = prefs.getExtraExcludes()
            )
            val outcome = engine.syncGame(
                gameName,
                saveDir,
                pullOnly = pullOnly,
                shouldCancel = shouldCancel,
                commitGate = commitGate
            )
            val badge = when {
                outcome.conflicts.isNotEmpty() -> SyncBadge.CONFLICT_BACKED_UP
                outcome.deferred.isNotEmpty() -> SyncBadge.PENDING
                else -> SyncBadge.SYNCED
            }
            val summary = buildString {
                append("↑${outcome.pushed.size} ↓${outcome.pulled.size}")
                if (outcome.conflicts.isNotEmpty()) append(" ⚠${outcome.conflicts.size} backed up")
                if (outcome.deferred.isNotEmpty()) append(" ⏳${outcome.deferred.size} pending")
            }
            prefs.setGameStatus(gameKey, badge, summary)
            notifyStatusChanged(context, gameKey, conflictCount = outcome.conflicts.size)
            if (outcome.deferred.isNotEmpty()) SyncRunResult.RETRY else SyncRunResult.SUCCESS
        } catch (e: DriveAuthRequiredException) {
            prefs.setGameStatus(gameKey, SyncBadge.NOT_CONNECTED, e.message ?: "Sign-in required")
            notifyStatusChanged(context, gameKey, conflictCount = 0)
            SyncRunResult.FAILURE
        } catch (e: IOException) {
            Log.w(TAG, "Drive sync transient I/O error for $gameKey: ${e.message}")
            prefs.setGameStatus(gameKey, SyncBadge.OFFLINE, "Offline — queued retry")
            notifyStatusChanged(context, gameKey, conflictCount = 0)
            SyncRunResult.RETRY
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Drive sync error for $gameKey", t)
            prefs.setGameStatus(gameKey, SyncBadge.ERROR, t.message ?: t.javaClass.simpleName)
            notifyStatusChanged(context, gameKey, conflictCount = 0)
            SyncRunResult.FAILURE
        } finally {
            lock.unlock()
        }
    }

    fun notifyStatusChanged(context: Context, gameKey: String, conflictCount: Int = 0) {
        val intent = Intent(ACTION_SYNC_STATUS_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_GAME_KEY, gameKey)
            putExtra(EXTRA_CONFLICT_COUNT, conflictCount)
        }
        try {
            context.applicationContext.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }
}

class SaveSyncTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != SaveSyncCoordinator.ACTION_REQUEST_SAVE_SYNC) return
        val gameName = intent.getStringExtra(SaveSyncCoordinator.EXTRA_GAME_NAME) ?: return
        val saveDir = intent.getStringExtra(SaveSyncCoordinator.EXTRA_SAVE_DIR) ?: return
        val reason = intent.getStringExtra(SaveSyncCoordinator.EXTRA_REASON) ?: "trigger"
        SaveSyncCoordinator.enqueueSyncInMainProcess(context, gameName, saveDir, reason)
    }
}

class SaveSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val gameName = inputData.getString(SaveSyncCoordinator.EXTRA_GAME_NAME)
            ?: return@withContext Result.failure()
        val saveDirPath = inputData.getString(SaveSyncCoordinator.EXTRA_SAVE_DIR)
            ?: return@withContext Result.failure()
        val prefs = SyncPreferencesStore(applicationContext)
        if (!prefs.isSignedIn()) {
            val gameKey = try {
                SaveSyncRules.sanitizeGameKey(gameName)
            } catch (_: IllegalArgumentException) {
                return@withContext Result.failure()
            }
            prefs.setGameStatus(gameKey, SyncBadge.NOT_CONNECTED, "Drive not connected")
            SaveSyncCoordinator.notifyStatusChanged(applicationContext, gameKey, conflictCount = 0)
            return@withContext Result.failure()
        }

        val gameKey = try {
            SaveSyncRules.sanitizeGameKey(gameName)
        } catch (_: IllegalArgumentException) {
            return@withContext Result.failure()
        }

        val workerContext = currentCoroutineContext()
        when (
            SaveSyncCoordinator.runSyncForGame(
                context = applicationContext,
                prefs = prefs,
                gameName = gameName,
                gameKey = gameKey,
                saveDir = File(saveDirPath),
                pullOnly = false,
                shouldCancel = { isStopped || !workerContext.isActive }
            )
        ) {
            SyncRunResult.SUCCESS -> Result.success()
            SyncRunResult.RETRY -> if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            SyncRunResult.FAILURE -> Result.failure()
        }
    }

    companion object {
        private const val MAX_RETRIES = 5
    }
}
