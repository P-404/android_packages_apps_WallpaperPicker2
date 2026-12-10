/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.wallpaper.recents

import android.app.WallpaperManager
import android.app.WallpaperManager.FLAG_LOCK
import android.app.WallpaperManager.FLAG_SYSTEM
import android.app.wallpaper.WallpaperDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import android.util.Xml
import com.android.wallpaper.recents.RecentWallpapersContract.MAX_RECENTS
import com.android.wallpaper.recents.RecentWallpapersContract.SCREEN_ALL
import com.android.wallpaper.recents.RecentWallpapersContract.SCREEN_HOME
import com.android.wallpaper.recents.RecentWallpapersContract.SCREEN_LOCK
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/**
 * Keeps the most recent wallpapers of the home and lock screens, the current one first.
 *
 * Instead of hooking every place a wallpaper can be set from, it snapshots whatever the system
 * reports as current each time it is [sync]ed, so wallpapers set by other apps show up too. A
 * static wallpaper is kept as a copy of its original image plus its crop hints; a live wallpaper
 * as its component and description. Entries are identified by the hash of the image or by the
 * component, so setting the same wallpaper again moves its entry to the front.
 */
class RecentWallpapersStore private constructor(context: Context) {

    data class Entry(
        val id: String,
        val component: ComponentName?,
        val placeholderColor: Int,
        val title: String?,
        val lastUpdated: Long,
    )

    private val context = context.applicationContext
    private val wallpaperManager = WallpaperManager.getInstance(this.context)
    private val dir = File(this.context.filesDir, "recent_wallpapers").apply { mkdirs() }
    private val stateFile = AtomicFile(File(dir, "recents.json"))

    private val homeEntries = mutableListOf<Entry>()
    private val lockEntries = mutableListOf<Entry>()
    /** What the system reported as current at the last sync, see [currentToken]. */
    private var lastHomeToken: String? = null
    private var lastLockToken: String? = null

    init {
        load()
    }

    @Synchronized
    fun list(screen: String): List<Entry> {
        return (if (screen == SCREEN_LOCK) lockEntries else homeEntries).toList()
    }

    fun find(id: String): Entry? = list(SCREEN_HOME).find { it.id == id } ?: list(SCREEN_LOCK).find { it.id == id }

    fun thumbnailFile(id: String): File? =
        File(dir, thumbName(sanitize(id))).takeIf { it.isFile }

    /**
     * Records the current home and lock wallpapers if they changed since the last call.
     *
     * @return whether the lists changed.
     */
    @Synchronized
    fun sync(): Boolean {
        val homeToken = currentToken(FLAG_SYSTEM)
        val lockToken = currentToken(FLAG_LOCK)
        if (homeToken == lastHomeToken && lockToken == lastLockToken) return false

        var homeEntry: Entry? = null
        if (homeToken != lastHomeToken) {
            homeEntry = snapshot(FLAG_SYSTEM)
            homeEntry?.let { pushFront(homeEntries, it) }
        }
        if (lockToken != lastLockToken) {
            val lockEntry =
                if (lockToken == homeToken) homeEntry ?: homeEntries.firstOrNull()
                else snapshot(FLAG_LOCK)
            lockEntry?.let { pushFront(lockEntries, it) }
        }
        lastHomeToken = homeToken
        lastLockToken = lockToken
        deleteUnusedFiles()
        save()
        return true
    }

    /**
     * Sets the recent wallpaper [id] as the wallpaper of [screen], or with a null [screen] of the
     * home screen, and of the lock screen as well when it has no wallpaper of its own.
     */
    @Synchronized
    fun apply(id: String, screen: String?): Boolean {
        val entry = find(id)
        if (entry == null) {
            Log.e(TAG, "Unknown recent wallpaper $id")
            return false
        }
        val which =
            when (screen) {
                SCREEN_HOME -> FLAG_SYSTEM
                SCREEN_LOCK -> FLAG_LOCK
                SCREEN_ALL -> FLAG_SYSTEM or FLAG_LOCK
                else ->
                    if (wallpaperManager.getWallpaperId(FLAG_LOCK) >= 0) FLAG_SYSTEM
                    else FLAG_SYSTEM or FLAG_LOCK
            }
        val key = sanitize(entry.id)
        val description = readDescription(key)
        try {
            if (entry.component == null) {
                val image = File(dir, fullName(key))
                if (!image.isFile) {
                    Log.e(TAG, "Missing image of recent wallpaper $id")
                    return false
                }
                val staticDescription =
                    WallpaperDescription.Builder()
                        .apply { description?.cropHints?.let { setCropHints(it) } }
                        .build()
                val managerId =
                    FileInputStream(image).use {
                        wallpaperManager.setStreamWithDescription(
                            it,
                            staticDescription,
                            /* allowBackup= */ true,
                            which,
                        )
                    }
                if (managerId <= 0) return false
            } else {
                val liveDescription =
                    description?.let {
                        if (it.component == null) {
                            it.toBuilder().setComponent(entry.component).build()
                        } else {
                            it
                        }
                    }
                val applied =
                    if (liveDescription != null) {
                        wallpaperManager.setWallpaperComponentWithDescription(
                            liveDescription,
                            which,
                        )
                    } else {
                        wallpaperManager.setWallpaperComponentWithFlags(entry.component, which)
                    }
                if (!applied) return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting recent wallpaper $id", e)
            return false
        }

        val updated = entry.copy(lastUpdated = System.currentTimeMillis())
        if (which and FLAG_SYSTEM != 0) {
            pushFront(homeEntries, updated)
            lastHomeToken = currentToken(FLAG_SYSTEM)
        }
        if (which and FLAG_LOCK != 0) {
            pushFront(lockEntries, updated)
            lastLockToken = currentToken(FLAG_LOCK)
        }
        // Picks up the other screen: it may mirror the new home wallpaper, or the system may have
        // moved the previous home wallpaper to the lock screen.
        sync()
        save()
        return true
    }

    /** Identifies the wallpaper the system shows on [which], the home one when lock mirrors it. */
    private fun currentToken(which: Int): String {
        if (which == FLAG_LOCK) {
            val lockId = wallpaperManager.getWallpaperId(FLAG_LOCK)
            if (lockId >= 0) return "lock:$lockId"
        }
        return "home:${wallpaperManager.getWallpaperId(FLAG_SYSTEM)}"
    }

    private fun snapshot(which: Int): Entry? =
        try {
            val info = wallpaperManager.getWallpaperInfo(which)
            val description =
                try {
                    wallpaperManager.getWallpaperInstance(which)?.description
                } catch (e: Exception) {
                    null
                }
            val placeholderColor =
                wallpaperManager.getWallpaperColors(which)?.primaryColor?.toArgb()
                    ?: Color.TRANSPARENT
            if (info != null) {
                val component = info.component
                val key =
                    sanitize(
                        "live_" +
                            component.flattenToShortString() +
                            (description?.id?.let { "_$it" } ?: "")
                    )
                val pm = context.packageManager
                val thumbnail =
                    description?.thumbnail?.let { loadUriBitmap(it) }
                        ?: info.loadThumbnail(pm)?.toBitmap()
                        ?: info.loadIcon(pm)?.toBitmap()
                thumbnail?.let { writeThumbnail(key, it) }
                writeDescription(key, description)
                Entry(
                    id = key,
                    component = component,
                    placeholderColor = placeholderColor,
                    title = description?.title?.toString() ?: info.loadLabel(pm)?.toString(),
                    lastUpdated = System.currentTimeMillis(),
                )
            } else {
                snapshotStatic(which, description, placeholderColor)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to record the wallpaper of $which", e)
            null
        }

    private fun snapshotStatic(
        which: Int,
        description: WallpaperDescription?,
        placeholderColor: Int,
    ): Entry? {
        val original =
            try {
                wallpaperManager.getWallpaperFile(which, /* getCropped= */ false)
            } catch (e: Exception) {
                null
            } ?: wallpaperManager.getWallpaperFile(which) ?: return null
        val temp = File(dir, "pending")
        val digest = MessageDigest.getInstance("SHA-256")
        original.use { pfd ->
            DigestInputStream(FileInputStream(pfd.fileDescriptor), digest).use { input ->
                FileOutputStream(temp).use { input.copyTo(it) }
            }
        }
        val key = "img_" + digest.digest().take(12).joinToString("") { "%02x".format(it) }
        val image = File(dir, fullName(key))
        if (image.exists()) temp.delete() else temp.renameTo(image)

        wallpaperManager.getDrawable(which)?.toBitmap()?.let { writeThumbnail(key, it) }
        writeDescription(key, description)
        return Entry(
            id = key,
            component = null,
            placeholderColor = placeholderColor,
            title = null,
            lastUpdated = System.currentTimeMillis(),
        )
    }

    private fun pushFront(entries: MutableList<Entry>, entry: Entry) {
        entries.removeAll { it.id == entry.id }
        entries.add(0, entry)
        while (entries.size > MAX_RECENTS) entries.removeAt(entries.lastIndex)
    }

    private fun loadUriBitmap(uri: Uri): Bitmap? =
        try {
            context.contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it)
            }
        } catch (e: Exception) {
            null
        }

    private fun writeThumbnail(key: String, bitmap: Bitmap) {
        val scale = THUMBNAIL_MAX_SIZE.toFloat() / maxOf(bitmap.width, bitmap.height)
        val thumbnail =
            if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                    (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                    /* filter= */ true,
                )
            } else {
                bitmap
            }
        val file = AtomicFile(File(dir, thumbName(key)))
        val out = file.startWrite()
        try {
            thumbnail.compress(Bitmap.CompressFormat.WEBP_LOSSY, THUMBNAIL_QUALITY, out)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            Log.e(TAG, "Unable to write thumbnail of $key", e)
        }
    }

    private fun writeDescription(key: String, description: WallpaperDescription?) {
        val file = AtomicFile(File(dir, descriptionName(key)))
        if (description == null) {
            file.delete()
            return
        }
        val out = file.startWrite()
        try {
            val serializer = Xml.resolveSerializer(out)
            serializer.startDocument(null, true)
            serializer.startTag(null, TAG_DESCRIPTION)
            description.saveToXml(serializer)
            serializer.endTag(null, TAG_DESCRIPTION)
            serializer.endDocument()
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            Log.w(TAG, "Unable to save the description of $key", e)
        }
    }

    private fun readDescription(key: String): WallpaperDescription? {
        val file = File(dir, descriptionName(key))
        if (!file.isFile) return null
        return try {
            AtomicFile(file).openRead().use { input ->
                val parser = Xml.resolvePullParser(input)
                var type = parser.next()
                while (type != XmlPullParser.END_DOCUMENT) {
                    if (type == XmlPullParser.START_TAG && parser.name == TAG_DESCRIPTION) {
                        return WallpaperDescription.restoreFromXml(parser)
                    }
                    type = parser.next()
                }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read the description of $key", e)
            null
        }
    }

    private fun deleteUnusedFiles() {
        val used = (homeEntries + lockEntries).map { sanitize(it.id) }.toSet()
        dir.listFiles()?.forEach { file ->
            val key = keyOf(file.name) ?: return@forEach
            if (key !in used) file.delete()
        }
    }

    private fun load() {
        if (!stateFile.baseFile.exists()) return
        try {
            val json = JSONObject(String(stateFile.readFully()))
            lastHomeToken = json.optString(JSON_LAST_HOME).ifEmpty { null }
            lastLockToken = json.optString(JSON_LAST_LOCK).ifEmpty { null }
            homeEntries.addAll(json.optJSONArray(JSON_HOME).toEntries())
            lockEntries.addAll(json.optJSONArray(JSON_LOCK).toEntries())
        } catch (e: Exception) {
            Log.w(TAG, "Discarding unreadable recent wallpapers", e)
            homeEntries.clear()
            lockEntries.clear()
            lastHomeToken = null
            lastLockToken = null
        }
    }

    private fun save() {
        val json =
            JSONObject()
                .put(JSON_LAST_HOME, lastHomeToken ?: "")
                .put(JSON_LAST_LOCK, lastLockToken ?: "")
                .put(JSON_HOME, homeEntries.toJson())
                .put(JSON_LOCK, lockEntries.toJson())
        val out = stateFile.startWrite()
        try {
            out.write(json.toString().toByteArray())
            stateFile.finishWrite(out)
        } catch (e: Exception) {
            stateFile.failWrite(out)
            Log.e(TAG, "Unable to save recent wallpapers", e)
        }
    }

    private fun List<Entry>.toJson() =
        JSONArray().also { array ->
            forEach {
                array.put(
                    JSONObject()
                        .put(JSON_ID, it.id)
                        .put(JSON_COMPONENT, it.component?.flattenToString() ?: "")
                        .put(JSON_COLOR, it.placeholderColor)
                        .put(JSON_TITLE, it.title ?: "")
                        .put(JSON_UPDATED, it.lastUpdated)
                )
            }
        }

    private fun JSONArray?.toEntries(): List<Entry> {
        if (this == null) return emptyList()
        return (0 until length()).map {
            val json = getJSONObject(it)
            Entry(
                id = json.getString(JSON_ID),
                component =
                    json.optString(JSON_COMPONENT).ifEmpty { null }?.let {
                        ComponentName.unflattenFromString(it)
                    },
                placeholderColor = json.optInt(JSON_COLOR, Color.TRANSPARENT),
                title = json.optString(JSON_TITLE).ifEmpty { null },
                lastUpdated = json.optLong(JSON_UPDATED, 0L),
            )
        }
    }

    private fun Drawable.toBitmap(): Bitmap? {
        if (this is BitmapDrawable && bitmap != null) return bitmap
        val width = intrinsicWidth.takeIf { it > 0 } ?: return null
        val height = intrinsicHeight.takeIf { it > 0 } ?: return null
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            val canvas = Canvas(it)
            setBounds(0, 0, width, height)
            draw(canvas)
        }
    }

    companion object {
        private const val TAG = "RecentWallpapersStore"
        private const val TAG_DESCRIPTION = "recent_wallpaper"
        private const val THUMBNAIL_MAX_SIZE = 640
        private const val THUMBNAIL_QUALITY = 90

        private const val JSON_LAST_HOME = "last_home"
        private const val JSON_LAST_LOCK = "last_lock"
        private const val JSON_HOME = "home"
        private const val JSON_LOCK = "lock"
        private const val JSON_ID = "id"
        private const val JSON_COMPONENT = "component"
        private const val JSON_COLOR = "color"
        private const val JSON_TITLE = "title"
        private const val JSON_UPDATED = "updated"

        private const val PREFIX_FULL = "full-"
        private const val PREFIX_THUMB = "thumb-"
        private const val PREFIX_DESCRIPTION = "desc-"

        private fun fullName(key: String) = PREFIX_FULL + key

        private fun thumbName(key: String) = "$PREFIX_THUMB$key.webp"

        private fun descriptionName(key: String) = "$PREFIX_DESCRIPTION$key.xml"

        private fun keyOf(fileName: String): String? =
            when {
                fileName.startsWith(PREFIX_FULL) -> fileName.removePrefix(PREFIX_FULL)
                fileName.startsWith(PREFIX_THUMB) ->
                    fileName.removePrefix(PREFIX_THUMB).removeSuffix(".webp")
                fileName.startsWith(PREFIX_DESCRIPTION) ->
                    fileName.removePrefix(PREFIX_DESCRIPTION).removeSuffix(".xml")
                else -> null
            }

        /** Makes [id] safe to use in a file name. */
        fun sanitize(id: String): String = id.replace(Regex("[^A-Za-z0-9._-]"), "_")

        @Volatile private var instance: RecentWallpapersStore? = null

        @JvmStatic
        fun get(context: Context): RecentWallpapersStore =
            instance
                ?: synchronized(this) {
                    instance ?: RecentWallpapersStore(context).also { instance = it }
                }
    }
}
