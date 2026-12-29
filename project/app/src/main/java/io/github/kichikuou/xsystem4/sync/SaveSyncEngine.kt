package io.github.kichikuou.xsystem4.sync

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.CancellationException

class SaveSyncEngine(
    private val remote: RemoteSaveStore,
    private val deviceId: String = "android",
    private val extraExcludes: Set<String> = emptySet()
) {
    /** Injectable rename hook for deterministic transactional-rollback tests. */
    internal var fileReplacer: (File, File) -> Boolean = { tmp, dst -> replaceFile(tmp, dst) }

    fun syncGame(
        gameName: String,
        localDir: File,
        pullOnly: Boolean = false,
        shouldCancel: () -> Boolean = { false },
        commitGate: Any? = null
    ): SyncOutcome {
        fun checkCancelled() {
            if (shouldCancel()) throw CancellationException("Save sync cancelled")
        }

        checkCancelled()
        val local = SaveSyncRules.validateSafeLocalDir(localDir)
        val gameKey = SaveSyncRules.sanitizeGameKey(gameName)
        if (!local.exists() && !local.mkdirs() && !local.isDirectory) {
            throw IOException("Cannot create local save directory: ${local.path}")
        }

        val deviceTag = SaveSyncRules.sanitizeDeviceTag(deviceId, "android")
        val pushed = mutableListOf<String>()
        val pulled = mutableListOf<String>()
        val conflicts = mutableListOf<String>()
        val deferred = mutableListOf<String>()
        val unchanged = mutableListOf<String>()

        val statePath = File(local, SaveSyncRules.STATE_FILENAME)
        val stateRaw = readTextOrNull(statePath)
        val baseFiles = (SaveSyncCodec.parseState(stateRaw)?.files ?: emptyMap())
            .filterKeys { SaveSyncRules.isEligibleFilename(it, extraExcludes) }
            .toMutableMap()

        checkCancelled()
        val (rawManifest, _) = remote.readManifestWithRevision(gameKey)
        val parsedManifest = SaveSyncCodec.parseManifest(rawManifest)
        if (rawManifest != null && parsedManifest == null) {
            // Do not clobber a temporarily unreadable or malformed remote manifest.
            return SyncOutcome(gameKey, pushed, pulled, conflicts, listOf(SaveSyncRules.MANIFEST_FILENAME), unchanged)
        }
        var manifestDirty = !pullOnly && rawManifest == null
        val remoteManifest = (parsedManifest?.files ?: emptyMap())
            .filterKeys { SaveSyncRules.isEligibleFilename(it, extraExcludes) }
            .toMutableMap()

        val localFiles = mutableMapOf<String, SaveFileEntry>()
        val localBytes = mutableMapOf<String, ByteArray>()
        val children = local.listFiles()?.sortedBy { it.name }.orEmpty()
        for (child in children) {
            if (!child.isFile || !SaveSyncRules.isEligibleFilename(child.name, extraExcludes)) continue
            val bytes = child.readBytes()
            localFiles[child.name] = SaveFileEntry(
                size = bytes.size.toLong(),
                sha256 = SaveSyncRules.sha256Hex(bytes),
                mtimeMs = child.lastModified(),
                group = SaveSyncRules.detectSlotGroup(child.name),
                device = null
            )
            localBytes[child.name] = bytes
        }

        // Case-insensitive filename collision guard: never mix or overwrite differently cased
        // siblings on case-insensitive filesystems; defer them safely.
        val collidedNames = (localFiles.keys + remoteManifest.keys)
            .groupBy { it.lowercase(Locale.ROOT) }
            .filterValues { it.size > 1 }
            .values.flatten().toSet()
        if (collidedNames.isNotEmpty()) {
            deferred.addAll(collidedNames.sorted())
            for (name in collidedNames) {
                localFiles.remove(name)
                localBytes.remove(name)
                remoteManifest.remove(name)
            }
        }

        val units = TreeMap<String, MutableList<String>>()
        for (name in (localFiles.keys + remoteManifest.keys).sorted()) {
            val group = SaveSyncRules.detectSlotGroup(name)
            val key = if (group != null) {
                "group:${group.lowercase(Locale.ROOT)}"
            } else {
                "file:${name.lowercase(Locale.ROOT)}"
            }
            units.getOrPut(key) { mutableListOf() }.add(name)
        }

        val gameActive = isGameActiveMarkerFresh(local)

        fun writeLocalBackup(filename: String, bytes: ByteArray) {
            atomicWriteLocal(File(File(local, SaveSyncRules.BACKUPS_DIRNAME), filename), bytes, null)
        }

        fun refreshBaseline(names: Collection<String>) {
            for (name in names) {
                val localMeta = localFiles[name] ?: continue
                baseFiles[name] = localMeta.copy(
                    device = baseFiles[name]?.device
                )
            }
        }

        /** stat1 -> readBytes -> stat2, retry once after 50ms; returns null if unstable. */
        fun readStableLocal(name: String, expected: SaveFileEntry): ByteArray? {
            val file = File(local, name)
            for (attempt in 0..1) {
                if (file.isFile) {
                    val len1 = file.length()
                    val mt1 = file.lastModified()
                    val bytes = try {
                        file.readBytes()
                    } catch (_: IOException) {
                        null
                    }
                    val len2 = file.length()
                    val mt2 = file.lastModified()
                    if (bytes != null &&
                        len1 == len2 && mt1 == mt2 &&
                        bytes.size.toLong() == len1 &&
                        len1 == expected.size && mt1 == expected.mtimeMs &&
                        SaveSyncRules.sha256Hex(bytes) == expected.sha256
                    ) {
                        return bytes
                    }
                }
                if (attempt == 0) {
                    try {
                        Thread.sleep(50L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
            return null
        }

        fun stableLocalUnit(names: Collection<String>): Map<String, ByteArray>? {
            val result = LinkedHashMap<String, ByteArray>()
            for (name in names.sorted()) {
                checkCancelled()
                val snap = localFiles[name] ?: return null
                val bytes = readStableLocal(name, snap) ?: return null
                result[name] = bytes
            }
            return result
        }

        fun pushUnit(
            names: List<String>,
            backupExisting: Boolean,
            stableBytes: Map<String, ByteArray>
        ) {
            checkCancelled()
            val ts = SaveSyncRules.utcStampNow()
            for (name in names) {
                checkCancelled()
                val lp = localFiles[name] ?: continue
                val data = stableBytes[name] ?: continue
                if (backupExisting) {
                    // 404 (null) safely skips backup; transient IOException propagates so the
                    // unit is aborted rather than overwriting an unbacked-up remote file.
                    val old = remote.downloadFile(gameKey, name)
                    if (old != null && !old.contentEquals(data)) {
                        checkCancelled()
                        remote.uploadBackup(gameKey, "pre-$ts-$name", old)
                    }
                }
                checkCancelled()
                remote.uploadFile(gameKey, name, data)
                val updated = SaveFileEntry(
                    size = lp.size,
                    sha256 = lp.sha256,
                    mtimeMs = lp.mtimeMs,
                    group = lp.group,
                    device = deviceTag
                )
                remoteManifest[name] = updated
                baseFiles[name] = updated
                pushed.add(name)
            }
        }

        data class OriginalLocal(val bytes: ByteArray?, val mtimeMs: Long)

        fun restoreOriginal(name: String, original: OriginalLocal) {
            val dst = File(local, name)
            val bytes = original.bytes
            if (bytes == null) {
                if (dst.exists() && !dst.delete()) {
                    throw IOException("Rollback could not delete newly created file ${dst.path}")
                }
                return
            }
            val tmp = File(local, ".${name}.${System.nanoTime()}.rollback.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    try {
                        out.fd.sync()
                    } catch (_: IOException) {
                    }
                }
                if (!replaceFile(tmp, dst)) {
                    throw IOException("Rollback could not atomically restore ${dst.path}")
                }
                dst.setLastModified(original.mtimeMs)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

        /**
         * Atomically commits a whole slot group: stage + fsync all sibling temps first,
         * then rename all. Any failure during commit rolls back every already-replaced file
         * to exact original bytes + lastModified (or deletes newly created files).
         * Returns false when local files changed since the snapshot (unit deferred).
         */
        fun pullUnit(
            names: List<String>,
            backupExisting: Boolean,
            downloaded: Map<String, ByteArray>
        ): Boolean {
            checkCancelled()
            // Re-stat existing local files immediately before staging (H8).
            for (name in names) {
                val snap = localFiles[name]
                val dst = File(local, name)
                if (snap != null) {
                    if (!dst.isFile || dst.length() != snap.size || dst.lastModified() != snap.mtimeMs) {
                        return false
                    }
                } else if (dst.exists()) {
                    return false
                }
            }

            checkCancelled()
            val ts = SaveSyncRules.utcStampNow()
            val originals = LinkedHashMap<String, OriginalLocal>()
            val staged = LinkedHashMap<String, File>()
            val replaced = LinkedHashMap<String, OriginalLocal>()
            try {
                // Stage every sibling temp and fsync BEFORE renaming ANY target.
                for (name in names) {
                    checkCancelled()
                    val data = downloaded[name] ?: continue
                    val dst = File(local, name)
                    originals[name] = if (dst.isFile) {
                        OriginalLocal(dst.readBytes(), dst.lastModified())
                    } else {
                        OriginalLocal(null, 0L)
                    }
                    val tmp = File(local, ".${name}.${System.nanoTime()}.tmp")
                    FileOutputStream(tmp).use { out ->
                        out.write(data)
                        try {
                            out.fd.sync()
                        } catch (_: IOException) {
                        }
                    }
                    staged[name] = tmp
                }

                if (backupExisting) {
                    for (name in names) {
                        checkCancelled()
                        val data = downloaded[name] ?: continue
                        val old = originals[name]?.bytes ?: continue
                        if (!old.contentEquals(data)) {
                            writeLocalBackup("pre-$ts-$name", old)
                        }
                    }
                }

                val commitBlock: () -> Unit = {
                    var commitFailure: Throwable? = null
                    for (name in names) {
                        val tmp = staged[name] ?: continue
                        val dst = File(local, name)
                        try {
                            // Gate check runs inside commitGate right before each local commit.
                            checkCancelled()
                            if (!fileReplacer(tmp, dst)) {
                                throw IOException("Cannot replace ${dst.path} from staged ${tmp.path}")
                            }
                        } catch (t: Throwable) {
                            commitFailure = t
                            break
                        }
                        replaced[name] = originals.getValue(name)
                        val rm = remoteManifest[name]
                        if (rm != null) {
                            try {
                                dst.setLastModified(rm.mtimeMs)
                            } catch (_: IOException) {
                            }
                        }
                    }

                    if (commitFailure != null) {
                        val rollbackErrors = mutableListOf<Throwable>()
                        for ((name, original) in replaced.entries.reversed()) {
                            try {
                                restoreOriginal(name, original)
                            } catch (rbErr: Throwable) {
                                rollbackErrors.add(rbErr)
                            }
                        }
                        if (commitFailure is CancellationException && rollbackErrors.isEmpty()) {
                            throw commitFailure
                        }
                        val ex = IOException(
                            "Transactional pull failed for unit ${names.joinToString(", ")}",
                            commitFailure
                        )
                        for (rbErr in rollbackErrors) {
                            ex.addSuppressed(rbErr)
                        }
                        throw ex
                    }
                }
                if (commitGate != null) {
                    synchronized(commitGate) { commitBlock() }
                } else {
                    commitBlock()
                }

                for (name in names) {
                    val rm = remoteManifest[name] ?: continue
                    baseFiles[name] = SaveFileEntry(
                        size = rm.size,
                        sha256 = rm.sha256,
                        mtimeMs = rm.mtimeMs,
                        group = rm.group,
                        device = rm.device
                    )
                    pulled.add(name)
                }
                return true
            } finally {
                for (tmp in staged.values) {
                    if (tmp.exists()) tmp.delete()
                }
            }
        }

        for (unitKey in units.keys) {
            checkCancelled()
            val names = units.getValue(unitKey).sorted()
            val localPresent = names.filter { it in localFiles }.associateWith { localFiles.getValue(it) }
            val remotePresent = names.filter { it in remoteManifest }.associateWith { remoteManifest.getValue(it) }

            // H7 self-heal: a file whose local bytes still match baseFiles but which vanished
            // from the remote manifest (lost to a stale concurrent manifest write) needs re-push.
            val missingRemoteBaseline = !pullOnly && localPresent.keys.any { name ->
                name !in remoteManifest &&
                    name in baseFiles &&
                    localPresent.getValue(name).sha256 == baseFiles.getValue(name).sha256
            }
            val localChanged = localPresent.keys.any { name ->
                name !in baseFiles || localPresent.getValue(name).sha256 != baseFiles.getValue(name).sha256
            } || missingRemoteBaseline
            val remoteChanged = remotePresent.keys.any { name ->
                name !in baseFiles || remotePresent.getValue(name).sha256 != baseFiles.getValue(name).sha256
            }

            val bothNames = (localPresent.keys + remotePresent.keys).sorted()
            if (bothNames.all { name ->
                    name in localPresent && name in remotePresent &&
                        localPresent.getValue(name).sha256 == remotePresent.getValue(name).sha256
                }
            ) {
                refreshBaseline(bothNames)
                unchanged.addAll(names)
                continue
            }

            // Partial-write guard: download and verify the whole unit before touching
            // any local file or baseline entry in this unit.
            val downloaded = LinkedHashMap<String, ByteArray>()
            if (remoteChanged) {
                var integrityOk = true
                for (name in remotePresent.keys.sorted()) {
                    checkCancelled()
                    val rm = remotePresent.getValue(name)
                    val bytes = downloadOrNull(gameKey, name, ::checkCancelled)
                    if (bytes == null ||
                        bytes.size.toLong() != rm.size ||
                        SaveSyncRules.sha256Hex(bytes) != rm.sha256
                    ) {
                        integrityOk = false
                        break
                    }
                    downloaded[name] = bytes
                }
                if (!integrityOk) {
                    deferred.addAll(remotePresent.keys.sorted())
                    continue
                }
            }

            when {
                localChanged && !remoteChanged -> {
                    if (pullOnly) {
                        deferred.addAll(localPresent.keys.sorted())
                    } else {
                        val stable = stableLocalUnit(localPresent.keys)
                        if (stable == null) {
                            deferred.addAll(localPresent.keys.sorted())
                        } else {
                            pushUnit(localPresent.keys.sorted(), backupExisting = true, stable)
                            manifestDirty = true
                        }
                    }
                }
                remoteChanged && !localChanged -> {
                    if (gameActive) {
                        deferred.addAll(remotePresent.keys.sorted())
                    } else if (!pullUnit(remotePresent.keys.sorted(), backupExisting = true, downloaded)) {
                        deferred.addAll(remotePresent.keys.sorted())
                    }
                }
                localChanged && remoteChanged -> {
                    val localMtime = unitMtime(localPresent)
                    val remoteMtime = unitMtime(remotePresent)
                    val ts = SaveSyncRules.utcStampNow()
                    val unitLabel = bothNames.joinToString(", ")
                    if (localMtime >= remoteMtime) {
                        if (pullOnly) {
                            // Local is newer; defer conflict push to background WorkManager.
                            deferred.addAll(localPresent.keys.sorted())
                        } else {
                            val stable = stableLocalUnit(localPresent.keys)
                            if (stable == null) {
                                deferred.addAll(localPresent.keys.sorted())
                                continue
                            }
                            val remoteDev = unitDevice(remotePresent, fallback = "remote")
                            for (name in remotePresent.keys.sorted()) {
                                checkCancelled()
                                val loserBytes = downloaded[name] ?: continue
                                val bakName = "conflict-$ts-$remoteDev-$name"
                                writeLocalBackup(bakName, loserBytes)
                                checkCancelled()
                                remote.uploadBackup(gameKey, bakName, loserBytes)
                            }
                            pushUnit(localPresent.keys.sorted(), backupExisting = false, stable)
                            manifestDirty = true
                            conflicts.add("$unitLabel: local won ($deviceTag), remote backed up")
                        }
                    } else {
                        val stable = stableLocalUnit(localPresent.keys)
                        if (stable == null || gameActive) {
                            deferred.addAll(bothNames)
                            continue
                        }
                        val localDev = SaveSyncRules.sanitizeDeviceTag(deviceTag, fallback = "android")
                        for (name in localPresent.keys.sorted()) {
                            checkCancelled()
                            val loserBytes = stable[name] ?: continue
                            val bakName = "conflict-$ts-$localDev-$name"
                            writeLocalBackup(bakName, loserBytes)
                            if (!pullOnly) {
                                checkCancelled()
                                remote.uploadBackup(gameKey, bakName, loserBytes)
                            }
                        }
                        if (!pullUnit(remotePresent.keys.sorted(), backupExisting = false, downloaded)) {
                            deferred.addAll(remotePresent.keys.sorted())
                        } else {
                            conflicts.add(
                                "$unitLabel: remote won (${unitDevice(remotePresent)}), local backed up"
                            )
                        }
                    }
                }
                else -> unchanged.addAll(names)
            }
        }

        // Remote manifest LAST: optimistic-concurrency merge with up to 3 retries so
        // concurrent pushes from another device for unrelated slots are never dropped.
        if (!pullOnly && manifestDirty) {
            val pushedSet = pushed.toSet()
            for (attempt in 0 until MAX_MANIFEST_ATTEMPTS) {
                checkCancelled()
                val (latestRaw, revision) = remote.readManifestWithRevision(gameKey)
                val latest = SaveSyncCodec.parseManifest(latestRaw)
                val merged = LinkedHashMap<String, SaveFileEntry>()
                if (latest != null) {
                    merged.putAll(latest.files)
                }
                for ((name, entry) in remoteManifest) {
                    if (name in pushedSet || name !in merged) {
                        merged[name] = entry
                    }
                }
                val manifest = SyncManifest(
                    version = 1,
                    game = gameKey,
                    updatedAt = SaveSyncRules.utcIsoNow(),
                    files = merged
                )
                checkCancelled()
                if (remote.writeManifestIfUnchanged(
                        gameKey,
                        SaveSyncCodec.encodeManifest(manifest),
                        revision
                    )
                ) {
                    break
                }
                // Revision changed concurrently: refresh non-pushed entries only so our
                // freshly pushed entries are never overwritten by stale remote metadata.
                if (latest != null) {
                    for ((k, v) in latest.files) {
                        if (k !in pushedSet) {
                            remoteManifest[k] = v
                        }
                    }
                }
                if (attempt == MAX_MANIFEST_ATTEMPTS - 1) {
                    throw IOException("Remote manifest changed concurrently; retry next sync cycle")
                }
            }
        }

        checkCancelled()
        val encodedState = SaveSyncCodec.encodeState(SyncState(version = 1, files = baseFiles))
        if (stateRaw == null || stateRaw.trim() != encodedState) {
            atomicWriteLocal(statePath, encodedState.toByteArray(Charsets.UTF_8), null)
        }

        pruneLocalPreBackups(local)
        if (!pullOnly) {
            try {
                checkCancelled()
                remote.prunePreBackups(gameKey, SaveSyncRules.MAX_PRE_BACKUPS)
            } catch (e: DriveAuthRequiredException) {
                throw e
            } catch (_: IOException) {
                // Backup pruning is best-effort; never fail the sync cycle for it.
            }
        }

        return SyncOutcome(gameKey, pushed, pulled, conflicts, deferred, unchanged)
    }

    /**
     * True while a fresh `<saveDir>/.game-active` marker indicates an active game writer.
     * Enforces both TTL freshness (refreshed by XSystem4Activity heartbeat; defends against PID
     * reuse after a crash) and `/proc/<pid>` liveness on Linux/Android (immediate crash release).
     */
    internal fun isGameActiveMarkerFresh(
        local: File,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val marker = File(local, ".game-active")
        if (!marker.isFile) return false
        val mtime = marker.lastModified()
        if (mtime <= 0L || nowMs - mtime >= GAME_ACTIVE_TTL_MS || mtime - nowMs > 60_000L) {
            return false
        }
        val pid = try {
            marker.readText(Charsets.UTF_8).trim().toIntOrNull()
        } catch (_: IOException) {
            null
        }
        if (pid != null && pid > 0 && File.separatorChar == '/' && File("/proc").isDirectory) {
            return File("/proc", pid.toString()).isDirectory
        }
        return true
    }

    private fun downloadOrNull(
        gameKey: String,
        filename: String,
        checkCancelled: () -> Unit
    ): ByteArray? {
        checkCancelled()
        return try {
            remote.downloadFile(gameKey, filename)
        } catch (e: DriveAuthRequiredException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    private fun readTextOrNull(file: File): String? {
        if (!file.isFile) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            null
        }
    }

    private fun unitMtime(present: Map<String, SaveFileEntry>): Long {
        val preferred = present.filterKeys { SaveSyncRules.isPreferredMtimeFilename(it) }
            .values.map { it.mtimeMs }
        return if (preferred.isNotEmpty()) preferred.maxOrNull() ?: 0L
        else present.values.maxOfOrNull { it.mtimeMs } ?: 0L
    }

    private fun unitDevice(
        present: Map<String, SaveFileEntry>,
        fallback: String = "remote"
    ): String {
        val preferred = present.filterKeys { SaveSyncRules.isPreferredMtimeFilename(it) }
            .values.mapNotNull { it.device?.takeIf { d -> d.isNotBlank() } }
        val candidate = preferred.firstOrNull()
            ?: present.values.mapNotNull { it.device?.takeIf { d -> d.isNotBlank() } }.firstOrNull()
        return SaveSyncRules.sanitizeDeviceTag(candidate, fallback)
    }

    private fun pruneLocalPreBackups(local: File) {
        val dir = File(local, SaveSyncRules.BACKUPS_DIRNAME)
        if (!dir.isDirectory) return
        val all = dir.listFiles()?.filter { it.isFile }.orEmpty()
        pruneByPrefix(all, "pre-", SaveSyncRules.MAX_PRE_BACKUPS)
        pruneByPrefix(all, "conflict-", SaveSyncRules.MAX_CONFLICT_BACKUPS)
    }

    private fun pruneByPrefix(files: List<File>, prefix: String, keepNewest: Int) {
        files.filter { it.name.startsWith(prefix) }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .dropLast(keepNewest)
            .forEach { it.delete() }
    }

    private fun atomicWriteLocal(dest: File, bytes: ByteArray, mtimeMs: Long?) {
        val parent = dest.parentFile
            ?: throw IOException("No parent directory for ${dest.path}")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create directory: ${parent.path}")
        }
        val tmp = File(parent, ".${dest.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                try {
                    out.fd.sync()
                } catch (_: IOException) {
                    // fsync is not supported on all host filesystems.
                }
            }
            if (!fileReplacer(tmp, dest)) {
                val backup = File(parent, ".${dest.name}.${System.nanoTime()}.old")
                val movedExisting = dest.exists() && dest.renameTo(backup)
                if (!fileReplacer(tmp, dest)) {
                    if (movedExisting) backup.renameTo(dest)
                    throw IOException("Cannot atomically move ${tmp.path} to ${dest.path}")
                }
                if (movedExisting) backup.delete()
            }
            if (mtimeMs != null) {
                dest.setLastModified(mtimeMs)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    internal companion object {
        const val MAX_MANIFEST_ATTEMPTS = 3
        const val GAME_ACTIVE_TTL_MS = 10 * 60 * 1000L

        /** Cross-platform replacement: Windows File.renameTo does not overwrite an existing target. */
        internal fun replaceFile(tmp: File, dst: File): Boolean {
            if (tmp.renameTo(dst)) return true
            if (!dst.exists()) return false
            val backup = File(dst.parentFile, ".${dst.name}.${System.nanoTime()}.old")
            if (!dst.renameTo(backup)) return false
            if (!tmp.renameTo(dst)) {
                backup.renameTo(dst)
                return false
            }
            backup.delete()
            return true
        }
    }
}
