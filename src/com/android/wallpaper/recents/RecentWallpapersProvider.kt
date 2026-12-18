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

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import com.android.wallpaper.recents.RecentWallpapersContract.COLUMN_COMPONENT
import com.android.wallpaper.recents.RecentWallpapersContract.COLUMN_ID
import com.android.wallpaper.recents.RecentWallpapersContract.COLUMN_LAST_UPDATED
import com.android.wallpaper.recents.RecentWallpapersContract.COLUMN_PLACEHOLDER_COLOR
import com.android.wallpaper.recents.RecentWallpapersContract.COLUMN_TITLE
import com.android.wallpaper.recents.RecentWallpapersContract.KEY_SCREEN
import com.android.wallpaper.recents.RecentWallpapersContract.LIST_RECENTS_URI
import com.android.wallpaper.recents.RecentWallpapersContract.PATH_LIST_RECENTS
import com.android.wallpaper.recents.RecentWallpapersContract.PATH_SET_WALLPAPER
import com.android.wallpaper.recents.RecentWallpapersContract.PATH_THUMB
import com.android.wallpaper.recents.RecentWallpapersContract.SCREEN_HOME
import com.android.wallpaper.recents.RecentWallpapersContract.SCREEN_LOCK
import java.io.FileNotFoundException

/** Serves [RecentWallpapersStore] to the picker itself and to the launcher. */
class RecentWallpapersProvider : ContentProvider() {

    private lateinit var store: RecentWallpapersStore
    private lateinit var handler: Handler

    private val colorsChangedListener =
        WallpaperManager.OnColorsChangedListener { _: WallpaperColors?, _: Int ->
            // Keep up while this process runs; otherwise the next request catches up.
            syncAndNotify()
        }

    override fun onCreate(): Boolean {
        val context = context ?: return false
        store = RecentWallpapersStore.get(context)
        handler = Handler(HandlerThread(TAG).apply { start() }.looper)
        WallpaperManager.getInstance(context)
            .addOnColorsChangedListener(colorsChangedListener, handler)
        handler.post { syncAndNotify() }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val segments = uri.pathSegments
        if (segments.firstOrNull() != PATH_LIST_RECENTS) return null
        syncAndNotify()
        val screen = if (segments.getOrNull(1) == SCREEN_LOCK) SCREEN_LOCK else SCREEN_HOME
        val cursor = MatrixCursor(COLUMNS)
        // The picker lists the partner's wallpapers on its own; the launcher only has these.
        val entries =
            if (callingPackage == context?.packageName) store.list(screen)
            else store.listWithPartnerWallpapers(screen)
        entries.forEach { entry ->
            cursor
                .newRow()
                .add(COLUMN_ID, entry.id)
                .add(COLUMN_PLACEHOLDER_COLOR, entry.placeholderColor)
                .add(COLUMN_COMPONENT, entry.component?.flattenToString())
                .add(COLUMN_TITLE, entry.title)
                .add(COLUMN_LAST_UPDATED, entry.lastUpdated)
        }
        context?.contentResolver?.let { cursor.setNotificationUri(it, LIST_RECENTS_URI) }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val segments = uri.pathSegments
        if (segments.size < 2 || segments[0] != PATH_THUMB) {
            throw FileNotFoundException("Invalid thumbnail uri $uri")
        }
        val file =
            store.thumbnailFile(segments[1])
                ?: throw FileNotFoundException("No thumbnail for ${segments[1]}")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        if (uri.pathSegments.firstOrNull() != PATH_SET_WALLPAPER || values == null) return 0
        val id = values.getAsString(COLUMN_ID) ?: return 0
        syncAndNotify()
        val applied = store.apply(id, values.getAsString(KEY_SCREEN))
        if (applied) notifyChange()
        return if (applied) 1 else 0
    }

    override fun getType(uri: Uri): String =
        if (uri.pathSegments.firstOrNull() == PATH_THUMB) "image/webp"
        else "vnd.android.cursor.dir/recent_wallpapers"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun syncAndNotify() {
        if (store.sync()) notifyChange()
    }

    private fun notifyChange() {
        context?.contentResolver?.notifyChange(LIST_RECENTS_URI, null)
    }

    private companion object {
        const val TAG = "RecentWallpapersProvider"
        val COLUMNS =
            arrayOf(
                COLUMN_ID,
                COLUMN_PLACEHOLDER_COLOR,
                COLUMN_COMPONENT,
                COLUMN_TITLE,
                COLUMN_LAST_UPDATED,
            )
    }
}
