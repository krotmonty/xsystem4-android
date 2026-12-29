package io.github.kichikuou.xsystem4.sync

interface RemoteSaveStore {
    fun readManifest(gameKey: String): String?
    fun writeManifest(gameKey: String, json: String)
    fun downloadFile(gameKey: String, filename: String): ByteArray?
    fun uploadFile(gameKey: String, filename: String, bytes: ByteArray)
    fun uploadBackup(gameKey: String, filename: String, bytes: ByteArray)
    fun prunePreBackups(gameKey: String, keepNewest: Int)
}
