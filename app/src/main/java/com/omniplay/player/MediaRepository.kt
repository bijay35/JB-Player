package com.omniplay.player

import android.content.ContentUris
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File

data class MediaItem(
    /** What gets handed to the player: a file path when we have one, else a content:// uri. */
    val location: String,
    /** MediaStore uri, used for thumbnails. */
    val contentUri: Uri?,
    val title: String,
    val isVideo: Boolean,
    val durationMs: Long = 0,
    val size: Long = 0,
    val folderPath: String = "",
    val folderName: String = "",
    val dateAdded: Long = 0,
    val artist: String = "",
    val album: String = "",
    val width: Int = 0,
    val height: Int = 0,
    /** Stored-frame rotation (90/270 = recorded in portrait on a phone). */
    val orientation: Int = 0,
    /** HDR10/HDR10+ (PQ) or HLG, from MediaStore's colour info (Android 11+). */
    val hdr: Boolean = false,
) {
    val isPortrait get() = if (orientation % 180 == 90) width > height else height > width
}

sealed class Entry {
    data class Media(val item: MediaItem) : Entry()
    data class Folder(val name: String, val path: String, val items: List<MediaItem>) : Entry()
}

/**
 * MediaStore queries. Locations prefer the file path (libVLC then sees the real file name, e.g. for
 * matching subtitles). No per-file access check: MediaStore only lists files we may read, and a
 * File.canRead() per row costs ~3 ms through Android's storage layer (5+ s for 1,500 videos).
 */
object MediaRepository {

    fun loadVideos(context: Context): List<MediaItem> {
        val list = mutableListOf<MediaItem>()
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            "duration",
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATA,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
        )
        // Optional columns: orientation (Android 10+) and colour transfer (Android 11+).
        val extras = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(MediaStore.Video.VideoColumns.ORIENTATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.Video.VideoColumns.COLOR_TRANSFER)
        }
        try {
            context.contentResolver.query(collection, projection + extras, null, null, null)?.use { c ->
                val iRot = c.getColumnIndex("orientation")
                val iTransfer = c.getColumnIndex("color_transfer")
                val iId = c.getColumnIndexOrThrow(projection[0])
                val iName = c.getColumnIndexOrThrow(projection[1])
                val iDur = c.getColumnIndexOrThrow(projection[2])
                val iSize = c.getColumnIndexOrThrow(projection[3])
                val iData = c.getColumnIndexOrThrow(projection[4])
                val iDate = c.getColumnIndexOrThrow(projection[5])
                val iW = c.getColumnIndexOrThrow(projection[6])
                val iH = c.getColumnIndexOrThrow(projection[7])
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val path = c.getString(iData)
                    val name = c.getString(iName) ?: path?.substringAfterLast('/') ?: continue
                    val parent = path?.let { File(it).parentFile }
                    list += MediaItem(
                        location = path ?: uri.toString(),
                        contentUri = uri,
                        title = name,
                        isVideo = true,
                        durationMs = c.getLong(iDur),
                        size = c.getLong(iSize),
                        folderPath = parent?.absolutePath ?: "",
                        folderName = parent?.name ?: "Other",
                        dateAdded = c.getLong(iDate),
                        width = c.getInt(iW),
                        height = c.getInt(iH),
                        orientation = if (iRot >= 0) c.getInt(iRot) else 0,
                        hdr = iTransfer >= 0 && c.getInt(iTransfer).let {
                            it == MediaFormat.COLOR_TRANSFER_ST2084 || it == MediaFormat.COLOR_TRANSFER_HLG
                        },
                    )
                }
            }
        } catch (_: SecurityException) { }
        return list
    }

    fun loadAudio(context: Context): List<MediaItem> {
        val list = mutableListOf<MediaItem>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.TITLE,
            "duration",
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
        )
        try {
            context.contentResolver.query(
                collection, projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0 OR duration > 60000", null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val path = c.getString(5)
                    val title = c.getString(2)?.takeIf { it.isNotBlank() }
                        ?: c.getString(1) ?: path?.substringAfterLast('/') ?: continue
                    val parent = path?.let { File(it).parentFile }
                    val artist = c.getString(7)?.takeUnless { it == "<unknown>" } ?: ""
                    list += MediaItem(
                        location = path ?: uri.toString(),
                        contentUri = uri,
                        title = title,
                        isVideo = false,
                        durationMs = c.getLong(3),
                        size = c.getLong(4),
                        folderPath = parent?.absolutePath ?: "",
                        folderName = parent?.name ?: "Other",
                        dateAdded = c.getLong(6),
                        artist = artist,
                        album = c.getString(8) ?: "",
                    )
                }
            }
        } catch (_: SecurityException) { }
        return list
    }

    fun folders(items: List<MediaItem>): List<Entry.Folder> =
        items.groupBy { it.folderPath }
            .map { (path, list) -> Entry.Folder(list.first().folderName, path, list) }
            .sortedBy { it.name.lowercase() }
}
