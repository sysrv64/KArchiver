package com.kerneldroid.karchiver.data

import android.annotation.SuppressLint
import java.io.File

// Match user-supplied aliases even on devices where the primary volume is elsewhere.
// These strings classify paths for access restrictions. They never select a storage root.
@SuppressLint("SdCardPath")
internal object StoragePathAliases {
    const val LEGACY_EXTERNAL = "/sdcard"
    const val MOUNTED_EXTERNAL = "/mnt/sdcard"
    const val APP_DATA = "/data/data"
    const val USER_DATA = "/data/user"
}

/**
 * A transaction may spend only bytes available to this UID now. Allocatable bytes can
 * include reclaimable caches, including the staging files needed for rollback.
 */
@SuppressLint("UsableSpace")
internal fun availableStorageBytes(file: File): Long = file.usableSpace.coerceAtLeast(0L)
