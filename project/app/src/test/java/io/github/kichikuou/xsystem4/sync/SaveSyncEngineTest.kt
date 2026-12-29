package io.github.kichikuou.xsystem4.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SaveSyncEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeRemoteSaveStore : RemoteSaveStore {
        val manifests = mutableMapOf<String, String>()
        val files = mutableMapOf<String, MutableMap<String, ByteArray>>()
        val backups = mutableMapOf<String, MutableMap<String, ByteArray>>()
        var manifestWriteCount = 0

        override fun readManifest(gameKey: String): String? = manifests[gameKey]

        override fun writeManifest(gameKey: String, json: String) {
            manifestWriteCount++
            manifests[gameKey] = json
        }

        override fun downloadFile(gameKey: String, filename: String): ByteArray? =
            files[gameKey]?.get(filename)?.copyOf()

        override fun uploadFile(gameKey: String, filename: String, bytes: ByteArray) {
            files.getOrPut(gameKey) { mutableMapOf() }[filename] = bytes.copyOf()
        }

        override fun uploadBackup(gameKey: String, filename: String, bytes: ByteArray) {
            backups.getOrPut(gameKey) { mutableMapOf() }[filename] = bytes.copyOf()
        }

        override fun prunePreBackups(gameKey: String, keepNewest: Int) {
            val map = backups[gameKey] ?: return
            val preKeys = map.keys.filter { it.startsWith("pre-") }.sorted()
            if (preKeys.size > keepNewest) {
                for (oldKey in preKeys.take(preKeys.size - keepNewest)) {
                    map.remove(oldKey)
                }
            }
        }
    }

    private fun writeLocal(dir: File, name: String, content: ByteArray, mtimeMs: Long): SaveFileEntry {
        dir.mkdirs()
        val f = File(dir, name)
        f.writeBytes(content)
        f.setLastModified(mtimeMs)
        return SaveFileEntry(
            size = content.size.toLong(),
            sha256 = SaveSyncRules.sha256Hex(content),
            mtimeMs = mtimeMs,
            group = SaveSyncRules.detectSlotGroup(name),
            device = null
        )
    }

    @Test
    fun pathRefusalGuardBlocksSyncTrackerAndBugnetRelay() {
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        val forbiddenDirs = listOf(
            File(tempFolder.root, "_sync/Rance6/SaveData"),
            File(tempFolder.root, "_SYNC/SaveData"),
            File(tempFolder.root, "_tracker/SaveData"),
            File(tempFolder.root, "Dev/_bugnet_relay/SaveData")
        )
        for (dir in forbiddenDirs) {
            var threw = false
            try {
                engine.syncGame("Rance6", dir)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected refusal for $dir", threw)
        }

        for (badGame in listOf("", "..", "../_sync", "_sync", "_tracker", "_bugnet_relay")) {
            var threw = false
            try {
                SaveSyncRules.sanitizeGameKey(badGame)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected refusal for game key '$badGame'", threw)
        }
    }

    @Test
    fun sanitizeGameKeyAndSlotGroupMatchPythonContract() {
        assertEquals("Rance6", SaveSyncRules.sanitizeGameKey("Rance6"))
        assertEquals("SengokuRance", SaveSyncRules.sanitizeGameKey("Sengoku Rance"))
        assertEquals("SengokuRance", SaveSyncRules.sanitizeGameKey("SengokuRance"))
        assertEquals("Rance6Zeth", SaveSyncRules.sanitizeGameKey("  Rance 6: Zeth  "))

        assertEquals("SaveA", SaveSyncRules.detectSlotGroup("SaveA.asd"))
        assertEquals("SaveA", SaveSyncRules.detectSlotGroup("ScreenA.qnt"))
        assertEquals("Save12", SaveSyncRules.detectSlotGroup("Save12.rsm"))
        assertNull(SaveSyncRules.detectSlotGroup("MsgSkip.asd"))
        assertNull(SaveSyncRules.detectSlotGroup("Progress.asd"))
    }

    @Test
    fun exclusionsSkipDevicePrefsAndIncludeMsgSkipAndRsm() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        writeLocal(localDir, "Volume.sav", "vol".toByteArray(), 1_700_000_000_000L)
        writeLocal(localDir, "DrawSetting.cof", "draw".toByteArray(), 1_700_000_000_000L)
        writeLocal(localDir, "Config.asd", "cfg".toByteArray(), 1_700_000_000_000L)
        writeLocal(localDir, "scratch.tmp", "tmp".toByteArray(), 1_700_000_000_000L)
        writeLocal(localDir, ".hidden.asd", "hid".toByteArray(), 1_700_000_000_000L)

        writeLocal(localDir, "MsgSkip.asd", "skip".toByteArray(), 1_700_000_001_000L)
        writeLocal(localDir, "MsgSkipFlag.sav", "flag".toByteArray(), 1_700_000_001_000L)
        writeLocal(localDir, "Progress.asd", "prog".toByteArray(), 1_700_000_001_000L)
        writeLocal(localDir, "SaveA.asd", "save-a".toByteArray(), 1_700_000_002_000L)
        writeLocal(localDir, "ScreenA.qnt", "screen-a".toByteArray(), 1_700_000_002_000L)
        writeLocal(localDir, "Quick.rsm", "rsm".toByteArray(), 1_700_000_003_000L)

        val outcome = engine.syncGame("Rance6", localDir)

        assertEquals(
            setOf("MsgSkip.asd", "MsgSkipFlag.sav", "Progress.asd", "SaveA.asd", "ScreenA.qnt", "Quick.rsm"),
            outcome.pushed.toSet()
        )
        assertTrue(outcome.conflicts.isEmpty())
        val remoteFiles = remote.files["Rance6"]!!.keys
        assertFalse("Volume.sav" in remoteFiles)
        assertFalse("DrawSetting.cof" in remoteFiles)
        assertFalse("Config.asd" in remoteFiles)
        assertFalse("scratch.tmp" in remoteFiles)

        val manifest = SaveSyncCodec.parseManifest(remote.manifests["Rance6"]!!)!!
        assertEquals("SaveA", manifest.files["SaveA.asd"]!!.group)
        assertEquals("SaveA", manifest.files["ScreenA.qnt"]!!.group)
        assertNull(manifest.files["MsgSkip.asd"]!!.group)
    }

    @Test
    fun distinctSlotEditsMergeCleanlyWithZeroConflictAndPreservedMtime() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        // Initial baseline
        writeLocal(localDir, "SaveA.asd", "save-a-v1".toByteArray(), 1_700_000_010_000L)
        writeLocal(localDir, "ScreenA.qnt", "screen-a-v1".toByteArray(), 1_700_000_010_000L)
        writeLocal(localDir, "Progress.asd", "prog-v1".toByteArray(), 1_700_000_010_000L)
        engine.syncGame("Rance6", localDir)

        // PC updates Slot B on remote
        val pcSaveB = "save-b-pc".toByteArray()
        val pcScreenB = "screen-b-pc".toByteArray()
        remote.uploadFile("Rance6", "SaveB.asd", pcSaveB)
        remote.uploadFile("Rance6", "ScreenB.qnt", pcScreenB)
        val existing = SaveSyncCodec.parseManifest(remote.manifests["Rance6"]!!)!!
        val updatedFiles = existing.files.toMutableMap()
        updatedFiles["SaveB.asd"] = SaveFileEntry(
            pcSaveB.size.toLong(), SaveSyncRules.sha256Hex(pcSaveB), 1_700_000_050_000L, "SaveB", "pc-win11"
        )
        updatedFiles["ScreenB.qnt"] = SaveFileEntry(
            pcScreenB.size.toLong(), SaveSyncRules.sha256Hex(pcScreenB), 1_700_000_050_000L, "SaveB", "pc-win11"
        )
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(existing.copy(files = updatedFiles))
        )

        // Phone updates Slot A locally
        writeLocal(localDir, "SaveA.asd", "save-a-phone-v2".toByteArray(), 1_700_000_060_000L)
        writeLocal(localDir, "ScreenA.qnt", "screen-a-phone-v2".toByteArray(), 1_700_000_060_000L)

        val outcome = engine.syncGame("Rance6", localDir)

        assertTrue(outcome.conflicts.isEmpty())
        assertEquals(setOf("SaveA.asd", "ScreenA.qnt"), outcome.pushed.toSet())
        assertEquals(setOf("SaveB.asd", "ScreenB.qnt"), outcome.pulled.toSet())

        assertArrayEquals(pcSaveB, File(localDir, "SaveB.asd").readBytes())
        assertArrayEquals(pcScreenB, File(localDir, "ScreenB.qnt").readBytes())
        assertTrue(kotlin.math.abs(File(localDir, "SaveB.asd").lastModified() - 1_700_000_050_000L) <= 1000L)
        assertArrayEquals("save-a-phone-v2".toByteArray(), remote.files["Rance6"]!!["SaveA.asd"])
    }

    @Test
    fun sameSlotDualEditConflictBacksUpLoserOnBothSides() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        writeLocal(localDir, "SaveA.asd", "base-a".toByteArray(), 1_700_000_000_000L)
        writeLocal(localDir, "ScreenA.qnt", "base-sa".toByteArray(), 1_700_000_000_000L)
        engine.syncGame("Rance6", localDir)

        // Phone edited older; PC edited newer -> PC wins, phone loser backed up on BOTH sides
        writeLocal(localDir, "SaveA.asd", "phone-older".toByteArray(), 1_700_000_100_000L)
        writeLocal(localDir, "ScreenA.qnt", "phone-screen-older".toByteArray(), 1_700_000_100_000L)

        val pcSave = "pc-newer".toByteArray()
        val pcScreen = "pc-screen-newer".toByteArray()
        remote.uploadFile("Rance6", "SaveA.asd", pcSave)
        remote.uploadFile("Rance6", "ScreenA.qnt", pcScreen)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    version = 1,
                    game = "Rance6",
                    updatedAt = "2026-12-29T18:00:00Z",
                    files = mapOf(
                        "SaveA.asd" to SaveFileEntry(pcSave.size.toLong(), SaveSyncRules.sha256Hex(pcSave), 1_700_000_200_000L, "SaveA", "pc-win11"),
                        "ScreenA.qnt" to SaveFileEntry(pcScreen.size.toLong(), SaveSyncRules.sha256Hex(pcScreen), 1_700_000_200_000L, "SaveA", "pc-win11")
                    )
                )
            )
        )

        val outcome = engine.syncGame("Rance6", localDir)

        assertTrue(outcome.conflicts.isNotEmpty())
        assertArrayEquals(pcSave, File(localDir, "SaveA.asd").readBytes())
        assertArrayEquals(pcScreen, File(localDir, "ScreenA.qnt").readBytes())

        val localConflicts = File(localDir, ".backups").listFiles { _, name ->
            name.startsWith("conflict-") && name.contains("poco-f8-ultra") && name.endsWith("-SaveA.asd")
        }?.toList().orEmpty()
        assertEquals(1, localConflicts.size)
        assertArrayEquals("phone-older".toByteArray(), localConflicts[0].readBytes())

        val remoteConflictKey = remote.backups["Rance6"]!!.keys.firstOrNull {
            it.startsWith("conflict-") && it.contains("poco-f8-ultra") && it.endsWith("-SaveA.asd")
        }
        assertTrue("Expected remote conflict backup", remoteConflictKey != null)
        assertArrayEquals("phone-older".toByteArray(), remote.backups["Rance6"]!![remoteConflictKey])
    }

    @Test
    fun partialRemoteFileDefersWholeSlotGroupWithoutCorruptingLocal() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        writeLocal(localDir, "SaveA.asd", "local-intact".toByteArray(), 1_700_000_000_000L)
        writeLocal(localDir, "ScreenA.qnt", "local-screen".toByteArray(), 1_700_000_000_000L)
        engine.syncGame("Rance6", localDir)

        // Remote manifest declares new SaveA + ScreenA + Progress, but ScreenA is partial/corrupt
        val newSaveA = "remote-v2-save-a".toByteArray()
        val fullScreenA = "remote-v2-screen-a-full".toByteArray()
        val newProg = "remote-v2-prog".toByteArray()
        remote.uploadFile("Rance6", "SaveA.asd", newSaveA)
        remote.uploadFile("Rance6", "ScreenA.qnt", "truncated".toByteArray())
        remote.uploadFile("Rance6", "Progress.asd", newProg)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    version = 1,
                    game = "Rance6",
                    updatedAt = "2026-12-29T18:00:00Z",
                    files = mapOf(
                        "SaveA.asd" to SaveFileEntry(newSaveA.size.toLong(), SaveSyncRules.sha256Hex(newSaveA), 1_700_000_050_000L, "SaveA", "pc-win11"),
                        "ScreenA.qnt" to SaveFileEntry(fullScreenA.size.toLong(), SaveSyncRules.sha256Hex(fullScreenA), 1_700_000_050_000L, "SaveA", "pc-win11"),
                        "Progress.asd" to SaveFileEntry(newProg.size.toLong(), SaveSyncRules.sha256Hex(newProg), 1_700_000_050_000L, null, "pc-win11")
                    )
                )
            )
        )

        val outcome = engine.syncGame("Rance6", localDir)

        assertTrue(outcome.deferred.contains("SaveA.asd") || outcome.deferred.contains("ScreenA.qnt"))
        assertArrayEquals("local-intact".toByteArray(), File(localDir, "SaveA.asd").readBytes())
        assertArrayEquals("local-screen".toByteArray(), File(localDir, "ScreenA.qnt").readBytes())
        assertArrayEquals(newProg, File(localDir, "Progress.asd").readBytes())

        // Once remote completes ScreenA, next sync pulls whole group
        remote.uploadFile("Rance6", "ScreenA.qnt", fullScreenA)
        val outcome2 = engine.syncGame("Rance6", localDir)
        assertTrue(outcome2.deferred.isEmpty())
        assertArrayEquals(newSaveA, File(localDir, "SaveA.asd").readBytes())
        assertArrayEquals(fullScreenA, File(localDir, "ScreenA.qnt").readBytes())
    }

    @Test
    fun noOpSyncDoesNotRewriteRemoteManifest() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        writeLocal(localDir, "SaveA.asd", "save-a".toByteArray(), 1_700_000_000_000L)
        engine.syncGame("Rance6", localDir)
        val writesAfterInitial = remote.manifestWriteCount

        val second = engine.syncGame("Rance6", localDir)
        assertTrue(second.pushed.isEmpty())
        assertTrue(second.pulled.isEmpty())
        assertEquals(writesAfterInitial, remote.manifestWriteCount)
    }

    @Test
    fun pullOnlyModePullsRemoteAndNeverUploadsLocalChanges() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        // Remote has Slot B; local has unsynced Slot A
        val remoteB = "pc-slot-b".toByteArray()
        remote.uploadFile("Rance6", "SaveB.asd", remoteB)
        remote.writeManifest(
            "Rance6",
            SaveSyncCodec.encodeManifest(
                SyncManifest(
                    version = 1,
                    game = "Rance6",
                    updatedAt = "2026-12-29T18:00:00Z",
                    files = mapOf(
                        "SaveB.asd" to SaveFileEntry(remoteB.size.toLong(), SaveSyncRules.sha256Hex(remoteB), 1_700_000_050_000L, "SaveB", "pc-win11")
                    )
                )
            )
        )
        val writesBefore = remote.manifestWriteCount
        writeLocal(localDir, "SaveA.asd", "phone-unsynced-a".toByteArray(), 1_700_000_060_000L)

        val outcome = engine.syncGame("Rance6", localDir, pullOnly = true)

        assertEquals(listOf("SaveB.asd"), outcome.pulled)
        assertTrue(outcome.pushed.isEmpty())
        assertTrue("SaveA.asd" in outcome.deferred)
        assertEquals(writesBefore, remote.manifestWriteCount)
        assertArrayEquals(remoteB, File(localDir, "SaveB.asd").readBytes())
        assertFalse("SaveA.asd" in remote.files["Rance6"]!!.keys)
    }

    @Test
    fun corruptRemoteManifestDefersSafelyWithoutClobberingLocal() {
        val localDir = tempFolder.newFolder("SaveData")
        val remote = FakeRemoteSaveStore()
        val engine = SaveSyncEngine(remote = remote, deviceId = "poco-f8-ultra")

        writeLocal(localDir, "SaveA.asd", "local-good".toByteArray(), 1_700_000_000_000L)
        remote.manifests["Rance6"] = "{corrupt-json"

        val outcome = engine.syncGame("Rance6", localDir)
        assertTrue(SaveSyncRules.MANIFEST_FILENAME in outcome.deferred)
        assertArrayEquals("local-good".toByteArray(), File(localDir, "SaveA.asd").readBytes())
    }
}
