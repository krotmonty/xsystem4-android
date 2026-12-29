package io.github.kichikuou.xsystem4.sync

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class SaveFileEntry(
    val size: Long,
    val sha256: String,
    val mtimeMs: Long,
    val group: String? = null,
    val device: String? = null
)

data class SyncManifest(
    val version: Int = 1,
    val game: String,
    val updatedAt: String,
    val files: Map<String, SaveFileEntry>
)

data class SyncState(
    val version: Int = 1,
    val files: Map<String, SaveFileEntry>
)

data class SyncOutcome(
    val gameKey: String,
    val pushed: List<String>,
    val pulled: List<String>,
    val conflicts: List<String>,
    val deferred: List<String>,
    val unchanged: List<String>
)

enum class SyncBadge {
    NOT_CONNECTED,
    SYNCED,
    PENDING,
    OFFLINE,
    CONFLICT_BACKED_UP,
    ERROR
}

object SaveSyncRules {
    const val DEFAULT_DEV_FOLDER_ID = "1-yd47QlgLCRjR1ojJ3zhf9tEXrpFYaCB"
    const val MANIFEST_FILENAME = "sync-manifest.json"
    const val STATE_FILENAME = ".sync-state.json"
    const val BACKUPS_DIRNAME = ".backups"
    const val MAX_PRE_BACKUPS = 30
    const val MAX_CONFLICT_BACKUPS = 30

    val FORBIDDEN_SEGMENTS = setOf("_sync", "_tracker", "_bugnet_relay")

    private val FORBIDDEN_GAME_KEYS = FORBIDDEN_SEGMENTS + ".backups"
    private val INCLUDED_EXTENSIONS = setOf(".asd", ".qnt", ".sav", ".rsm", ".json")
    private val DEFAULT_EXCLUDED_FILENAMES = setOf(
        "volume.sav",
        "drawsetting.cof",
        "config.asd",
        MANIFEST_FILENAME,
        STATE_FILENAME
    )
    private val PREFERRED_MTIME_EXTENSIONS = setOf(".asd", ".rsm")

    // Mirrors pc-sync/sync-saves.py: [\s\\/:*?"<>|\x00-\x1f\x7f]
    private val UNSAFE_CHARS = Regex("[\\s\\\\/:*?\"<>|\\x00-\\x1f\\x7f]")
    private val SLOT_GROUP = Regex(
        "^(?:Save|Screen)([A-Za-z0-9_-]+)\\.(?:asd|qnt|rsm)$",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val DEVICE_SAFE = Regex("[^A-Za-z0-9_-]+")
    private val SHA256_LOWER = Regex("^[0-9a-f]{64}$")

    fun validateSafeLocalDir(dir: File): File {
        checkPathSegments(dir.absolutePath)
        checkPathSegments(dir.canonicalPath)
        return File(dir.canonicalPath)
    }

    private fun checkPathSegments(path: String) {
        for (segment in path.split('/', '\\')) {
            if (segment.lowercase(Locale.ROOT) in FORBIDDEN_SEGMENTS) {
                throw IllegalArgumentException("Refusing forbidden path segment: '$segment'")
            }
        }
    }

    fun sanitizeGameKey(raw: String): String {
        val cleaned = UNSAFE_CHARS.replace(raw.trim(), "").trim('.')
        if (cleaned.isEmpty() ||
            cleaned.lowercase(Locale.ROOT) in FORBIDDEN_GAME_KEYS ||
            ".." in cleaned
        ) {
            throw IllegalArgumentException("Invalid or forbidden game key: '$raw'")
        }
        return cleaned
    }

    fun validateFilename(name: String): String {
        if (name.isEmpty() ||
            name.startsWith(".") ||
            '/' in name ||
            '\\' in name ||
            ".." in name ||
            UNSAFE_CHARS.containsMatchIn(name) ||
            name != name.trim()
        ) {
            throw IllegalArgumentException("Unsafe filename: '$name'")
        }
        return name
    }

    fun detectSlotGroup(name: String): String? {
        val match = SLOT_GROUP.matchEntire(name) ?: return null
        return "Save" + match.groupValues[1]
    }

    fun isEligibleFilename(name: String, extraExcludes: Set<String> = emptySet()): Boolean {
        try {
            validateFilename(name)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val low = name.lowercase(Locale.ROOT)
        if (low in DEFAULT_EXCLUDED_FILENAMES || low.endsWith(".tmp") || low.startsWith(".")) {
            return false
        }
        val dot = low.lastIndexOf('.')
        if (dot < 0 || low.substring(dot) !in INCLUDED_EXTENSIONS) {
            return false
        }
        for (pattern in extraExcludes) {
            if (globMatch(low, pattern)) return false
        }
        return true
    }

    fun isPreferredMtimeFilename(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        return dot >= 0 && name.substring(dot).lowercase(Locale.ROOT) in PREFERRED_MTIME_EXTENSIONS
    }

    fun sanitizeDeviceTag(raw: String?, fallback: String = "android"): String {
        if (raw.isNullOrBlank()) return fallback
        val cleaned = DEVICE_SAFE.replace(raw.trim(), "-").trim('-')
        return cleaned.ifEmpty { fallback }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
        }
        return hex.toString()
    }

    fun isValidSha256Hex(value: String): Boolean = SHA256_LOWER.matches(value)

    fun utcIsoNow(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = UTC
        return fmt.format(Date())
    }

    fun utcStampNow(): String {
        val fmt = SimpleDateFormat("yyyyMMdd'T'HHmmssSSSSSS'Z'", Locale.US)
        fmt.timeZone = UTC
        return fmt.format(Date())
    }

    private fun globMatch(nameLower: String, pattern: String): Boolean {
        val regexBody = StringBuilder("^")
        for (ch in pattern.lowercase(Locale.ROOT)) {
            when (ch) {
                '*' -> regexBody.append(".*")
                '?' -> regexBody.append('.')
                else -> {
                    if (ch in "\\.[]{}()^$|+") regexBody.append('\\')
                    regexBody.append(ch)
                }
            }
        }
        regexBody.append('$')
        return Regex(regexBody.toString()).matches(nameLower)
    }

    private const val HEX_DIGITS = "0123456789abcdef"
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")
}

object SaveSyncCodec {
    private const val MANIFEST_VERSION = 1

    fun parseManifest(raw: String?): SyncManifest? {
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(raw)
            if (obj.optInt("version", -1) != MANIFEST_VERSION) return null
            val game = if (obj.isNull("game")) "" else obj.optString("game", "")
            val updatedAt = if (obj.isNull("updated_at")) "" else obj.optString("updated_at", "")
            SyncManifest(
                version = MANIFEST_VERSION,
                game = game,
                updatedAt = updatedAt,
                files = parseEntries(obj.optJSONObject("files"))
            )
        } catch (_: JSONException) {
            null
        }
    }

    fun encodeManifest(manifest: SyncManifest): String {
        val filesObj = JSONObject()
        for (name in manifest.files.keys.sorted()) {
            val entry = manifest.files.getValue(name)
            filesObj.put(
                name,
                JSONObject()
                    .put("size", entry.size)
                    .put("sha256", entry.sha256)
                    .put("mtime_ms", entry.mtimeMs)
                    .put("device", entry.device ?: JSONObject.NULL)
                    .put("group", entry.group ?: JSONObject.NULL)
            )
        }
        return JSONObject()
            .put("version", manifest.version)
            .put("game", manifest.game)
            .put("updated_at", manifest.updatedAt)
            .put("files", filesObj)
            .toString()
    }

    fun parseState(raw: String?): SyncState? {
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(raw)
            if (obj.optInt("version", -1) != MANIFEST_VERSION) return null
            SyncState(
                version = MANIFEST_VERSION,
                files = parseEntries(obj.optJSONObject("files"))
            )
        } catch (_: JSONException) {
            null
        }
    }

    fun encodeState(state: SyncState): String {
        val filesObj = JSONObject()
        for (name in state.files.keys.sorted()) {
            val entry = state.files.getValue(name)
            filesObj.put(
                name,
                JSONObject()
                    .put("sha256", entry.sha256)
                    .put("size", entry.size)
                    .put("mtime_ms", entry.mtimeMs)
                    .put("group", entry.group ?: JSONObject.NULL)
            )
        }
        return JSONObject()
            .put("version", state.version)
            .put("files", filesObj)
            .toString()
    }

    private fun parseEntries(raw: JSONObject?): Map<String, SaveFileEntry> {
        if (raw == null) return emptyMap()
        val entries = LinkedHashMap<String, SaveFileEntry>()
        val keys = raw.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            if (!SaveSyncRules.isEligibleFilename(name)) continue
            val meta = try {
                raw.optJSONObject(name)
            } catch (_: JSONException) {
                null
            } ?: continue
            val sha256 = if (meta.isNull("sha256")) {
                ""
            } else {
                meta.optString("sha256", "").lowercase(Locale.ROOT)
            }
            if (!SaveSyncRules.isValidSha256Hex(sha256)) continue
            val size = meta.optLong("size", 0L)
            val mtimeMs = meta.optLong("mtime_ms", 0L)
            val group = if (meta.isNull("group")) null else (meta.opt("group") as? String)
            val device = if (meta.isNull("device")) null else (meta.opt("device") as? String)
            entries[name] = SaveFileEntry(
                size = size,
                sha256 = sha256,
                mtimeMs = mtimeMs,
                group = group ?: SaveSyncRules.detectSlotGroup(name),
                device = device
            )
        }
        return entries
    }
}
