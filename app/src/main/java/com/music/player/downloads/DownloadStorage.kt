package com.music.player.downloads

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Environment
import android.os.storage.StorageManager
import androidx.core.content.ContextCompat
import java.io.File

/** A place downloads are kept: the phone's own storage, or an SD card (or other removable storage) that's in. */
data class StorageVolume(
    /** [DownloadStorage.PHONE], or "sd:" and the card's id. Saved as the person's choice, so it never changes for a card. */
    val id: String,
    val label: String,
    /** Where the songs go: the app's own folder on that storage, which needs no permission. */
    val folder: File,
    val removable: Boolean,
) {
    val freeBytes: Long get() = runCatching { folder.usableSpace }.getOrDefault(0L)
    val totalBytes: Long get() = runCatching { folder.totalSpace }.getOrDefault(0L)
}

/**
 * Where downloads can be kept: the phone's storage, and any SD card that's in. Android gives an
 * app a folder of its own on each ([Context.getExternalFilesDirs]), which it can use with no
 * permission; the files there go when the app is uninstalled, like the phone's, and no other app
 * lists them.
 */
class DownloadStorage(
    private val context: Context,
    /** What's in outside the phone's own storage (tests give their own). */
    private val removable: () -> List<Removable> = { systemRemovable(context) },
) {
    /** An SD card that's in: the app's folder on it, which card it is, and what to call it. */
    data class Removable(val appFolder: File, val id: String, val label: String)

    /** The phone's own storage first, then each SD card that's in. */
    fun volumes(): List<StorageVolume> {
        val phone = StorageVolume(PHONE, "Phone", File(context.filesDir, PHONE_FOLDER).also { it.mkdirs() }, removable = false)
        val cards = removable().map { StorageVolume(it.id, it.label, File(it.appFolder, FOLDER).also { dir -> dir.mkdirs() }, removable = true) }
        return listOf(phone) + cards.filter { it.folder.isDirectory }
    }

    /** The volume with [id], or null when it isn't there (the card is out). */
    fun volume(id: String): StorageVolume? = volumes().firstOrNull { it.id == id }

    /** Every folder downloads are kept in right now, for tidying up. */
    fun folders(): List<File> = volumes().map { it.folder }

    /** Calls [onChange] when a card goes in or out. */
    fun watch(onChange: () -> Unit) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onChange()
        }
        ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    companion object {
        const val PHONE = "phone"
        /** The phone's own folder (as before SD cards), and the folder on a card. */
        const val PHONE_FOLDER = "downloads"
        const val FOLDER = "music"

        /** The app's folder on each SD card (or other removable storage) that's mounted. */
        fun systemRemovable(context: Context): List<Removable> {
            val manager = context.getSystemService(StorageManager::class.java)
            return context.getExternalFilesDirs(null).orEmpty().filterNotNull().mapNotNull { dir ->
                val usable = runCatching {
                    Environment.isExternalStorageRemovable(dir) && Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
                }.getOrDefault(false)
                if (!usable) return@mapNotNull null
                val volume = runCatching { manager?.getStorageVolume(dir) }.getOrNull()
                // The card's own id, which stays the same however it's mounted.
                Removable(dir, "sd:" + (volume?.uuid ?: dir.absolutePath), volume?.getDescription(context)?.takeIf { it.isNotBlank() } ?: "SD card")
            }
        }
    }
}
