package io.github.kichikuou.xsystem4.sync

import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.io.File

/** Pure-JVM coalescing policy for non-urgent pause/stop flush requests. */
internal object SaveFolderFlushCoalescer {
    const val COALESCE_WINDOW_MS = 1500L

    fun isUrgent(reason: String): Boolean =
        reason == "on_destroy" || reason == "manual_overlay"

    fun shouldCoalesce(
        reason: String,
        nowMs: Long,
        lastNonUrgentFlushMs: Long,
        windowMs: Long = COALESCE_WINDOW_MS
    ): Boolean = !isUrgent(reason) && nowMs - lastNonUrgentFlushMs < windowMs
}

/**
 * Watches the active game's `SaveData` folder inside `:game` and signals the main process
 * after a debounce window so `WorkManager` uploads changes safely even if `:game` is killed.
 */
class SaveFolderObserver(
    private val context: Context,
    private val gameName: String,
    private val saveDir: File,
    private val debounceMs: Long = 3000L
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var observer: FileObserver? = null
    private var lastNonUrgentFlushMs = Long.MIN_VALUE
    private val pendingTrigger = Runnable {
        SaveSyncCoordinator.requestSyncFromAnyProcess(
            context = context,
            gameName = gameName,
            saveDirPath = saveDir.path,
            reason = "file_observer"
        )
    }

    fun start() {
        stop()
        if (!saveDir.exists()) {
            saveDir.mkdirs()
        }
        if (!saveDir.isDirectory) return

        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE
        observer = createObserver(saveDir, mask).also { it.startWatching() }
    }

    fun stop() {
        mainHandler.removeCallbacks(pendingTrigger)
        observer?.stopWatching()
        observer = null
    }

    fun flushNow(reason: String) {
        val now = System.currentTimeMillis()
        if (SaveFolderFlushCoalescer.shouldCoalesce(reason, now, lastNonUrgentFlushMs)) return
        if (!SaveFolderFlushCoalescer.isUrgent(reason)) {
            lastNonUrgentFlushMs = now
        }
        mainHandler.removeCallbacks(pendingTrigger)
        SaveSyncCoordinator.requestSyncFromAnyProcess(
            context = context,
            gameName = gameName,
            saveDirPath = saveDir.path,
            reason = reason
        )
    }

    private fun onFileChanged(relativePath: String?) {
        val name = relativePath ?: return
        if (!SaveSyncRules.isEligibleFilename(name)) return
        mainHandler.removeCallbacks(pendingTrigger)
        mainHandler.postDelayed(pendingTrigger, debounceMs)
    }

    @Suppress("DEPRECATION")
    private fun createObserver(dir: File, mask: Int): FileObserver {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    onFileChanged(path)
                }
            }
        } else {
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    onFileChanged(path)
                }
            }
        }
    }
}
