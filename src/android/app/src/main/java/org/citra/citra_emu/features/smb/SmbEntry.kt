// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.features.smb

import java.util.Locale
import org.citra.citra_emu.model.Game

data class SmbEntry(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    val isCia: Boolean
        get() = !isDirectory && extension in CIA_EXTENSIONS

    val isSupportedGame: Boolean
        get() = !isDirectory && extension in Game.extensions

    val formattedSize: String
        get() {
            if (isDirectory) return ""
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = sizeBytes.toDouble()
            var unitIndex = 0
            while (value >= 1024.0 && unitIndex < units.lastIndex) {
                value /= 1024.0
                unitIndex++
            }
            return if (unitIndex == 0) {
                "${sizeBytes} B"
            } else {
                String.format(Locale.ROOT, "%.2f %s", value, units[unitIndex])
            }
        }

    companion object {
        val CIA_EXTENSIONS = setOf("cia", "zcia")
    }
}
