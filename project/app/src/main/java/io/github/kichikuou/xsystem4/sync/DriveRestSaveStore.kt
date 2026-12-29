package io.github.kichikuou.xsystem4.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

object DriveQueryHelper {
    fun escapeQueryValue(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    fun buildMultipartBody(
        boundary: String,
        metadataJson: String,
        mimeType: String,
        payload: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream(metadataJson.length + payload.size + 256)
        val part1 = "--$boundary\r\n" +
            "Content-Type: application/json; charset=UTF-8\r\n\r\n" +
            metadataJson + "\r\n" +
            "--$boundary\r\n" +
            "Content-Type: $mimeType\r\n\r\n"
        out.write(part1.toByteArray(Charsets.UTF_8))
        out.write(payload)
        out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }
}

class DriveRestSaveStore(
    private val auth: DriveAuthManager,
    devFolderId: String = SaveSyncRules.DEFAULT_DEV_FOLDER_ID,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val shouldCancel: () -> Boolean = { false }
) : RemoteSaveStore {

    private val rootDevFolderId: String

    init {
        val cleaned = devFolderId.trim()
        require(cleaned.isNotEmpty()) { "Dev folder ID must not be blank" }
        require(cleaned.lowercase(Locale.ROOT) !in SaveSyncRules.FORBIDDEN_SEGMENTS) {
            "Refusing forbidden Drive root folder: $cleaned"
        }
        rootDevFolderId = cleaned
    }

    private fun checkCancelled() {
        if (shouldCancel()) {
            throw CancellationException("Drive save sync cancelled")
        }
    }

    private fun cacheKey(key: String): String = "$rootDevFolderId:$key"

    override fun readManifest(gameKey: String): String? {
        checkCancelled()
        val bytes = downloadFile(gameKey, SaveSyncRules.MANIFEST_FILENAME) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    override fun readManifestWithRevision(gameKey: String): Pair<String?, String?> {
        checkCancelled()
        val folderId = ensureGameFolder(gameKey)
        val meta = findFileMeta(folderId, SaveSyncRules.MANIFEST_FILENAME, onlyFolders = false)
            ?: return null to null
        val bytes = withAuthRetry { token ->
            val (code, data) = executeRequest("GET", "$FILES_API/${meta.id}?alt=media", token)
            when (code) {
                200 -> data
                404 -> null
                401 -> throw UnauthorizedRetryException()
                else -> throw IOException("Drive manifest download failed (HTTP $code)")
            }
        } ?: return null to null
        val revision = meta.headRevisionId.ifEmpty { meta.modifiedTime }.ifEmpty { null }
        return String(bytes, Charsets.UTF_8) to revision
    }

    override fun writeManifest(gameKey: String, json: String) {
        checkCancelled()
        val folderId = ensureGameFolder(gameKey)
        upsertFile(
            parentId = folderId,
            filename = SaveSyncRules.MANIFEST_FILENAME,
            mimeType = "application/json",
            bytes = json.toByteArray(Charsets.UTF_8)
        )
    }

    override fun writeManifestIfUnchanged(
        gameKey: String,
        json: String,
        expectedRevision: String?
    ): Boolean {
        checkCancelled()
        val folderId = ensureGameFolder(gameKey)
        return synchronized(driveStructLock) {
            checkCancelled()
            val current = findFileMeta(folderId, SaveSyncRules.MANIFEST_FILENAME, onlyFolders = false)
            val actualRevision = current?.let { it.headRevisionId.ifEmpty { it.modifiedTime } }
            if (expectedRevision == null) {
                if (current != null) {
                    // Another device created sync-manifest.json concurrently; re-read and merge.
                    return@synchronized false
                }
            } else if (actualRevision != expectedRevision) {
                return@synchronized false
            }
            val bytes = json.toByteArray(Charsets.UTF_8)
            if (current != null) {
                val writtenRevision = withAuthRetry { token ->
                    // POST + X-HTTP-Method-Override: PATCH for full Android API 21..36 compatibility.
                    val (code, resp) = executeRequest(
                        method = "POST",
                        url = "$UPLOAD_API/${current.id}?uploadType=media&fields=id,headRevisionId,modifiedTime",
                        token = token,
                        contentType = "application/json",
                        body = bytes,
                        extraHeaders = mapOf("X-HTTP-Method-Override" to "PATCH")
                    )
                    when (code) {
                        200, 201 -> {
                            val obj = JSONObject(String(resp, Charsets.UTF_8))
                            obj.optString("headRevisionId", "").ifEmpty {
                                obj.optString("modifiedTime", "")
                            }.ifEmpty { null }
                        }
                        401 -> throw UnauthorizedRetryException()
                        else -> throw IOException("Drive conditional manifest update failed (HTTP $code)")
                    }
                }
                if (writtenRevision != null) {
                    val verify = findFileMeta(folderId, SaveSyncRules.MANIFEST_FILENAME, onlyFolders = false)
                    val verifyRev = verify?.let { it.headRevisionId.ifEmpty { it.modifiedTime } }
                    if (verifyRev != null && verifyRev != writtenRevision) {
                        return@synchronized false
                    }
                }
            } else {
                upsertFile(folderId, SaveSyncRules.MANIFEST_FILENAME, "application/json", bytes)
            }
            true
        }
    }

    override fun downloadFile(gameKey: String, filename: String): ByteArray? {
        checkCancelled()
        val safeName = validateRemoteFilename(filename)
        val folderId = ensureGameFolder(gameKey)
        val fileId = findFileId(folderId, safeName, onlyFolders = false) ?: return null
        return withAuthRetry { token ->
            val url = "$FILES_API/$fileId?alt=media"
            val (code, bytes) = executeRequest("GET", url, token)
            when (code) {
                200 -> bytes
                404 -> null
                401 -> throw UnauthorizedRetryException()
                else -> throw IOException("Drive download failed for $safeName (HTTP $code)")
            }
        }
    }

    override fun uploadFile(gameKey: String, filename: String, bytes: ByteArray) {
        checkCancelled()
        val safeName = validateRemoteFilename(filename)
        val folderId = ensureGameFolder(gameKey)
        upsertFile(folderId, safeName, "application/octet-stream", bytes)
    }

    override fun uploadBackup(gameKey: String, filename: String, bytes: ByteArray) {
        checkCancelled()
        val safeName = validateRemoteFilename(filename)
        val backupsFolderId = ensureBackupsFolder(gameKey)
        upsertFile(backupsFolderId, safeName, "application/octet-stream", bytes)
    }

    override fun prunePreBackups(gameKey: String, keepNewest: Int) {
        checkCancelled()
        val limit = keepNewest.coerceAtLeast(0)
        val backupsFolderId = ensureBackupsFolder(gameKey)
        val query = "'${DriveQueryHelper.escapeQueryValue(backupsFolderId)}' in parents " +
            "and trashed = false and mimeType != '$FOLDER_MIME'"
        val entries = listFiles(query, pageSize = 200)
            .filter { it.name.startsWith("pre-") || it.name.startsWith("conflict-") }
        val stale = pruneNames(entries, "pre-", limit) +
            pruneNames(entries, "conflict-", SaveSyncRules.MAX_CONFLICT_BACKUPS)
        for (item in stale.distinctBy { it.id }) {
            checkCancelled()
            try {
                withAuthRetry { token ->
                    val (code, _) = executeRequest("DELETE", "$FILES_API/${item.id}", token)
                    if (code == 401) throw UnauthorizedRetryException()
                }
            } catch (e: DriveAuthRequiredException) {
                throw e
            } catch (_: IOException) {
                // Best-effort pruning; never fail sync.
            }
        }
    }

    private fun pruneNames(
        entries: List<DriveFileMeta>,
        prefix: String,
        keepNewest: Int
    ): List<DriveFileMeta> = entries
        .filter { it.name.startsWith(prefix) }
        .sortedWith(compareBy<DriveFileMeta> { it.modifiedTime }.thenBy { it.name })
        .dropLast(keepNewest)

    private fun validateRemoteFilename(filename: String): String {
        if (filename == SaveSyncRules.MANIFEST_FILENAME) return filename
        return SaveSyncRules.validateFilename(filename)
    }

    private fun ensureGameFolder(gameKey: String): String = synchronized(driveStructLock) {
        checkCancelled()
        val safeKey = SaveSyncRules.sanitizeGameKey(gameKey)
        val key = cacheKey("game:$safeKey")
        folderIdCache[key]?.let { return@synchronized it }
        val gameSavesId = ensureFolderCached("root:GameSaves", rootDevFolderId, "GameSaves")
        val xsystem4Id = ensureFolderCached("root:xsystem4", gameSavesId, "xsystem4")
        val gameId = ensureFolder(xsystem4Id, safeKey)
        folderIdCache[key] = gameId
        gameId
    }

    private fun ensureBackupsFolder(gameKey: String): String = synchronized(driveStructLock) {
        checkCancelled()
        val safeKey = SaveSyncRules.sanitizeGameKey(gameKey)
        val key = cacheKey("backups:$safeKey")
        folderIdCache[key]?.let { return@synchronized it }
        val gameFolderId = ensureGameFolder(safeKey)
        val backupsId = ensureFolder(gameFolderId, SaveSyncRules.BACKUPS_DIRNAME)
        folderIdCache[key] = backupsId
        backupsId
    }

    private fun ensureFolderCached(suffix: String, parentId: String, name: String): String {
        val key = cacheKey(suffix)
        folderIdCache[key]?.let { return it }
        val id = ensureFolder(parentId, name)
        folderIdCache[key] = id
        return id
    }

    private fun ensureFolder(parentId: String, name: String): String {
        findFileId(parentId, name, onlyFolders = true)?.let { return it }
        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", FOLDER_MIME)
            .put("parents", JSONArray().put(parentId))
            .toString()
            .toByteArray(Charsets.UTF_8)

        val createdId = withAuthRetry { token ->
            val (code, bytes) = executeRequest(
                method = "POST",
                url = "$FILES_API?fields=id",
                token = token,
                contentType = "application/json; charset=UTF-8",
                body = metadata
            )
            when (code) {
                200, 201 -> JSONObject(String(bytes, Charsets.UTF_8)).getString("id")
                401 -> throw UnauthorizedRetryException()
                else -> throw IOException("Failed to create Drive folder '$name' (HTTP $code)")
            }
        }
        return deduplicateCreated(parentId, name, onlyFolders = true, createdId)
    }

    private fun findFileMeta(
        parentId: String,
        name: String,
        onlyFolders: Boolean
    ): DriveFileMeta? = listFiles(buildNameQuery(parentId, name, onlyFolders), pageSize = 20)
        .firstOrNull()

    private fun findFileId(parentId: String, name: String, onlyFolders: Boolean): String? =
        findFileMeta(parentId, name, onlyFolders)?.id

    private fun buildNameQuery(parentId: String, name: String, onlyFolders: Boolean): String {
        val mimeFilter = if (onlyFolders) {
            "mimeType = '$FOLDER_MIME'"
        } else {
            "mimeType != '$FOLDER_MIME'"
        }
        return "'${DriveQueryHelper.escapeQueryValue(parentId)}' in parents " +
            "and name = '${DriveQueryHelper.escapeQueryValue(name)}' " +
            "and $mimeFilter and trashed = false"
    }

    private fun deduplicateCreated(
        parentId: String,
        name: String,
        onlyFolders: Boolean,
        createdId: String
    ): String {
        val matches = listFiles(buildNameQuery(parentId, name, onlyFolders), pageSize = 100)
        if (matches.size <= 1) return createdId
        val winner = matches.first().id
        if (winner != createdId && matches.any { it.id == createdId }) {
            bestEffortDelete(createdId)
        }
        return winner
    }

    private fun bestEffortDelete(fileId: String) {
        try {
            withAuthRetry { token ->
                val (code, _) = executeRequest("DELETE", "$FILES_API/$fileId", token)
                if (code == 401) throw UnauthorizedRetryException()
            }
        } catch (e: DriveAuthRequiredException) {
            throw e
        } catch (_: IOException) {
            // Best-effort duplicate cleanup; never fail sync.
        }
    }

    private data class DriveFileMeta(
        val id: String,
        val name: String,
        val modifiedTime: String,
        val createdTime: String = "",
        val headRevisionId: String = ""
    )

    private fun listFiles(query: String, pageSize: Int): List<DriveFileMeta> {
        val result = ArrayList<DriveFileMeta>()
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val encodedFields = URLEncoder.encode(
            "files(id,name,modifiedTime,createdTime,headRevisionId),nextPageToken",
            "UTF-8"
        )
        // Drive v3 orderBy does not accept 'id'; request createdTime asc and apply the
        // deterministic createdTime asc, id asc tie-break client-side below.
        val encodedOrder = URLEncoder.encode("createdTime asc", "UTF-8")
        var pageToken: String? = null
        for (page in 0 until MAX_LIST_PAGES) {
            checkCancelled()
            var url = "$FILES_API?q=$encodedQ&fields=$encodedFields&orderBy=$encodedOrder" +
                "&pageSize=$pageSize&spaces=drive"
            if (pageToken != null) {
                url += "&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}"
            }
            val (items, next) = withAuthRetry { token ->
                val (code, bytes) = executeRequest("GET", url, token)
                when (code) {
                    200 -> {
                        val obj = JSONObject(String(bytes, Charsets.UTF_8))
                        val arr = obj.optJSONArray("files")
                        val list = ArrayList<DriveFileMeta>(arr?.length() ?: 0)
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val entry = arr.optJSONObject(i) ?: continue
                                val id = entry.optString("id", "")
                                if (id.isEmpty()) continue
                                list.add(
                                    DriveFileMeta(
                                        id = id,
                                        name = entry.optString("name", ""),
                                        modifiedTime = entry.optString("modifiedTime", ""),
                                        createdTime = entry.optString("createdTime", ""),
                                        headRevisionId = entry.optString("headRevisionId", "")
                                    )
                                )
                            }
                        }
                        list to obj.optString("nextPageToken", "").ifEmpty { null }
                    }
                    401 -> throw UnauthorizedRetryException()
                    else -> throw IOException("Drive file listing failed (HTTP $code)")
                }
            }
            result.addAll(items)
            if (next == null) {
                pageToken = null
                break
            }
            pageToken = next
        }
        if (pageToken != null) {
            throw IOException("Drive file listing exceeded $MAX_LIST_PAGES pages; aborting incomplete listing")
        }
        return result.sortedWith(compareBy<DriveFileMeta> { it.createdTime }.thenBy { it.id })
    }

    private fun upsertFile(
        parentId: String,
        filename: String,
        mimeType: String,
        bytes: ByteArray
    ) = synchronized(driveStructLock) {
        checkCancelled()
        val existingId = findFileId(parentId, filename, onlyFolders = false)
        if (existingId != null) {
            withAuthRetry { token ->
                // Use POST + X-HTTP-Method-Override: PATCH for full Android API 21..36 compatibility.
                val (code, _) = executeRequest(
                    method = "POST",
                    url = "$UPLOAD_API/$existingId?uploadType=media",
                    token = token,
                    contentType = mimeType,
                    body = bytes,
                    extraHeaders = mapOf("X-HTTP-Method-Override" to "PATCH")
                )
                when (code) {
                    200, 201 -> Unit
                    401 -> throw UnauthorizedRetryException()
                    else -> throw IOException("Drive update failed for $filename (HTTP $code)")
                }
            }
            return@synchronized
        }

        val boundary = "xsystem4_${UUID.randomUUID().toString().replace("-", "")}"
        val metadata = JSONObject()
            .put("name", filename)
            .put("parents", JSONArray().put(parentId))
            .toString()
        val multipart = DriveQueryHelper.buildMultipartBody(boundary, metadata, mimeType, bytes)
        val createdId = withAuthRetry { token ->
            val (code, response) = executeRequest(
                method = "POST",
                url = "$UPLOAD_API?uploadType=multipart&fields=id",
                token = token,
                contentType = "multipart/related; boundary=$boundary",
                body = multipart
            )
            when (code) {
                200, 201 -> JSONObject(String(response, Charsets.UTF_8)).optString("id", "")
                401 -> throw UnauthorizedRetryException()
                else -> throw IOException("Drive upload failed for $filename (HTTP $code)")
            }
        }
        if (createdId.isNotEmpty()) {
            val matches = listFiles(buildNameQuery(parentId, filename, onlyFolders = false), pageSize = 100)
            if (matches.size > 1) {
                val winner = matches.first().id
                if (winner != createdId) {
                    // Preserve our newly uploaded payload onto the canonical oldest file BEFORE
                    // deleting the duplicate we just created.
                    withAuthRetry { token ->
                        val (code, _) = executeRequest(
                            method = "POST",
                            url = "$UPLOAD_API/$winner?uploadType=media",
                            token = token,
                            contentType = mimeType,
                            body = bytes,
                            extraHeaders = mapOf("X-HTTP-Method-Override" to "PATCH")
                        )
                        when (code) {
                            200, 201 -> Unit
                            401 -> throw UnauthorizedRetryException()
                            else -> throw IOException("Drive dedup update failed for $filename (HTTP $code)")
                        }
                    }
                    if (matches.any { it.id == createdId }) {
                        bestEffortDelete(createdId)
                    }
                }
            }
        }
    }

    private class UnauthorizedRetryException : IOException("HTTP 401")

    private fun <T> withAuthRetry(block: (String) -> T): T {
        checkCancelled()
        val firstToken = auth.getValidAccessToken(forceRefresh = false)
        return try {
            block(firstToken)
        } catch (_: UnauthorizedRetryException) {
            checkCancelled()
            val freshToken = auth.getValidAccessToken(forceRefresh = true)
            block(freshToken)
        }
    }

    private fun executeRequest(
        method: String,
        url: String,
        token: String,
        contentType: String? = null,
        body: ByteArray? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, ByteArray> {
        checkCancelled()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
            setRequestProperty("Authorization", "Bearer $token")
            if (contentType != null) {
                setRequestProperty("Content-Type", contentType)
            }
            for ((k, v) in extraHeaders) {
                setRequestProperty(k, v)
            }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Length", body.size.toString())
            }
        }
        return try {
            if (body != null) {
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            checkCancelled()
            code to responseBytes
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val FILES_API = "https://www.googleapis.com/drive/v3/files"
        private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        internal const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        internal const val DEFAULT_READ_TIMEOUT_MS = 20_000
        internal const val PRELAUNCH_CONNECT_TIMEOUT_MS = 2_000
        internal const val PRELAUNCH_READ_TIMEOUT_MS = 2_500
        private const val MAX_LIST_PAGES = 20

        /** Process-wide mutex for Drive folder/file structure and cache. */
        internal val driveStructLock = Any()
        internal val folderIdCache = ConcurrentHashMap<String, String>()
    }
}
