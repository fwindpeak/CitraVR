// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.features.smb

import android.content.Context
import androidx.core.content.edit
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.citra.citra_emu.BuildConfig

@Serializable
data class SmbServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = DEFAULT_PORT,
    val share: String,
    val domain: String = "",
    val username: String = "",
    val password: String = "",
    val guest: Boolean = false,
    val initialPath: String = DEFAULT_INITIAL_PATH
) {
    val displayUrl: String
        get() {
            val portSuffix = if (port == DEFAULT_PORT) "" else ":$port"
            val cleanPath = initialPath.trim().trim('/', '\\')
            val pathSuffix = if (cleanPath.isEmpty()) "" else "/$cleanPath"
            return "smb://$host$portSuffix/$share$pathSuffix"
        }

    companion object {
        const val DEFAULT_PORT = 445
        val DEFAULT_INITIAL_PATH: String = BuildConfig.SMB_DEFAULT_INITIAL_PATH
    }
}

object SmbServerStore {
    private const val PREFS_NAME = "smb_servers_prefs"
    private const val KEY_SERVERS = "servers_json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(context: Context): List<SmbServerConfig> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SERVERS, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<SmbServerConfig>>(raw)
        }.getOrDefault(emptyList())
    }

    fun findById(context: Context, id: String): SmbServerConfig? =
        load(context).firstOrNull { it.id == id }

    fun save(context: Context, servers: List<SmbServerConfig>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit {
            putString(KEY_SERVERS, json.encodeToString(servers))
        }
    }

    fun upsert(context: Context, config: SmbServerConfig): List<SmbServerConfig> {
        val current = load(context).toMutableList()
        val existingIdx = current.indexOfFirst { it.id == config.id }
        if (existingIdx >= 0) {
            current[existingIdx] = config
        } else {
            current.add(config)
        }
        save(context, current)
        return current
    }

    fun delete(context: Context, id: String): List<SmbServerConfig> {
        val updated = load(context).filterNot { it.id == id }
        save(context, updated)
        return updated
    }
}
