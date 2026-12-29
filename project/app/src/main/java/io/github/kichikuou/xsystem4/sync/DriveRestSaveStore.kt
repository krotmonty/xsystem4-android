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
    devFolderId: String = SaveSyncRules.DEFAULT_DEV_FOLDER_ID
) : RemoteSaveStore {

    private val rootDevFolderId: String
    private val folderIdCache = ConcurrentHashMap<String, String>()

    init {
        val cleaned = devFolderId.trim()
        require(cleaned.isNotEmpty()) { "Dev folder ID must not be blank" }
        require(cleaned.lowercase(Locale.ROOT) !in SaveSyncRules.FORBIDDEN_SEGMENTS) {
            "Refusing forbidden Drive root folder: $cleaned"
        }
        rootDevFolderId = cleaned
    }

    override fun readManifest(gameKey: String): String? {
        val bytes = downloadFile(gameKey, SaveSyncRules.MANIFEST_FILENAME) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    override fun writeManifest(gameKey: String, json: String) {
        val folderId = ensureGameFolder(gameKey)
        upsertFile(
            parentId = folderId,
            filename = SaveSyncRules.MANIFEST_FILENAME,
            mimeType = "application/json",
            bytes = json.toByteArray(Charsets.UTF_8)
        )
    }

    override fun downloadFile(gameKey: String, filename: String): ByteArray? {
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
        val safeName = validateRemoteFilename(filename)
        val folderId = ensureGameFolder(gameKey)
        upsertFile(folderId, safeName, "application/octet-stream", bytes)
    }

    override fun uploadBackup(gameKey: String, filename: String, bytes: ByteArray) {
        val safeName = validateRemoteFilename(filename)
        val backupsFolderId = ensureBackupsFolder(gameKey)
        upsertFile(backupsFolderId, safeName, "application/octet-stream", bytes)
    }

    override fun prunePreBackups(gameKey: String, keepNewest: Int) {
        val limit = keepNewest.coerceAtLeast(0)
        val backupsFolderId = ensureBackupsFolder(gameKey)
        val query = "'${DriveQueryHelper.escapeQueryValue(backupsFolderId)}' in parents " +
            "and trashed = false and mimeType != '$FOLDER_MIME' and name contains 'pre-'"
        val entries = listFiles(query, pageSize = 200)
            .filter { it.name.startsWith("pre-") && !it.name.startsWith("conflict-") }
            .sortedWith(compareBy<DriveFileMeta> { it.modifiedTime }.thenBy { it.name })
        if (entries.size <= limit) return
        val stale = entries.take(entries.size - limit)
        for (item in stale) {
            try {
                withAuthRetry { token ->
                    val (code, _) = executeRequest("DELETE", "$FILES_API/${item.id}", token)
                    if (code == 401) throw UnauthorizedRetryException()
                }
            } catch (_: IOException) {
                // Best-effort pruning; never fail sync.
            }
        }
    }

    private fun validateRemoteFilename(filename: String): String {
        if (filename == SaveSyncRules.MANIFEST_FILENAME) return filename
        return SaveSyncRules.validateFilename(filename)
    }

    private fun ensureGameFolder(gameKey: String): String {
        val safeKey = SaveSyncRules.sanitizeGameKey(gameKey)
        val cacheKey = "game:$safeKey"
        folderIdCache[cacheKey]?.let { return it }

        val gameSavesId = folderIdCache.getOrPut("root:GameSaves") {
            ensureFolder(rootDevFolderId, "GameSaves")
        }
        val xsystem4Id = folderIdCache.getOrPut("root:xsystem4") {
            ensureFolder(gameSavesId, "xsystem4")
        }
        val gameId = ensureFolder(xsystem4Id, safeKey)
        folderIdCache[cacheKey] = gameId
        return gameId
    }

    private fun ensureBackupsFolder(gameKey: String): String {
        val safeKey = SaveSyncRules.sanitizeGameKey(gameKey)
        val cacheKey = "backups:$safeKey"
        folderIdCache[cacheKey]?.let { return it }
        val gameFolderId = ensureGameFolder(safeKey)
        val backupsId = ensureFolder(gameFolderId, SaveSyncRules.BACKUPS_DIRNAME)
        folderIdCache[cacheKey] = backupsId
        return backupsId
    }

    private fun ensureFolder(parentId: String, name: String): String {
        findFileId(parentId, name, onlyFolders = true)?.let { return it }
        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", FOLDER_MIME)
            .put("parents", JSONArray().put(parentId))
            .toString()
            .toByteArray(Charsets.UTF_8)

        return withAuthRetry { token ->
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
    }

    private fun findFileId(parentId: String, name: String, onlyFolders: Boolean): String? {
        val mimeFilter = if (onlyFolders) {
            "mimeType = '$FOLDER_MIME'"
        } else {
            "mimeType != '$FOLDER_MIME'"
        }
        val query = "'${DriveQueryHelper.escapeQueryValue(parentId)}' in parents " +
            "and name = '${DriveQueryHelper.escapeQueryValue(name)}' " +
            "and $mimeFilter and trashed = false"
        return listFiles(query, pageSize = 5).firstOrNull()?.id
    }

    private data class DriveFileMeta(
        val id: String,
        val name: String,
        val modifiedTime: String
    )

    private fun listFiles(query: String, pageSize: Int): List<DriveFileMeta> {
        val encodedQ = URLEncoder.encode(query, "UTF-8")
        val encodedFields = URLEncoder.encode("files(id,name,modifiedTime)", "UTF-8")
        val encodedOrder = URLEncoder.encode("modifiedTime desc", "UTF-8")
        val url = "$FILES_API?q=$encodedQ&fields=$encodedFields&orderBy=$encodedOrder" +
            "&pageSize=$pageSize&spaces=drive"
        return withAuthRetry { token ->
            val (code, bytes) = executeRequest("GET", url, token)
            when (code) {
                200 -> {
                    val arr = JSONObject(String(bytes, Charsets.UTF_8)).optJSONArray("files")
                        ?: return@withAuthRetry emptyList()
                    val result = ArrayList<DriveFileMeta>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id", "")
                        if (id.isEmpty()) continue
                        result.add(
                            DriveFileMeta(
                                id = id,
                                name = obj.optString("name", ""),
                                modifiedTime = obj.optString("modifiedTime", "")
                            )
                        )
                    }
                    result
                }
                401 -> throw UnauthorizedRetryException()
                else -> throw IOException("Drive file listing failed (HTTP $code)")
            }
        }
    }

    private fun upsertFile(
        parentId: String,
        filename: String,
        mimeType: String,
        bytes: ByteArray
    ) {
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
            return
        }

        val boundary = "xsystem4_${UUID.randomUUID().toString().replace("-", "")}"
        val metadata = JSONObject()
            .put("name", filename)
            .put("parents", JSONArray().put(parentId))
            .toString()
        val multipart = DriveQueryHelper.buildMultipartBody(boundary, metadata, mimeType, bytes)
        withAuthRetry { token ->
            val (code, _) = executeRequest(
                method = "POST",
                url = "$UPLOAD_API?uploadType=multipart&fields=id",
                token = token,
                contentType = "multipart/related; boundary=$boundary",
                body = multipart
            )
            when (code) {
                200, 201 -> Unit
                401 -> throw UnauthorizedRetryException()
                else -> throw IOException("Drive upload failed for $filename (HTTP $code)")
            }
        }
    }

    private class UnauthorizedRetryException : IOException("HTTP 401")

    private fun <T> withAuthRetry(block: (String) -> T): T {
        val firstToken = auth.getValidAccessToken(forceRefresh = false)
        return try {
            block(firstToken)
        } catch (_: UnauthorizedRetryException) {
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
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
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
            code to responseBytes
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val FILES_API = "https://www.googleapis.com/drive/v3/files"
        private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
    }
}
