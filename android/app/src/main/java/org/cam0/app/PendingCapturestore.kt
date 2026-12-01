// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * Where a captured photo's raw JPEG bytes live from the instant
 * they're captured until they're safely written to the user's chosen
 * save folder. Cam0 deliberately doesn't request a background
 * execution permission, so this on disk staging is what actually
 * protects a photo if the app process gets killed mid pipeline the
 * raw bytes are already durable on disk before any of the slow
 * decode/tone map/sharpen/save work starts, and [listPendingIds]
 * finds them again the next time the app actually runs.
 *
 * Backed up by [Context.getFilesDir] (app private, persistent storage,
 * unlike the cache dir it isn't something the OS may clear under
 * storage pressure).
 */
object PendingCaptureStore {

    private const val DIR_NAME = "pending_captures"

    /** Stages [jpegBytes] to durable storage before any processing happens. Returns an id to refer back to it. */
    fun stage(
        context: Context,
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        settingsText: String
    ): String {
        val id = UUID.randomUUID().toString()
        // jpg is the commit marker, listPendingIds looks for it, so write
        // it last. a kill before that just leaves orphan sidecars.
        rotationFile(context, id).writeText(rotationDegrees.toString())
        settingsFile(context, id).writeText(settingsText)
        jpegFile(context, id).writeBytes(jpegBytes)
        return id
    }

    fun readBytes(context: Context, id: String): ByteArray? =
        jpegFile(context, id).takeIf { it.exists() }?.readBytes()

    fun readRotationDegrees(context: Context, id: String): Int =
        rotationFile(context, id).takeIf { it.exists() }?.readText()?.toIntOrNull() ?: 0

    fun readSettings(context: Context, id: String): String? =
        settingsFile(context, id).takeIf { it.exists() }?.readText()

    /** Call once a capture is safely written to its real destination (or is confirmed unrecoverable). */
    fun remove(context: Context, id: String) {
        jpegFile(context, id).delete()
        rotationFile(context, id).delete()
        settingsFile(context, id).delete()
    }

    /** Any id still here didn't make it to a final save the last time the app ran. */
    fun listPendingIds(context: Context): List<String> =
        pendingDir(context).listFiles { file -> file.extension == "jpg" }
            ?.map { it.nameWithoutExtension }
            ?: emptyList()

    private fun jpegFile(context: Context, id: String) = File(pendingDir(context), "$id.jpg")
    private fun rotationFile(context: Context, id: String) = File(pendingDir(context), "$id.rotation")
    private fun settingsFile(context: Context, id: String) = File(pendingDir(context), "$id.settings")

    private fun pendingDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }
}