// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.features.smb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.R
import org.citra.citra_emu.utils.BuildUtil
import org.citra.citra_emu.utils.CiaInstallWorker
import org.citra.citra_emu.utils.GameHelper
import org.citra.citra_emu.utils.Log

class SmbDownloadWorker(
    private val context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    private val groupKey = "org.citra.citra_emu.SMB_TRANSFER_STATUS"
    private val summaryNotificationId = 0x5AB0000
    private val progressNotificationId = summaryNotificationId + 1
    private var statusNotificationId = summaryNotificationId + 2
    private var lastNotifiedTime = 0L

    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val channelId = context.getString(R.string.smb_notification_channel_id)

    private val progressBuilder = NotificationCompat.Builder(context, channelId)
        .setContentTitle(context.getString(R.string.smb_install_title))
        .setSmallIcon(R.drawable.ic_stat_notification_logo)
        .setOnlyAlertOnce(true)

    private val statusBuilder = NotificationCompat.Builder(context, channelId)
        .setContentTitle(context.getString(R.string.smb_install_title))
        .setSmallIcon(R.drawable.ic_stat_notification_logo)
        .setGroup(groupKey)

    private val summaryNotification = NotificationCompat.Builder(context, channelId)
        .setContentTitle(context.getString(R.string.smb_install_title))
        .setSmallIcon(R.drawable.ic_stat_notification_logo)
        .setGroup(groupKey)
        .setGroupSummary(true)
        .build()

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                context.getString(R.string.smb_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.smb_notification_channel_description)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun notifyStatus(title: String, message: String) {
        statusBuilder
            .setContentTitle(title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        notificationManager.notify(summaryNotificationId, summaryNotification)
        notificationManager.notify(statusNotificationId++, statusBuilder.build())
    }

    private fun updateProgress(
        filename: String,
        bytesRead: Long,
        totalBytes: Long,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifiedTime < 500L) {
            return
        }
        lastNotifiedTime = now

        val scaled = if (totalBytes > 0L) {
            ((bytesRead.toDouble() / totalBytes.toDouble()) * PROGRESS_MAX).toInt()
                .coerceIn(0, PROGRESS_MAX)
        } else {
            0
        }

        progressBuilder
            .setOngoing(true)
            .setContentTitle(context.getString(R.string.smb_notification_downloading, filename))
            .setContentText(formatProgressText(bytesRead, totalBytes))
            .setProgress(PROGRESS_MAX, scaled, totalBytes <= 0L)
        notificationManager.notify(progressNotificationId, progressBuilder.build())

        setProgressAsync(
            Data.Builder()
                .putString(KEY_PROGRESS_STAGE, STAGE_DOWNLOADING)
                .putString(KEY_PROGRESS_FILE, filename)
                .putInt(KEY_PROGRESS_PERCENT, scaled)
                .putLong(KEY_PROGRESS_BYTES, bytesRead)
                .putLong(KEY_PROGRESS_TOTAL, totalBytes)
                .build()
        )
    }

    private fun hasEnoughSpace(targetDir: File, requiredBytes: Long): Boolean {
        if (requiredBytes <= 0L) return true
        return runCatching {
            val stats = StatFs(targetDir.absolutePath)
            stats.availableBytes > requiredBytes + SPACE_SAFETY_MARGIN_BYTES
        }.getOrDefault(true)
    }

    override fun doWork(): Result {
        ensureNotificationChannel()

        val serverId = inputData.getString(KEY_SERVER_ID) ?: return Result.failure()
        val remotePath = inputData.getString(KEY_REMOTE_PATH) ?: return Result.failure()
        val remoteName = inputData.getString(KEY_REMOTE_NAME) ?: return Result.failure()
        val remoteSize = inputData.getLong(KEY_REMOTE_SIZE, 0L)
        val mode = inputData.getString(KEY_MODE) ?: MODE_SAVE_TO_GAMES

        val server = SmbServerStore.findById(context, serverId)
        if (server == null) {
            notifyStatus(
                context.getString(R.string.smb_notification_error_title),
                context.getString(R.string.smb_download_failed, remoteName, "Server not found")
            )
            return Result.failure()
        }

        context.mainExecutor.execute {
            Toast.makeText(
                context,
                context.getString(R.string.smb_download_started, remoteName),
                Toast.LENGTH_SHORT
            ).show()
        }

        updateProgress(remoteName, 0L, remoteSize, force = true)

        return try {
            when (mode) {
                MODE_INSTALL_CIA -> downloadForCiaInstall(server, remotePath, remoteName, remoteSize)
                else -> downloadToGamesFolder(server, remotePath, remoteName, remoteSize)
            }
        } catch (e: InterruptedException) {
            Log.info("[SmbDownloadWorker] Download cancelled: $remoteName")
            Result.failure()
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            Log.error("[SmbDownloadWorker] Failed to download $remoteName: $msg")
            notifyStatus(
                context.getString(R.string.smb_notification_error_title),
                context.getString(R.string.smb_download_failed, remoteName, msg)
            )
            context.mainExecutor.execute {
                Toast.makeText(
                    context,
                    context.getString(R.string.smb_download_failed, remoteName, msg),
                    Toast.LENGTH_LONG
                ).show()
            }
            Result.failure()
        } finally {
            notificationManager.cancel(progressNotificationId)
        }
    }

    private fun downloadForCiaInstall(
        server: SmbServerConfig,
        remotePath: String,
        remoteName: String,
        remoteSize: Long
    ): Result {
        val downloadDir = File(context.cacheDir, "smb_downloads").apply { mkdirs() }
        if (!hasEnoughSpace(downloadDir, remoteSize)) {
            throw IOException(context.getString(R.string.smb_error_insufficient_space, remoteName))
        }

        val tempFile = File(downloadDir, "${System.currentTimeMillis()}_$remoteName")
        try {
            FileOutputStream(tempFile).buffered(256 * 1024).use { out ->
                SmbClientHelper.downloadFile(
                    config = server,
                    remotePath = remotePath,
                    outputStream = out,
                    isCancelled = { isStopped },
                    onProgress = { bytesRead, totalBytes ->
                        updateProgress(remoteName, bytesRead, totalBytes)
                    }
                )
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }

        val output = Data.Builder()
            .putStringArray("CIA_FILES", arrayOf("!" + tempFile.absolutePath))
            .putBoolean(CiaInstallWorker.KEY_DELETE_AFTER_INSTALL, true)
            .putString(CiaInstallWorker.KEY_DISPLAY_NAME, remoteName)
            .build()
        return Result.success(output)
    }

    private fun downloadToGamesFolder(
        server: SmbServerConfig,
        remotePath: String,
        remoteName: String,
        remoteSize: Long
    ): Result {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val gamesDirString = prefs.getString(GameHelper.KEY_GAME_PATH, "").orEmpty()
        if (gamesDirString.isBlank()) {
            throw IOException(context.getString(R.string.smb_error_no_games_folder))
        }
        val gamesUri = Uri.parse(gamesDirString)

        val nativePath = if (!BuildUtil.isGooglePlayBuild) {
            NativeLibrary.getNativePath(gamesUri)
        } else {
            ""
        }

        if (nativePath.isNotEmpty()) {
            val targetDir = File(nativePath)
            if (!targetDir.isDirectory && !targetDir.mkdirs()) {
                throw IOException("Cannot access games directory: $nativePath")
            }
            if (!hasEnoughSpace(targetDir, remoteSize)) {
                throw IOException(
                    context.getString(R.string.smb_error_insufficient_space, remoteName)
                )
            }
            val partFile = File(targetDir, "$remoteName.part")
            val finalFile = File(targetDir, remoteName)
            try {
                FileOutputStream(partFile).buffered(256 * 1024).use { out ->
                    SmbClientHelper.downloadFile(
                        config = server,
                        remotePath = remotePath,
                        outputStream = out,
                        isCancelled = { isStopped },
                        onProgress = { bytesRead, totalBytes ->
                            updateProgress(remoteName, bytesRead, totalBytes)
                        }
                    )
                }
                if (finalFile.exists()) {
                    finalFile.delete()
                }
                if (!partFile.renameTo(finalFile)) {
                    throw IOException("Failed to finalize downloaded file: ${finalFile.name}")
                }
            } catch (e: Exception) {
                partFile.delete()
                throw e
            }
        } else {
            val tree = DocumentFile.fromTreeUri(context, gamesUri)
                ?: throw IOException("Cannot open games folder")
            val existing = tree.findFile(remoteName)
            existing?.delete()
            val targetDoc = tree.createFile("application/octet-stream", remoteName)
                ?: throw IOException("Cannot create file \"$remoteName\" in games folder")
            try {
                val rawOut = context.contentResolver.openOutputStream(targetDoc.uri)
                    ?: throw IOException("Cannot open output stream for \"$remoteName\"")
                rawOut.buffered(256 * 1024).use { out ->
                    SmbClientHelper.downloadFile(
                        config = server,
                        remotePath = remotePath,
                        outputStream = out,
                        isCancelled = { isStopped },
                        onProgress = { bytesRead, totalBytes ->
                            updateProgress(remoteName, bytesRead, totalBytes)
                        }
                    )
                }
            } catch (e: Exception) {
                targetDoc.delete()
                throw e
            }
        }

        val successMsg = context.getString(R.string.smb_download_complete, remoteName)
        notifyStatus(context.getString(R.string.smb_notification_success_title), successMsg)
        context.mainExecutor.execute {
            Toast.makeText(context, successMsg, Toast.LENGTH_LONG).show()
        }
        return Result.success()
    }

    override fun getForegroundInfo(): ForegroundInfo {
        ensureNotificationChannel()
        return ForegroundInfo(progressNotificationId, progressBuilder.build())
    }

    companion object {
        const val UNIQUE_WORK_NAME = "smbInstallWork"
        const val KEY_SERVER_ID = "SMB_SERVER_ID"
        const val KEY_REMOTE_PATH = "SMB_REMOTE_PATH"
        const val KEY_REMOTE_NAME = "SMB_REMOTE_NAME"
        const val KEY_REMOTE_SIZE = "SMB_REMOTE_SIZE"
        const val KEY_MODE = "SMB_MODE"

        const val MODE_INSTALL_CIA = "install_cia"
        const val MODE_SAVE_TO_GAMES = "save_to_games"

        const val KEY_PROGRESS_STAGE = "PROGRESS_STAGE"
        const val KEY_PROGRESS_FILE = "PROGRESS_FILE"
        const val KEY_PROGRESS_PERCENT = "PROGRESS_PERCENT"
        const val KEY_PROGRESS_BYTES = "PROGRESS_BYTES"
        const val KEY_PROGRESS_TOTAL = "PROGRESS_TOTAL"

        const val STAGE_DOWNLOADING = "downloading"
        const val STAGE_INSTALLING = "installing"
        const val PROGRESS_MAX = 10000

        private const val SPACE_SAFETY_MARGIN_BYTES = 16L * 1024L * 1024L

        fun formatProgressText(bytesRead: Long, totalBytes: Long): String {
            if (totalBytes <= 0L) {
                return formatBytes(bytesRead)
            }
            val pct = ((bytesRead.toDouble() / totalBytes.toDouble()) * 100.0).toInt()
                .coerceIn(0, 100)
            return "$pct% (${formatBytes(bytesRead)} / ${formatBytes(totalBytes)})"
        }

        private fun formatBytes(bytes: Long): String {
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var idx = 0
            while (value >= 1024.0 && idx < units.lastIndex) {
                value /= 1024.0
                idx++
            }
            return if (idx == 0) {
                "$bytes B"
            } else {
                String.format(Locale.ROOT, "%.1f %s", value, units[idx])
            }
        }
    }
}
