package org.fossify.gallery.helpers

import android.content.Context
import android.provider.MediaStore
import org.fossify.commons.helpers.isRPlus
import org.fossify.gallery.extensions.config

/**
 * fork: cheap "did anything change since the last full scan?" check.
 *
 * Replaces the old approach of re-scanning every folder on every onResume and polling MediaStore every 3 s.
 * MediaStore.getGeneration() is bumped by the system on any insert/update/delete, so comparing it costs one
 * binder call instead of a full scan. Settings that change what a grid shows are folded into the stamp too.
 * Before Android 11 there is no generation counter, so every stamp is unique and the old behaviour remains.
 */
object MediaChangeTracker {
    @Volatile
    private var localChanges = 0L

    data class Stamp(val key: String, val value: String)

    /** Call after file operations the system media index may not see (e.g. renames to hidden names). */
    fun markLocalChange() {
        localChanges++
    }

    fun stamp(context: Context, path: String): Stamp {
        val config = context.config
        val settings = listOf(
            config.filterMedia,
            config.shouldShowHidden,
            config.temporarilyShowExcluded,
            config.getFolderSorting(path),
            config.getFolderGrouping(path),
            config.fileLoadingPriority,
            config.excludedFolders.hashCode(),
            config.includedFolders.hashCode()
        ).joinToString(",")

        return Stamp(path, "${mediaStoreGeneration(context)}:$localChanges:$settings")
    }

    fun isStillFresh(context: Context, stamp: Stamp?): Boolean {
        return stamp != null && stamp == stamp(context, stamp.key)
    }

    private fun mediaStoreGeneration(context: Context): String {
        if (!isRPlus()) {
            return System.nanoTime().toString()
        }

        return try {
            MediaStore.getExternalVolumeNames(context)
                .sorted()
                .joinToString("|") { "$it=${MediaStore.getGeneration(context, it)}" }
        } catch (e: Exception) {
            System.nanoTime().toString()
        }
    }
}
