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

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.util.Log

/**
 * Contract of [RecentWallpapersProvider], shared with clients such as the launcher.
 *
 * - `query(list_recent[/home_screen|/lock_screen])` lists the recent wallpapers of a screen, the
 *   current one first, with the columns [COLUMN_ID], [COLUMN_PLACEHOLDER_COLOR],
 *   [COLUMN_COMPONENT], [COLUMN_TITLE] and [COLUMN_LAST_UPDATED].
 * - `openFile(thumb/<id>)` opens the thumbnail of a recent wallpaper.
 * - `update(set_recent_wallpaper)` with [COLUMN_ID] and, optionally, [KEY_SCREEN] applies a
 *   recent wallpaper. Without a screen, it goes to the home screen, and to the lock screen too
 *   when the lock screen has no wallpaper of its own.
 */
object RecentWallpapersContract {
    const val AUTHORITY = "com.android.wallpaper.recents"
    const val PERMISSION = "com.android.wallpaper.permission.RECENT_WALLPAPERS"

    const val PATH_LIST_RECENTS = "list_recent"
    const val PATH_THUMB = "thumb"
    const val PATH_SET_WALLPAPER = "set_recent_wallpaper"

    const val COLUMN_ID = "id"
    const val COLUMN_PLACEHOLDER_COLOR = "placeholder_color"
    const val COLUMN_COMPONENT = "component"
    const val COLUMN_TITLE = "title"
    const val COLUMN_LAST_UPDATED = "last_updated"

    const val KEY_SCREEN = "screen"
    const val KEY_DESTINATION = "destination"
    const val KEY_SET_WALLPAPER_ENTRY_POINT = "set_wallpaper_entry_point"

    const val SCREEN_HOME = "home_screen"
    const val SCREEN_LOCK = "lock_screen"
    const val SCREEN_ALL = "all_screens"

    /** Most recent wallpapers kept per screen, the current one included. */
    const val MAX_RECENTS = 5

    val BASE_URI: Uri =
        Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(AUTHORITY).build()
    val LIST_RECENTS_URI: Uri = BASE_URI.buildUpon().appendPath(PATH_LIST_RECENTS).build()
    val SET_WALLPAPER_URI: Uri = BASE_URI.buildUpon().appendPath(PATH_SET_WALLPAPER).build()

    fun thumbnailUri(id: String, screen: String = SCREEN_HOME): Uri =
        BASE_URI.buildUpon()
            .appendPath(PATH_THUMB)
            .appendPath(id)
            .appendQueryParameter(KEY_DESTINATION, screen)
            .build()

    /**
     * Applies the recent wallpaper [id]. With a null [screen] the provider picks the screens.
     * Blocks on disk and binder work: call it off the main thread.
     */
    fun apply(context: Context, id: String, screen: String?, entryPoint: Int): Boolean {
        val values =
            ContentValues().apply {
                put(COLUMN_ID, id)
                if (screen != null) put(KEY_SCREEN, screen)
                put(KEY_SET_WALLPAPER_ENTRY_POINT, entryPoint)
            }
        return try {
            context.contentResolver.update(SET_WALLPAPER_URI, values, null) > 0
        } catch (e: Exception) {
            Log.e("RecentWallpapers", "Error setting recent wallpaper $id", e)
            false
        }
    }
}
