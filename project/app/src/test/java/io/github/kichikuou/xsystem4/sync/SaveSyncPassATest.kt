package io.github.kichikuou.xsystem4.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pass A (Wave 2 save-sync reliability) pure-JVM regression tests.
 * No Android runtime, no network, no credentials.
 */
class SaveSyncPassATest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeRemote : RemoteSaveStore {
        val manifests = mutableMapOf<String, String>()
        val files = mutableMapOf<String, MutableMap<String, ByteArray>>()
        val backups = mutableMapOf<String, MutableMap<String, ByteArray>>()
        var revision: String? = null
        var manifestWrites = 0
        var pruneCalls = 0
        var lastPruneKeep = -1
        var conditionalFailuresRemaining = 0
        var lastExpectedRevision: String? = null
        var onDownload: ((String) -> Unit)? = null
        var downloadError: IOException? = null
        var conditionalConflictManifest: (() -> String?)? = null

        override fun readManifest(gameKey: String): String? = manifests[gameKey]

        override fun readManifestWithRevision(gameKey: String): Pair<String?, String?> =
            manifests[gameKey] to revision

        override fun writeManifest(gameKey: String, json: String) {
            manifestWrites++
            revision = "rev-$manifestWrites"
            manifests[gameKey] = json
        }

        override fun writeManifestIfUnchanged(
            gameKey: String,
            json: String,
            expectedRevision: String?
        ): Boolean {
            lastExpectedRevision = expectedRevision
            if (conditionalFailuresRemaining > 0) {
                conditionalFailuresRemaining--
                conditionalConflictManifest?.invoke()?.let { manifests[gameKey] = it }
                revision = "rev-conflict-${manifestWrites + 1}"
                return false
            }
            writeManifest(gameKey, json)
            return true
        }

        override fun downloadFile(gameKey: String, filename: String): ByteArray? {
            onDownload?.invoke(filename)
            downloadError?.let { throw it }
            return files[gameKey]?.get(filename)?.copyOf()
        }

        override fun uploadFile(gameKey: String, filename: String, bytes: ByteArray) {
            files.getOrPut(gameKey) { mutableMapOf() }[filename] = bytes.copyOf()
        }

        override fun uploadBackup(gameKey: String, filename: String, bytes: ByteArray) {
            backups.getOrPut(gameKey) { mutableMapOf() }[filename] = bytes.copyOf()
        }

        override fun prunePreBackups(gameKey: String, keepNewest: Int) {
            pruneCalls++
            lastPruneKeep = keepNewest
        }
    }

    private fun makeEntry(bytes: ByteArray, mtimeMs: Long, group: String? = null): SaveFileEntry =
        SaveFileEntry(
            size = bytes.size.toLong(),
            sha256 = SaveSyncRules.sha256Hex(bytes),
            mtimeMs = mtimeMs,
            group = group ?: SaveSyncRules.detectSlotGroup("SaveA.asd"),
            device = "pc-win11"
        )

    private fun seedRemotePair(
        remote: FakeRemote,
        gameKey: String,
        saveBytes: ByteArray,
        screenBytes: ByteArray,
        mtimeMs: Long
    ) {
        remote.uploadFile(gameKey, "SaveA.asd", saveBytes)
        remote.uploadFile(gameKey, "ScreenA.qnt", screenBytes)
        remote.writeManifest(
            gameKey,
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    version = 1,
                    game = gameKey,
                    updatedAt = "2026-12-29T18:00:00Z",
                    files = mapOf(
                        "SaveA.asd" to makeEntry(saveBytes, mtimeMs, "SaveA"),
                        "ScreenA.qnt" to makeEntry(screenBytes, mtimeMs, "SaveA")
                    )
                )
            )
        )
    }

    private fun assertNoTempFiles(dir: File) {
        val leftovers = dir.listFiles { _, name -> name.endsWith(".tmp") || name.endsWith(".old") }
        assertTrue("Leftover temp files: ${leftovers?.toList()}", leftovers.isNullOrEmpty())
    }

    // ------------------------------------------------------------------ [C2]

    @Test
    fun atomicSlotGroupPullRollsBackEveryAlreadyReplacedFileOnMidUnitRenameFailure() {
        val local = tempFolder.newFolder("SaveData")
        val originalSave = "original-save-a".toByteArray()
        val originalScreen = "original-screen-a".toByteArray()
        val originalSaveMtime = 1_700_000_010_000L
        val originalScreenMtime = 1_700_000_011_000L
        File(local, "SaveA.asd").writeBytes(originalSave)
        File(local, "SaveA.asd").setLastModified(originalSaveMtime)
        File(local, "ScreenA.qnt").writeBytes(originalScreen)
        File(local, "ScreenA.qnt").setLastModified(originalScreenMtime)

        val remote = FakeRemote()
        val newSave = "remote-save-a-v2".toByteArray()
        val newScreen = "remote-screen-a-v2".toByteArray()
        val remoteMtime = 1_700_000_200_000L
        seedRemotePair(remote, "Rance6", newSave, newScreen, remoteMtime)

        val engine = SaveSyncEngine(remote = remote)
        // 1st file commits, 2nd file fails deterministically.
        engine.fileReplacer = fun(tmp: File, dst: File): Boolean {
            if (dst.name == "ScreenA.qnt") return false
            return SaveSyncEngine.replaceFile(tmp, dst)
        }

        try {
            engine.syncGame("Rance6", local, pullOnly = true)
            fail("Expected IOException from transactional pull")
        } catch (e: IOException) {
            assertTrue("Expected rollback IOException", e.message!!.contains("Transactional pull failed"))
        }

        assertArrayEquals(originalSave, File(local, "SaveA.asd").readBytes())
        assertEquals(originalSaveMtime / 1000L, File(local, "SaveA.asd").lastModified() / 1000L)
        assertArrayEquals(originalScreen, File(local, "ScreenA.qnt").readBytes())
        assertEquals(originalScreenMtime / 1000L, File(local, "ScreenA.qnt").lastModified() / 1000L)
        assertNoTempFiles(local)
        assertFalse("Baseline must not record failed pull", File(local, SaveSyncRules.STATE_FILENAME).exists())

        // With the failure removed, the next pull commits both siblings atomically.
        engine.fileReplacer = { tmp, dst -> SaveSyncEngine.replaceFile(tmp, dst) }
        val outcome = engine.syncGame("Rance6", local, pullOnly = true)
        assertEquals(setOf("SaveA.asd", "ScreenA.qnt"), outcome.pulled.toSet())
        assertArrayEquals(newSave, File(local, "SaveA.asd").readBytes())
        assertArrayEquals(newScreen, File(local, "ScreenA.qnt").readBytes())
        assertEquals(remoteMtime / 1000L, File(local, "SaveA.asd").lastModified() / 1000L)
        assertNoTempFiles(local)
    }

    @Test
    fun atomicSlotGroupPullRollsBackNewlyCreatedFilesWhenSecondRenameFails() {
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        val newSave = "new-save-a".toByteArray()
        val newScreen = "new-screen-a".toByteArray()
        seedRemotePair(remote, "Rance6", newSave, newScreen, 1_700_000_200_000L)

        val engine = SaveSyncEngine(remote = remote)
        engine.fileReplacer = fun(tmp: File, dst: File): Boolean {
            if (dst.name == "ScreenA.qnt") return false
            return SaveSyncEngine.replaceFile(tmp, dst)
        }
        try {
            engine.syncGame("Rance6", local, pullOnly = true)
            fail("Expected IOException")
        } catch (_: IOException) {
        }
        assertFalse("Newly created SaveA.asd must be deleted on rollback", File(local, "SaveA.asd").exists())
        assertFalse(File(local, "ScreenA.qnt").exists())
        assertNoTempFiles(local)
    }

    // ----------------------------------------------------------------- [H6]

    @Test
    fun shouldCancelAbortsBeforeRemoteCallsAndBeforePullCommitWithRollback() {
        val local = tempFolder.newFolder("SaveData")
        val originalSave = "keep-save".toByteArray()
        val originalScreen = "keep-screen".toByteArray()
        val saveFile = File(local, "SaveA.asd")
        val screenFile = File(local, "ScreenA.qnt")
        saveFile.writeBytes(originalSave)
        screenFile.writeBytes(originalScreen)
        val saveMtime = 1_700_000_010_000L
        val screenMtime = 1_700_000_011_000L
        saveFile.setLastModified(saveMtime)
        screenFile.setLastModified(screenMtime)

        val remote = FakeRemote()
        val newSave = "remote-save".toByteArray()
        val newScreen = "remote-screen".toByteArray()
        seedRemotePair(remote, "Rance6", newSave, newScreen, 1_700_000_200_000L)

        // Commit-gate style cancellation flipped right after the first file commits.
        val closed = AtomicBoolean(false)
        val commitGate = Any()
        val engine = SaveSyncEngine(remote = remote)
        engine.fileReplacer = fun(tmp: File, dst: File): Boolean {
            val ok = SaveSyncEngine.replaceFile(tmp, dst)
            if (ok && dst.name == "SaveA.asd") {
                synchronized(commitGate) { closed.set(true) }
            }
            return ok
        }
        val shouldCancel: () -> Boolean = { synchronized(commitGate) { closed.get() } }

        try {
            engine.syncGame("Rance6", local, pullOnly = true, shouldCancel = shouldCancel)
            fail("Expected CancellationException from commit gate")
        } catch (_: CancellationException) {
        }
        assertArrayEquals(originalSave, saveFile.readBytes())
        assertEquals(saveMtime / 1000L, saveFile.lastModified() / 1000L)
        assertArrayEquals(originalScreen, screenFile.readBytes())
        assertEquals(screenMtime / 1000L, screenFile.lastModified() / 1000L)
        assertNoTempFiles(local)
    }

    @Test
    fun shouldCancelBeforeFirstOperationPreventsAnyRemoteOrLocalWrite() {
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        remote.uploadFile("Rance6", "SaveA.asd", "remote".toByteArray())
        remote.writeManifest("Rance6", "{}")
        val cancelled = AtomicBoolean(true)
        val engine = SaveSyncEngine(remote = remote)
        try {
            engine.syncGame("Rance6", local, pullOnly = true, shouldCancel = { cancelled.get() })
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
        }
        assertFalse(File(local, "SaveA.asd").exists())
    }

    // ----------------------------------------------------------------- [H7]

    @Test
    fun selfHealsLocalFileMissingFromRemoteManifestByRepushing() {
        val local = tempFolder.newFolder("SaveData")
        File(local, "SaveA.asd").writeBytes("phone-save".toByteArray())

        val remote = FakeRemote()
        val engine = SaveSyncEngine(remote = remote)
        val first = engine.syncGame("Rance6", local)
        assertEquals(listOf("SaveA.asd"), first.pushed)
        assertArrayEquals(
            "phone-save".toByteArray(),
            remote.files["Rance6"]!!["SaveA.asd"]
        )

        // Simulate a stale concurrent manifest write that dropped SaveA.asd from the manifest.
        remote.writeManifest("Rance6", SaveSyncCodec.encodeManifest(SyncManifest(1, "Rance6", "t", emptyMap())))
        val writesBefore = remote.manifestWrites

        val second = engine.syncGame("Rance6", local)
        assertEquals("Missing baseline entry must be re-pushed", listOf("SaveA.asd"), second.pushed)
        assertTrue("Manifest must be healed", remote.manifestWrites > writesBefore)
        val healed = SaveSyncCodec.parseManifest(remote.readManifest("Rance6"))!!
        assertTrue(healed.files.containsKey("SaveA.asd"))
    }

    @Test
    fun optimisticManifestWriteRetriesUpToThreeTimesAndMergesConcurrentEntries() {
        val local = tempFolder.newFolder("SaveData")
        File(local, "SaveA.asd").writeBytes("phone-a".toByteArray())

        val remote = FakeRemote()
        remote.revision = "rev-initial"
        remote.conditionalFailuresRemaining = 2
        remote.conditionalConflictManifest = {
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    version = 1,
                    game = "Rance6",
                    updatedAt = "2026-12-29T18:00:00Z",
                    files = mapOf(
                        "SaveB.asd" to makeEntry("pc-b".toByteArray(), 1_700_000_050_000L, "SaveB")
                    )
                )
            )
        }

        val engine = SaveSyncEngine(remote = remote)
        val outcome = engine.syncGame("Rance6", local)
        assertEquals(listOf("SaveA.asd"), outcome.pushed)
        assertEquals("Two conflicts then success", 0, remote.conditionalFailuresRemaining)
        assertTrue("Optimistic write must pass the observed revision", remote.lastExpectedRevision?.startsWith("rev-") == true)
        val merged = SaveSyncCodec.parseManifest(remote.readManifest("Rance6"))!!
        assertTrue("Local push preserved", merged.files.containsKey("SaveA.asd"))
        assertTrue("Concurrent PC slot preserved", merged.files.containsKey("SaveB.asd"))
    }

    @Test
    fun remoteSaveStoreDefaultRevisionMethodsRemainSourceCompatible() {
        val remote = object : RemoteSaveStore {
            override fun readManifest(gameKey: String): String? = "manifest-$gameKey"
            override fun writeManifest(gameKey: String, json: String) {}
            override fun downloadFile(gameKey: String, filename: String): ByteArray? = null
            override fun uploadFile(gameKey: String, filename: String, bytes: ByteArray) {}
            override fun uploadBackup(gameKey: String, filename: String, bytes: ByteArray) {}
            override fun prunePreBackups(gameKey: String, keepNewest: Int) {}
        }
        assertEquals("manifest-G1" to null, remote.readManifestWithRevision("G1"))
        assertTrue(remote.writeManifestIfUnchanged("G1", "{}", null))
    }

    // ------------------------------------------------------------------- [H8]

    @Test
    fun freshGameActiveMarkerDefersPullsWhileAllowingSettledLocalPushes() {
        val local = tempFolder.newFolder("SaveData")
        val marker = File(local, ".game-active")
        val pid = if (File("/proc/self/stat").isFile) {
            File("/proc/self/stat").readText().substringBefore(' ')
        } else {
            "12345"
        }
        marker.writeText(pid, Charsets.UTF_8)
        marker.setLastModified(System.currentTimeMillis())

        val remote = FakeRemote()
        val engine = SaveSyncEngine(remote = remote)
        assertTrue("Fresh marker must be detected", engine.isGameActiveMarkerFresh(local))
        assertFalse("Expired marker must be ignored", engine.isGameActiveMarkerFresh(local, marker.lastModified() + 11 * 60_000L))

        val pcBytes = "pc-save-b".toByteArray()
        remote.uploadFile("Rance6", "SaveB.asd", pcBytes)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    1, "Rance6", "t",
                    mapOf("SaveB.asd" to makeEntry(pcBytes, 1_700_000_050_000L, "SaveB"))
                )
            )
        )
        File(local, "SaveA.asd").writeBytes("phone-save-a".toByteArray())

        val outcome = engine.syncGame("Rance6", local) // pullOnly = false
        assertTrue("Pull must be deferred while game is active", "SaveB.asd" in outcome.deferred)
        assertFalse(File(local, "SaveB.asd").exists())
        assertEquals("Settled local push still allowed", listOf("SaveA.asd"), outcome.pushed)

        marker.delete()
        val afterExit = engine.syncGame("Rance6", local)
        assertEquals(listOf("SaveB.asd"), afterExit.pulled)
        assertArrayEquals(pcBytes, File(local, "SaveB.asd").readBytes())
    }

    @Test
    fun pullUnitRestatsLocalFilesAndDefersWhenGameWriterMutatesTarget() {
        val local = tempFolder.newFolder("SaveData")
        File(local, "SaveA.asd").writeBytes("initial-save".toByteArray())
        File(local, "SaveA.asd").setLastModified(1_700_000_010_000L)

        val remote = FakeRemote()
        val pcBytes = "pc-newer-save".toByteArray()
        seedRemotePair(remote, "Rance6", pcBytes, "pc-screen".toByteArray(), 1_700_000_200_000L)
        // Simulate a live game write landing between engine snapshot and pullUnit re-stat.
        remote.onDownload = { name ->
            if (name == "SaveA.asd") {
                File(local, "SaveA.asd").writeBytes("game-live-write".toByteArray())
                File(local, "SaveA.asd").setLastModified(1_700_000_300_000L)
            }
        }

        val outcome = SaveSyncEngine(remote = remote).syncGame("Rance6", local, pullOnly = true)
        assertTrue("Whole slot group must defer", outcome.deferred.containsAll(listOf("SaveA.asd", "ScreenA.qnt")))
        assertTrue(outcome.pulled.isEmpty())
        assertArrayEquals("game-live-write".toByteArray(), File(local, "SaveA.asd").readBytes())
        assertFalse(File(local, "ScreenA.qnt").exists())
    }

    // ------------------------------------------------------------------- [M4]

    @Test
    fun driveAuthRequiredExceptionIsRethrownNotSwallowedByDownloadOrNull() {
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        val pcBytes = "pc-save".toByteArray()
        remote.uploadFile("Rance6", "SaveA.asd", pcBytes)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    1, "Rance6", "t",
                    mapOf("SaveA.asd" to makeEntry(pcBytes, 1_700_000_050_000L, "SaveA"))
                )
            )
        )
        remote.downloadError = DriveAuthRequiredException("re-auth required")
        try {
            SaveSyncEngine(remote = remote).syncGame("Rance6", local, pullOnly = true)
            fail("Expected DriveAuthRequiredException")
        } catch (e: DriveAuthRequiredException) {
            assertEquals("re-auth required", e.message)
        }
        assertFalse(File(local, "SaveA.asd").exists())
    }

    @Test
    fun transientPrePushBackupFailureAbortsPushWhile404SkipsBackup() {
        val local = tempFolder.newFolder("SaveData")
        File(local, "SaveA.asd").writeBytes("phone-save".toByteArray())
        val remote = FakeRemote()
        remote.downloadError = IOException("network dropped")

        try {
            SaveSyncEngine(remote = remote).syncGame("Rance6", local)
            fail("Expected transient IOException to abort the push")
        } catch (e: IOException) {
            assertEquals("network dropped", e.message)
        }
        assertFalse("Must not upload without backup", remote.files["Rance6"]?.containsKey("SaveA.asd") ?: false)

        // 404 (null download) safely skips backup and completes the push.
        remote.downloadError = null
        val outcome = SaveSyncEngine(remote = remote).syncGame("Rance6", local)
        assertEquals(listOf("SaveA.asd"), outcome.pushed)
        assertArrayEquals("phone-save".toByteArray(), remote.files["Rance6"]!!["SaveA.asd"])
        assertTrue(remote.backups["Rance6"].isNullOrEmpty())
    }

    // ------------------------------------------------------------------- [M5]

    @Test
    fun caseInsensitiveSlotGroupingCommitsAndRollsBackWholeUnit() {
        assertEquals("SaveA", SaveSyncRules.detectSlotGroup("SaveA.asd"))
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        val saveBytes = "remote-mixed-save".toByteArray()
        val screenBytes = "remote-mixed-screen".toByteArray()
        remote.uploadFile("Rance6", "SaveA.asd", saveBytes)
        remote.uploadFile("Rance6", "saveA.qnt", screenBytes)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    1, "Rance6", "t",
                    mapOf(
                        "SaveA.asd" to makeEntry(saveBytes, 1_700_000_200_000L, "SaveA"),
                        "saveA.qnt" to makeEntry(screenBytes, 1_700_000_200_000L, "SaveA")
                    )
                )
            )
        )
        val engine = SaveSyncEngine(remote = remote)
        engine.fileReplacer = fun(tmp: File, dst: File): Boolean =
            if (dst.name == "saveA.qnt") false else SaveSyncEngine.replaceFile(tmp, dst)
        try {
            engine.syncGame("Rance6", local, pullOnly = true)
            fail("Expected IOException")
        } catch (_: IOException) {
        }
        assertFalse("Case-folded sibling must roll back", File(local, "SaveA.asd").exists())
        assertFalse(File(local, "saveA.qnt").exists())

        engine.fileReplacer = { tmp, dst -> SaveSyncEngine.replaceFile(tmp, dst) }
        val outcome = engine.syncGame("Rance6", local, pullOnly = true)
        assertEquals(setOf("SaveA.asd", "saveA.qnt"), outcome.pulled.toSet())
    }

    @Test
    fun caseInsensitiveFilenameCollisionsAreDeferredWithoutOverwriting() {
        val local = tempFolder.newFolder("SaveData")
        File(local, "SaveA.asd").writeBytes("local-save".toByteArray())
        val remote = FakeRemote()
        remote.uploadFile("Rance6", "savea.asd", "remote-save".toByteArray())
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    1, "Rance6", "t",
                    mapOf("savea.asd" to makeEntry("remote-save".toByteArray(), 1_700_000_200_000L, "SaveA"))
                )
            )
        )
        val outcome = SaveSyncEngine(remote = remote).syncGame("Rance6", local, pullOnly = false)
        assertEquals(setOf("SaveA.asd", "savea.asd"), outcome.deferred.toSet())
        assertArrayEquals("local-save".toByteArray(), File(local, "SaveA.asd").readBytes())
        assertTrue(outcome.pulled.isEmpty())
        assertFalse("No backup should be written for a collided name", File(local, SaveSyncRules.BACKUPS_DIRNAME).exists())
    }

    // ------------------------------------------------------------------- [L5]

    @Test
    fun globMatchHandlesQuestionStarAndRegexMetacharacters() {
        assertTrue(SaveSyncRules.isEligibleFilename("SaveA.asd"))
        assertFalse(SaveSyncRules.isEligibleFilename("SaveA.asd", setOf("Save?.asd")))
        assertTrue(SaveSyncRules.isEligibleFilename("SaveAB.asd", setOf("Save?.asd")))
        assertFalse(SaveSyncRules.isEligibleFilename("SaveA.asd", setOf("Save*.asd")))
        assertFalse(SaveSyncRules.isEligibleFilename("A.B.asd", setOf("A.B.asd")))
        assertTrue(SaveSyncRules.isEligibleFilename("AxB.asd", setOf("A.B.asd")))
        assertTrue("Literal brackets must be escaped", SaveSyncRules.isEligibleFilename("Auto1.sav", setOf("Auto[1].sav")))
        assertFalse(SaveSyncRules.isEligibleFilename("Auto[1].sav", setOf("Auto[1].sav")))
        assertFalse(SaveSyncRules.isEligibleFilename("Auto1.sav", setOf("Auto?.sav")))
        assertTrue(SaveSyncRules.isEligibleFilename("Auto12.sav", setOf("Auto?.sav")))
    }

    // ------------------------------------------------------------------- [M6]

    @Test
    fun localPreAndConflictBackupsArePrunedIndependently() {
        val local = tempFolder.newFolder("SaveData")
        File(local, "SaveA.asd").writeBytes("save".toByteArray())
        val backups = File(local, SaveSyncRules.BACKUPS_DIRNAME)
        backups.mkdirs()
        for (i in 0 until 35) {
            val f = File(backups, "pre-2026-$i-SaveA.asd")
            f.writeBytes("pre-$i".toByteArray())
            f.setLastModified(1_700_000_000_000L + i)
            val c = File(backups, "conflict-2026-$i-pc-SaveA.asd")
            c.writeBytes("conflict-$i".toByteArray())
            c.setLastModified(1_700_000_000_000L + i)
        }
        assertEquals(30, SaveSyncRules.MAX_CONFLICT_BACKUPS)
        assertEquals(30, SaveSyncRules.MAX_PRE_BACKUPS)

        val remote = FakeRemote()
        SaveSyncEngine(remote = remote).syncGame("Rance6", local)
        assertEquals(1, remote.pruneCalls)
        assertEquals(SaveSyncRules.MAX_PRE_BACKUPS, remote.lastPruneKeep)

        val pre = backups.listFiles { _, name -> name.startsWith("pre-") }!!
        val conflict = backups.listFiles { _, name -> name.startsWith("conflict-") }!!
        assertEquals(SaveSyncRules.MAX_PRE_BACKUPS, pre.size)
        assertEquals(SaveSyncRules.MAX_CONFLICT_BACKUPS, conflict.size)
    }

    // ------------------------------------------------------------------- [M8]

    @Test
    fun nonUrgentFlushesCoalesceWhileDestroyAndManualAlwaysPass() {
        val last = 1_700_000_000_000L
        val window = SaveFolderFlushCoalescer.COALESCE_WINDOW_MS
        assertEquals(1500L, window)
        assertTrue(SaveFolderFlushCoalescer.shouldCoalesce("on_pause", last + 500L, last))
        assertTrue(SaveFolderFlushCoalescer.shouldCoalesce("on_stop", last + 1499L, last))
        assertFalse(SaveFolderFlushCoalescer.shouldCoalesce("on_pause", last + 1500L, last))
        assertFalse(SaveFolderFlushCoalescer.shouldCoalesce("on_destroy", last + 1L, last))
        assertFalse(SaveFolderFlushCoalescer.shouldCoalesce("manual_overlay", last + 1L, last))
        assertTrue(SaveFolderFlushCoalescer.isUrgent("on_destroy"))
        assertTrue(SaveFolderFlushCoalescer.isUrgent("manual_overlay"))
    }

    // --------------------------------------------------------------- [H7/H11]

    @Test
    fun processWideDriveLocksAndPrelaunchVsDefaultTimeoutsAreConfigured() {
        assertNull(DriveRestSaveStore.folderIdCache["unused"])
        assertNotNullLock(DriveRestSaveStore.driveStructLock)
        assertEquals(2000, DriveRestSaveStore.PRELAUNCH_CONNECT_TIMEOUT_MS)
        assertEquals(2500, DriveRestSaveStore.PRELAUNCH_READ_TIMEOUT_MS)
        assertEquals(10000, DriveRestSaveStore.DEFAULT_CONNECT_TIMEOUT_MS)
        assertEquals(20000, DriveRestSaveStore.DEFAULT_READ_TIMEOUT_MS)
        assertEquals("xsystem4_save_sync", SaveSyncCoordinator.SYNC_WORK_TAG)
    }

    @Test
    fun commitGateBlocksZombiePullOnceCancelled() {
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        val orig = "local-v1".toByteArray()
        File(local, "SaveA.asd").apply {
            writeBytes(orig)
            setLastModified(1_700_000_000_000L)
        }
        SaveSyncEngine(remote = remote).syncGame("Rance6", local)

        val next = "remote-v2".toByteArray()
        remote.uploadFile("Rance6", "SaveA.asd", next)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    version = 1,
                    game = "Rance6",
                    updatedAt = "2026-12-29T18:00:00Z",
                    files = mapOf("SaveA.asd" to makeEntry(next, 1_700_000_050_000L, "SaveA"))
                )
            )
        )

        val gate = Any()
        val cancelled = AtomicBoolean(false)
        remote.onDownload = {
            // Simulate pre-launch timeout flipping cancelled inside commitGate right after download.
            synchronized(gate) { cancelled.set(true) }
        }
        val engine = SaveSyncEngine(remote = remote)
        var caughtCancel = false
        try {
            engine.syncGame(
                "Rance6",
                local,
                pullOnly = true,
                shouldCancel = { cancelled.get() },
                commitGate = gate
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("Expected CancellationException before local commit", caughtCancel)
        assertArrayEquals(orig, File(local, "SaveA.asd").readBytes())
    }

    @Test
    fun manifestRetryPreservesFreshlyPushedEntries() {
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        File(local, "SaveA.asd").apply {
            writeBytes("v1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        SaveSyncEngine(remote = remote).syncGame("Rance6", local)

        // Update SaveA locally; on first manifest write attempt simulate concurrent revision change
        // where latest manifest still carries old SaveA v1 plus a new SaveB from another device.
        val v2 = "v2-fresh-push".toByteArray()
        File(local, "SaveA.asd").apply {
            writeBytes(v2)
            setLastModified(1_700_000_100_000L)
        }
        val v2Sha = SaveSyncRules.sha256Hex(v2)
        val saveB = "from-pc-b".toByteArray()
        remote.uploadFile("Rance6", "SaveB.asd", saveB)
        remote.conditionalFailuresRemaining = 1
        remote.conditionalConflictManifest = {
            val cur = SaveSyncCodec.parseManifest(remote.manifests["Rance6"])!!
            val updated = cur.files.toMutableMap()
            updated["SaveB.asd"] = makeEntry(saveB, 1_700_000_090_000L, "SaveB")
            SaveSyncCodec.encodeManifest(cur.copy(files = updated))
        }

        val outcome = SaveSyncEngine(remote = remote, deviceId = "poco").syncGame("Rance6", local)
        assertEquals(listOf("SaveA.asd"), outcome.pushed)
        val finalManifest = SaveSyncCodec.parseManifest(remote.manifests["Rance6"])!!
        assertEquals(v2Sha, finalManifest.files["SaveA.asd"]!!.sha256)
        assertEquals(SaveSyncRules.sha256Hex(saveB), finalManifest.files["SaveB.asd"]!!.sha256)
    }

    @Test
    fun pruneAuthExpiryPropagatesDriveAuthRequiredException() {
        val local = tempFolder.newFolder("SaveData")
        val remote = FakeRemote()
        File(local, "SaveA.asd").apply {
            writeBytes("v1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        val authFailPrune = object : RemoteSaveStore by remote {
            override fun prunePreBackups(gameKey: String, keepNewest: Int) {
                throw DriveAuthRequiredException("Token revoked during prune")
            }
        }
        var caughtAuth = false
        try {
            SaveSyncEngine(remote = authFailPrune).syncGame("Rance6", local)
        } catch (_: DriveAuthRequiredException) {
            caughtAuth = true
        }
        assertTrue("Expected DriveAuthRequiredException from prunePreBackups to propagate", caughtAuth)
    }

    private fun assertNotNullLock(lock: Any) {
        synchronized(lock) {
            assertTrue(lock === DriveRestSaveStore.driveStructLock)
        }
    }
}
