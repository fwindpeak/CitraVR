// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.features.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBothDirectoryInformation
import com.hierynomus.msfscc.fileinformation.FileDirectoryInformation
import com.hierynomus.msfscc.fileinformation.FileDirectoryQueryableInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.paths.PathResolveException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.IOException
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import org.citra.citra_emu.model.Game
import org.citra.citra_emu.utils.Log

object SmbClientHelper {
    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val SO_TIMEOUT_SEC = 30L
    private const val BUFFER_SIZE = 256 * 1024 // 256 KiB

    private fun createClient(dfsEnabled: Boolean): SMBClient {
        val smbConfig = SmbConfig.builder()
            .withTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withSoTimeout(SO_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withMultiProtocolNegotiate(true)
            .withDfsEnabled(dfsEnabled)
            .build()
        return SMBClient(smbConfig)
    }

    private fun buildAuthCandidates(config: SmbServerConfig): List<AuthenticationContext> {
        if (config.guest || (config.username.isBlank() && config.password.isEmpty())) {
            // Try anonymous first (most Samba/NAS/macOS guest shares accept it),
            // then fall back to explicit "Guest" account.
            return listOf(AuthenticationContext.anonymous(), AuthenticationContext.guest())
        }
        return listOf(
            AuthenticationContext(
                config.username.trim(),
                config.password.toCharArray(),
                config.domain.trim()
            )
        )
    }

    private fun splitShareAndPrefix(rawShare: String): Pair<String, String> {
        val parts = rawShare.trim().replace('/', '\\').split('\\').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "" to ""
        return parts.first() to parts.drop(1).joinToString("\\")
    }

    fun normalizeRemotePath(path: String): String =
        path.replace('/', '\\')
            .split('\\')
            .filter { it.isNotEmpty() }
            .joinToString("\\")

    fun joinRemotePath(parent: String, child: String): String {
        val p = normalizeRemotePath(parent)
        val c = normalizeRemotePath(child)
        return when {
            p.isEmpty() -> c
            c.isEmpty() -> p
            else -> "$p\\$c"
        }
    }

    fun parentRemotePath(path: String): String {
        val clean = normalizeRemotePath(path)
        val idx = clean.lastIndexOf('\\')
        return if (idx < 0) "" else clean.substring(0, idx)
    }

    private fun <T> withShareInternal(
        config: SmbServerConfig,
        dfsEnabled: Boolean,
        block: (DiskShare, String) -> T
    ): T {
        val host = config.host.trim()
        val (shareName, sharePrefix) = splitShareAndPrefix(config.share)
        if (host.isEmpty()) {
            throw IOException("SMB host is empty")
        }
        if (shareName.isEmpty()) {
            throw IOException("SMB share name is empty")
        }

        createClient(dfsEnabled).use { client ->
            val connection: Connection = client.connect(host, config.port)
            connection.use { conn ->
                var lastAuthError: Exception? = null
                var authenticatedSession: Session? = null
                for (auth in buildAuthCandidates(config)) {
                    try {
                        authenticatedSession = conn.authenticate(auth)
                        break
                    } catch (e: Exception) {
                        lastAuthError = e
                    }
                }
                val session = authenticatedSession
                    ?: throw (lastAuthError ?: IOException("SMB authentication failed"))
                session.use { sess ->
                    val share = sess.connectShare(shareName) as? DiskShare
                        ?: throw IOException("Share \"$shareName\" is not a disk share")
                    share.use { diskShare ->
                        return block(diskShare, sharePrefix)
                    }
                }
            }
        }
    }

    private fun <T> withShare(config: SmbServerConfig, block: (DiskShare, String) -> T): T {
        return try {
            withShareInternal(config, dfsEnabled = false, block = block)
        } catch (e: SMBApiException) {
            if (e.status == NtStatus.STATUS_PATH_NOT_COVERED) {
                Log.info("[SMB] Retrying with DFS enabled for ${config.displayUrl}")
                withShareInternal(config, dfsEnabled = true, block = block)
            } else {
                throw e
            }
        } catch (e: PathResolveException) {
            Log.info("[SMB] Retrying with DFS enabled after PathResolveException: ${e.message}")
            withShareInternal(config, dfsEnabled = true, block = block)
        }
    }

    private fun queryDirectoryEntries(
        share: DiskShare,
        smbPath: String
    ): List<Triple<String, Long, Long>> {
        val listAccess = EnumSet.of(
            AccessMask.FILE_LIST_DIRECTORY,
            AccessMask.FILE_READ_ATTRIBUTES
        )

        fun <T : FileDirectoryQueryableInformation> tryQuery(
            clazz: Class<T>,
            accessMask: EnumSet<AccessMask>?,
            extract: (T) -> Triple<String, Long, Long>
        ): List<Triple<String, Long, Long>> {
            val rows = share.list(smbPath, clazz, null, accessMask)
            return rows.mapNotNull { info ->
                val item = extract(info)
                if (item.first.isEmpty() || item.first == "." || item.first == "..") null else item
            }
        }

        val attempts: List<() -> List<Triple<String, Long, Long>>> = listOf(
            {
                tryQuery(FileIdBothDirectoryInformation::class.java, listAccess) { info ->
                    Triple(info.fileName.orEmpty(), info.fileAttributes, info.endOfFile)
                }
            },
            {
                tryQuery(FileBothDirectoryInformation::class.java, listAccess) { info ->
                    Triple(info.fileName.orEmpty(), info.fileAttributes, info.endOfFile)
                }
            },
            {
                tryQuery(FileDirectoryInformation::class.java, listAccess) { info ->
                    Triple(info.fileName.orEmpty(), info.fileAttributes, info.endOfFile)
                }
            },
            {
                tryQuery(FileIdBothDirectoryInformation::class.java, null) { info ->
                    Triple(info.fileName.orEmpty(), info.fileAttributes, info.endOfFile)
                }
            }
        )

        var lastError: Exception? = null
        for ((idx, attempt) in attempts.withIndex()) {
            try {
                return attempt()
            } catch (e: SMBApiException) {
                lastError = e
                val retryable = e.status == NtStatus.STATUS_INVALID_PARAMETER ||
                    e.status == NtStatus.STATUS_NOT_SUPPORTED ||
                    e.status == NtStatus.STATUS_ACCESS_DENIED ||
                    e.status == NtStatus.STATUS_INVALID_INFO_CLASS
                if (!retryable || idx == attempts.lastIndex) {
                    throw e
                }
                Log.warning(
                    "[SMB] Directory query attempt ${idx + 1} failed for '$smbPath' " +
                        "(${e.status}), trying fallback"
                )
            }
        }
        throw (lastError ?: IOException("Failed to list directory: $smbPath"))
    }

    fun listDirectory(config: SmbServerConfig, relativePath: String): List<SmbEntry> {
        val cleanRel = normalizeRemotePath(relativePath)
        return withShare(config) { share, sharePrefix ->
            val smbPath = joinRemotePath(sharePrefix, cleanRel)
            val rawList = queryDirectoryEntries(share, smbPath)
            val entries = ArrayList<SmbEntry>(rawList.size)
            for ((name, fileAttributes, endOfFile) in rawList) {
                val isDir = (fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                val childPath = joinRemotePath(cleanRel, name)
                if (isDir) {
                    entries.add(
                        SmbEntry(
                            name = name,
                            relativePath = childPath,
                            isDirectory = true,
                            sizeBytes = 0L
                        )
                    )
                } else {
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in Game.extensions) {
                        entries.add(
                            SmbEntry(
                                name = name,
                                relativePath = childPath,
                                isDirectory = false,
                                sizeBytes = endOfFile
                            )
                        )
                    }
                }
            }
            entries.sortedWith(
                compareByDescending<SmbEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase() }
            )
        }
    }

    fun downloadFile(
        config: SmbServerConfig,
        remotePath: String,
        outputStream: OutputStream,
        isCancelled: () -> Boolean,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): Long {
        val cleanRel = normalizeRemotePath(remotePath)
        return withShare(config) { share, sharePrefix ->
            val smbPath = joinRemotePath(sharePrefix, cleanRel)
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            ).use { remoteFile ->
                val totalBytes = remoteFile.fileInformation.standardInformation.endOfFile
                val buffer = ByteArray(BUFFER_SIZE)
                var totalRead = 0L
                onProgress(0L, totalBytes)
                remoteFile.inputStream.use { input ->
                    while (true) {
                        if (isCancelled()) {
                            throw InterruptedException("SMB download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) {
                            outputStream.write(buffer, 0, read)
                            totalRead += read
                            onProgress(totalRead, totalBytes)
                        }
                    }
                }
                outputStream.flush()
                onProgress(totalRead, totalBytes)
                totalRead
            }
        }
    }
}
