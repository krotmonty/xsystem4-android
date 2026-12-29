package io.github.kichikuou.xsystem4.sync

import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.io.File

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
