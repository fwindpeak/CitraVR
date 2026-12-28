// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.utils

import android.app.NotificationManager
import android.content.Context
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.NativeLibrary.InstallStatus
import org.citra.citra_emu.R
import org.citra.citra_emu.features.smb.SmbDownloadWorker
import org.citra.citra_emu.utils.FileUtil.getFilename

class CiaInstallWorker(val context: Context, params: WorkerParameters) : Worker(context, params) {
    private var currentFilename: String = ""
    private val groupKeyCiaInstallStatus = "org.citra.citra_emu.CIA_INSTALL_STATUS"
    private var lastNotifiedTime: Long = 0
    private val summaryNotificationId = 0xC1A0000
    private val progressNotificationId = summaryNotificationId + 1
    private var statusNotificationId = summaryNotificationId + 2

    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val installProgressBuilder = NotificationCompat.Builder(
        context,
        context.getString(R.string.cia_install_notification_channel_id)
    )
        .setContentTitle(context.getString(R.string.install_cia_title))
        .setSmallIcon(R.drawable.ic_stat_notification_logo)
    private val installStatusBuilder = NotificationCompat.Builder(
        context,
        context.getString(R.string.cia_install_notification_channel_id)
    )
        .setContentTitle(context.getString(R.string.install_cia_title))
        .setSmallIcon(R.drawable.ic_stat_notification_logo)
        .setGroup(groupKeyCiaInstallStatus)
    private val summaryNotification = NotificationCompat.Builder(
        context,
        context.getString(R.string.cia_install_notification_channel_id)
    )
        .setContentTitle(context.getString(R.string.install_cia_title))
        .setSmallIcon(R.drawable.ic_stat_notification_logo)
        .setGroup(groupKeyCiaInstallStatus)
        .setGroupSummary(true)
        .build()

    private fun notifyInstallStatus(filename: String, status: InstallStatus) {
        when (status) {
            InstallStatus.Success -> {
                installStatusBuilder.setContentTitle(
                    context.getString(R.string.cia_install_notification_success_title)
                )
                installStatusBuilder.setContentText(
                    context.getString(R.string.cia_install_success, filename)
                )
            }

            InstallStatus.ErrorAborted -> {
                installStatusBuilder.setContentTitle(
                    context.getString(R.string.cia_install_notification_error_title)
                )
                installStatusBuilder.setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.cia_install_error_aborted, filename))
                )
            }

            InstallStatus.ErrorInvalid -> {
                installStatusBuilder.setContentTitle(
                    context.getString(R.string.cia_install_notification_error_title)
                )
                installStatusBuilder.setContentText(
                    context.getString(R.string.cia_install_error_invalid, filename)
                )
            }

            InstallStatus.ErrorEncrypted -> {
                installStatusBuilder.setContentTitle(
                    context.getString(R.string.cia_install_notification_error_title)
                )
                installStatusBuilder.setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.cia_install_error_encrypted, filename))
                )
            }

            InstallStatus.ErrorFailedToOpenFile, InstallStatus.ErrorFileNotFound -> {
                installStatusBuilder.setContentTitle(
                    context.getString(R.string.cia_install_notification_error_title)
                )
                installStatusBuilder.setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.cia_install_error_unknown, filename))
                )
            }

            else -> {
                installStatusBuilder.setContentTitle(
                    context.getString(R.string.cia_install_notification_error_title)
                )
                installStatusBuilder.setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(context.getString(R.string.cia_install_error_unknown, filename))
                )
            }
        }

        // Even if newer versions of Android don't show the group summary text that you design,
        // you always need to manually set a summary to enable grouped notifications.
        notificationManager.notify(summaryNotificationId, summaryNotification)
        notificationManager.notify(statusNotificationId++, installStatusBuilder.build())
    }

    override fun doWork(): Result {
        val selectedFiles = inputData.getStringArray("CIA_FILES") ?: return Result.failure()
        val deleteAfterInstall = inputData.getBoolean(KEY_DELETE_AFTER_INSTALL, false)
        val displayNameOverride = inputData.getString(KEY_DISPLAY_NAME)
        val toastText: CharSequence = context.resources.getQuantityString(
            R.plurals.cia_install_toast,
            selectedFiles.size,
            selectedFiles.size
        )
        context.mainExecutor.execute {
            Toast.makeText(context, toastText, Toast.LENGTH_LONG).show()
        }

        // Issue the initial notification with zero progress
        installProgressBuilder.setOngoing(true)
        setProgressCallback(100, 0)
        var allSucceeded = true
        selectedFiles.forEachIndexed { i, file ->
            val filename = when {
                selectedFiles.size == 1 && !displayNameOverride.isNullOrEmpty() ->
                    displayNameOverride
                file.startsWith("!") -> File(file.removePrefix("!")).name
                else -> getFilename(file.toUri())
            }
            currentFilename = filename
            installProgressBuilder.setContentText(
                context.getString(
                    R.string.cia_install_notification_installing,
                    filename,
                    i,
                    selectedFiles.size
                )
            )
            val fileFinal = if (BuildUtil.isGooglePlayBuild || file.startsWith("!")) {
                file
            } else {
                "!" + NativeLibrary.getNativePath(file.toUri())
            }
            val res = try {
                installCIA(fileFinal)
            } finally {
                if (deleteAfterInstall && fileFinal.startsWith("!")) {
                    File(fileFinal.removePrefix("!")).delete()
                }
            }
            if (res != InstallStatus.Success) {
                allSucceeded = false
            }
            notifyInstallStatus(filename, res)
        }
        notificationManager.cancel(progressNotificationId)
        return if (allSucceeded) Result.success() else Result.failure()
    }

    fun setProgressCallback(max: Int, progress: Int) {
        val currentTime = System.currentTimeMillis()
        // Android applies a rate limit when updating a notification.
        // If you post updates to a single notification too frequently,
        // such as many in less than one second, the system might drop updates.
        // TODO: consider moving to C++ side
        if (currentTime - lastNotifiedTime < 500 /* ms */) {
            return
        }
        lastNotifiedTime = currentTime
        installProgressBuilder.setProgress(max, progress, false)
        notificationManager.notify(progressNotificationId, installProgressBuilder.build())
        setProgressAsync(
            Data.Builder()
                .putString(SmbDownloadWorker.KEY_PROGRESS_STAGE, SmbDownloadWorker.STAGE_INSTALLING)
                .putString(SmbDownloadWorker.KEY_PROGRESS_FILE, currentFilename)
                .putInt(SmbDownloadWorker.KEY_PROGRESS_PERCENT, progress)
                .putLong(SmbDownloadWorker.KEY_PROGRESS_BYTES, progress.toLong())
                .putLong(SmbDownloadWorker.KEY_PROGRESS_TOTAL, max.toLong())
                .build()
        )
    }

    override fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(progressNotificationId, installProgressBuilder.build())

    private external fun installCIA(path: String): InstallStatus

    companion object {
        const val KEY_DELETE_AFTER_INSTALL = "DELETE_AFTER_INSTALL"
        const val KEY_DISPLAY_NAME = "DISPLAY_NAME"
    }
}
