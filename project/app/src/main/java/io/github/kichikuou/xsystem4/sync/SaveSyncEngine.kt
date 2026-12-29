package io.github.kichikuou.xsystem4.sync

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.TreeMap

class SaveSyncEngine(
    private val remote: RemoteSaveStore,
    private val deviceId: String = "android",
    private val extraExcludes: Set<String> = emptySet()
) {
    fun syncGame(gameName: String, localDir: File, pullOnly: Boolean = false): SyncOutcome {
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

        val rawManifest = remote.readManifest(gameKey)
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

        val units = TreeMap<String, MutableList<String>>()
        for (name in (localFiles.keys + remoteManifest.keys).sorted()) {
            val group = SaveSyncRules.detectSlotGroup(name)
            val key = if (group != null) "group:$group" else "file:$name"
            units.getOrPut(key) { mutableListOf() }.add(name)
        }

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

        fun pushUnit(names: List<String>, backupExisting: Boolean) {
            val ts = SaveSyncRules.utcStampNow()
            for (name in names) {
                val lp = localFiles[name] ?: continue
                val data = localBytes[name] ?: continue
                if (backupExisting) {
                    val old = downloadOrNull(gameKey, name)
                    if (old != null && !old.contentEquals(data)) {
                        remote.uploadBackup(gameKey, "pre-$ts-$name", old)
                    }
                }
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

        fun pullUnit(
            names: List<String>,
            backupExisting: Boolean,
            downloaded: Map<String, ByteArray>
        ) {
            val ts = SaveSyncRules.utcStampNow()
            for (name in names) {
                val rm = remoteManifest[name] ?: continue
                val data = downloaded[name] ?: continue
                val dst = File(local, name)
                if (backupExisting && dst.isFile) {
                    val old = dst.readBytes()
                    if (!old.contentEquals(data)) {
                        writeLocalBackup("pre-$ts-$name", old)
                    }
                }
                atomicWriteLocal(dst, data, rm.mtimeMs)
                baseFiles[name] = SaveFileEntry(
                    size = rm.size,
                    sha256 = rm.sha256,
                    mtimeMs = rm.mtimeMs,
                    group = rm.group,
                    device = rm.device
                )
                pulled.add(name)
            }
        }

        for (unitKey in units.keys) {
            val names = units.getValue(unitKey).sorted()
            val localPresent = names.filter { it in localFiles }.associateWith { localFiles.getValue(it) }
            val remotePresent = names.filter { it in remoteManifest }.associateWith { remoteManifest.getValue(it) }

            val localChanged = localPresent.keys.any { name ->
                name !in baseFiles || localPresent.getValue(name).sha256 != baseFiles.getValue(name).sha256
            }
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
                    val rm = remotePresent.getValue(name)
                    val bytes = downloadOrNull(gameKey, name)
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
                        pushUnit(localPresent.keys.sorted(), backupExisting = true)
                        manifestDirty = true
                    }
                }
                remoteChanged && !localChanged -> {
                    pullUnit(remotePresent.keys.sorted(), backupExisting = true, downloaded)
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
                            val remoteDev = unitDevice(remotePresent, fallback = "remote")
                            for (name in remotePresent.keys.sorted()) {
                                val loserBytes = downloaded[name] ?: continue
                                val bakName = "conflict-$ts-$remoteDev-$name"
                                writeLocalBackup(bakName, loserBytes)
                                remote.uploadBackup(gameKey, bakName, loserBytes)
                            }
                            pushUnit(localPresent.keys.sorted(), backupExisting = false)
                            manifestDirty = true
                            conflicts.add("$unitLabel: local won ($deviceTag), remote backed up")
                        }
                    } else {
                        val localDev = SaveSyncRules.sanitizeDeviceTag(deviceTag, fallback = "android")
                        for (name in localPresent.keys.sorted()) {
                            val loserBytes = localBytes[name] ?: continue
                            val bakName = "conflict-$ts-$localDev-$name"
                            writeLocalBackup(bakName, loserBytes)
                            if (!pullOnly) {
                                remote.uploadBackup(gameKey, bakName, loserBytes)
                            }
                        }
                        pullUnit(remotePresent.keys.sorted(), backupExisting = false, downloaded)
                        conflicts.add(
                            "$unitLabel: remote won (${unitDevice(remotePresent)}), local backed up"
                        )
                    }
                }
                else -> unchanged.addAll(names)
            }
        }

        // Remote manifest LAST: merge with latest remote manifest so concurrent pushes from
        // another device for unrelated slots are never dropped.
        if (!pullOnly && manifestDirty) {
            val pushedSet = pushed.toSet()
            val merged = LinkedHashMap<String, SaveFileEntry>()
            val latest = SaveSyncCodec.parseManifest(remote.readManifest(gameKey))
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
            remote.writeManifest(gameKey, SaveSyncCodec.encodeManifest(manifest))
        }

        val encodedState = SaveSyncCodec.encodeState(SyncState(version = 1, files = baseFiles))
        if (stateRaw == null || stateRaw.trim() != encodedState) {
            atomicWriteLocal(statePath, encodedState.toByteArray(Charsets.UTF_8), null)
        }

        pruneLocalPreBackups(local)
        if (!pullOnly) {
            try {
                remote.prunePreBackups(gameKey, SaveSyncRules.MAX_PRE_BACKUPS)
            } catch (_: IOException) {
                // Backup pruning is best-effort; never fail the sync cycle for it.
            }
        }

        return SyncOutcome(gameKey, pushed, pulled, conflicts, deferred, unchanged)
    }

    private fun downloadOrNull(gameKey: String, filename: String): ByteArray? {
        return try {
            remote.downloadFile(gameKey, filename)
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
        val preFiles = dir.listFiles { file, name ->
            file.isFile && name.startsWith("pre-")
        }?.toList().orEmpty()
        preFiles
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .dropLast(SaveSyncRules.MAX_PRE_BACKUPS)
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
            if (!tmp.renameTo(dest)) {
                val backup = File(parent, ".${dest.name}.${System.nanoTime()}.old")
                val movedExisting = dest.exists() && dest.renameTo(backup)
                if (!tmp.renameTo(dest)) {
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
}
