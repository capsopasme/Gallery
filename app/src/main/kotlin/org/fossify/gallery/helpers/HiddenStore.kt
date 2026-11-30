package org.fossify.gallery.helpers

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import org.fossify.commons.extensions.getFilenameFromPath
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.isGif
import org.fossify.commons.extensions.isImageFast
import org.fossify.commons.extensions.isRawFast
import org.fossify.commons.extensions.isSvg
import org.fossify.commons.extensions.isVideoFast
import org.fossify.gallery.databases.GalleryDatabase
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.favoritesDB
import org.fossify.gallery.extensions.mediaDB
import org.fossify.gallery.models.HiddenItem
import org.fossify.gallery.models.Medium
import java.io.File

/**
 * fork: hide / unhide images in place (leading dot) and keep the hidden_media index consistent.
 *
 * Safety rules:
 * - a target name that already exists is never overwritten (rename(2) would silently replace it)
 * - the file's last-modified time is untouched (plain rename)
 * - every rename is journaled (HIDING / UNHIDING) so an interrupted batch is repaired by [reconcile]
 * All functions do disk and database work and must be called off the main thread.
 */
object HiddenStore {
    data class Result(val succeeded: List<Pair<String, String>>, val failed: List<String>)

    private const val MAX_NAME_ATTEMPTS = 1000
    private const val MAX_IMPORT_DEPTH = 16

    private fun dao(context: Context) = GalleryDatabase.getInstance(context).HiddenItemsDao()

    fun getMedia(context: Context): ArrayList<Medium> {
        reconcile(context)
        val filter = context.config.filterMedia
        return dao(context).getAll()
            .filter { it.state == HiddenItem.STATE_HIDDEN && filter and it.type != 0 }
            .mapTo(ArrayList()) {
                // live size/mtime so thumbnails refresh after the file was edited in place
                val file = File(it.path)
                it.copy(size = file.length(), lastModified = file.lastModified()).toMedium()
            }
    }

    /**
     * Registers a file written inside the hidden space (an edited image saved in place or as a hidden copy),
     * so it shows up there. [sourcePath] is the hidden image it was made from; its date is kept.
     */
    fun track(context: Context, path: String, sourcePath: String?) {
        val file = File(path)
        if (!file.isFile || !file.name.startsWith('.')) {
            return
        }

        val dao = dao(context)
        val existing = dao.getByPath(path)
        val source = sourcePath?.let { dao.getByPath(it) }
        dao.insert(
            HiddenItem(
                id = null,
                path = path,
                originalPath = existing?.originalPath ?: "${path.getParentPath()}/${file.name.trimStart('.')}",
                dateTaken = existing?.dateTaken ?: source?.dateTaken ?: file.lastModified(),
                lastModified = file.lastModified(),
                size = file.length(),
                type = getType(path),
                state = HiddenItem.STATE_HIDDEN,
                hiddenAt = existing?.hiddenAt ?: System.currentTimeMillis()
            )
        )
        MediaChangeTracker.markLocalChange()
    }

    fun count(context: Context) = try {
        dao(context).count()
    } catch (e: Exception) {
        0
    }

    /** Hides the given media, returns old -> new paths of the successful ones. */
    fun hide(context: Context, media: List<Medium>): Result {
        val dao = dao(context)
        val succeeded = ArrayList<Pair<String, String>>()
        val failed = ArrayList<String>()
        for (medium in media) {
            val source = File(medium.path)
            if (source.name.startsWith('.') || !source.isFile) {
                failed.add(medium.path)
                continue
            }

            val target = freeTarget(source.parentFile!!, ".${source.name}")
            if (target == null) {
                failed.add(medium.path)
                continue
            }

            val lastModified = source.lastModified()
            val dateTaken = if (medium.taken > 0L) medium.taken else lastModified
            val item = HiddenItem(
                id = null,
                path = target.absolutePath,
                originalPath = source.absolutePath,
                dateTaken = dateTaken,
                lastModified = lastModified,
                size = source.length(),
                type = getType(source.absolutePath),
                state = HiddenItem.STATE_HIDING,
                hiddenAt = System.currentTimeMillis()
            )

            try {
                dao.insert(item)
            } catch (e: Exception) {
                failed.add(medium.path)
                continue
            }

            if (source.renameTo(target)) {
                dao.updateState(target.absolutePath, HiddenItem.STATE_HIDDEN)
                try {
                    context.favoritesDB.updateFavorite(
                        newFilename = target.name,
                        newFullPath = target.absolutePath,
                        newParentPath = target.parent!!,
                        oldPath = source.absolutePath
                    )
                    context.mediaDB.deleteMediumPath(source.absolutePath)
                } catch (ignored: Exception) {
                }
                succeeded.add(source.absolutePath to target.absolutePath)
            } else {
                dao.deletePath(target.absolutePath)
                failed.add(medium.path)
            }
        }

        finish(context, succeeded)
        return Result(succeeded, failed)
    }

    /** Restores hidden files to their original name (or a free variant of it). */
    fun unhide(context: Context, paths: List<String>): Result {
        val dao = dao(context)
        val succeeded = ArrayList<Pair<String, String>>()
        val failed = ArrayList<String>()
        for (path in paths) {
            val source = File(path)
            val item = dao.getByPath(path)
            val wantedName = item?.originalPath?.getFilenameFromPath()?.takeIf { it.isNotEmpty() && !it.startsWith('.') }
                ?: source.name.trimStart('.')
            val target = if (!source.isFile || wantedName.isEmpty()) null else freeTarget(source.parentFile!!, wantedName)
            if (target == null) {
                failed.add(path)
                continue
            }

            dao.updateState(path, HiddenItem.STATE_UNHIDING)
            if (source.renameTo(target)) {
                dao.deletePath(path)
                try {
                    context.favoritesDB.updateFavorite(
                        newFilename = target.name,
                        newFullPath = target.absolutePath,
                        newParentPath = target.parent!!,
                        oldPath = path
                    )
                } catch (ignored: Exception) {
                }
                succeeded.add(path to target.absolutePath)
            } else {
                dao.updateState(path, HiddenItem.STATE_HIDDEN)
                failed.add(path)
            }
        }

        finish(context, succeeded)
        return Result(succeeded, failed)
    }

    /** Call after hidden files were deleted for good. */
    fun forget(context: Context, paths: List<String>) {
        val dao = dao(context)
        paths.forEach {
            try {
                dao.deletePath(it)
            } catch (ignored: Exception) {
            }
        }
        MediaChangeTracker.markLocalChange()
    }

    /** Repairs the journal after an interrupted hide/unhide and drops entries whose file is gone. */
    fun reconcile(context: Context) {
        val dao = dao(context)
        dao.getAll().forEach { item ->
            val hiddenExists = File(item.path).isFile
            when (item.state) {
                HiddenItem.STATE_HIDING, HiddenItem.STATE_UNHIDING -> {
                    if (hiddenExists) {
                        dao.updateState(item.path, HiddenItem.STATE_HIDDEN)
                    } else {
                        dao.deletePath(item.path)
                    }
                }

                else -> if (!hiddenExists) {
                    dao.deletePath(item.path)
                }
            }
        }
    }

    /**
     * One-off import of images hidden earlier (e.g. by the official app): dot-prefixed images in regular
     * folders. Skips dot folders and folders with .nomedia (app caches) and Android's own trash/pending files.
     */
    fun importExisting(context: Context): Int {
        val roots = LinkedHashSet<File>()
        roots.add(Environment.getExternalStorageDirectory())
        context.getExternalFilesDirs(null).filterNotNull().forEach { appDir ->
            // /storage/XXXX-XXXX/Android/data/<pkg>/files -> /storage/XXXX-XXXX
            val path = appDir.absolutePath
            val idx = path.indexOf("/Android/")
            if (idx > 0) {
                roots.add(File(path.substring(0, idx)))
            }
        }

        val found = ArrayList<HiddenItem>()
        val now = System.currentTimeMillis()
        roots.forEach { root ->
            walk(root, 0) { file ->
                val path = file.absolutePath
                found.add(
                    HiddenItem(
                        id = null,
                        path = path,
                        originalPath = "${path.getParentPath()}/${file.name.trimStart('.')}",
                        dateTaken = file.lastModified(),
                        lastModified = file.lastModified(),
                        size = file.length(),
                        type = getType(path),
                        state = HiddenItem.STATE_HIDDEN,
                        hiddenAt = now
                    )
                )
            }
        }

        val dao = dao(context)
        val before = dao.count()
        dao.insertIfMissing(found)
        context.config.hiddenImportDone = true
        MediaChangeTracker.markLocalChange()
        return dao.count() - before
    }

    private fun walk(dir: File, depth: Int, onImage: (File) -> Unit) {
        if (depth > MAX_IMPORT_DEPTH) {
            return
        }

        val children = dir.listFiles() ?: return
        if (depth > 0 && children.any { it.name == ".nomedia" }) {
            return
        }

        for (child in children) {
            val name = child.name
            if (child.isDirectory) {
                if (name.startsWith('.') || (depth == 0 && name == "Android")) {
                    continue
                }
                walk(child, depth + 1, onImage)
            } else if (isImportCandidate(name) && child.length() > 0L) {
                onImage(child)
            }
        }
    }

    private fun isImportCandidate(name: String): Boolean {
        if (!name.startsWith('.') || name.length < 3 || name == ".nomedia") {
            return false
        }

        // MediaStore trash / pending items are system state, not user-hidden images
        if (name.startsWith(".trashed-") || name.startsWith(".pending-") || name.startsWith(".thumbdata")) {
            return false
        }

        return !name.isVideoFast() && (name.isImageFast() || name.isGif() || name.isRawFast() || name.isSvg())
    }

    private fun finish(context: Context, changed: List<Pair<String, String>>) {
        if (changed.isEmpty()) {
            return
        }

        MediaChangeTracker.markLocalChange()
        // let MediaStore drop the old entries and pick up restored files with their metadata
        val paths = changed.flatMap { listOf(it.first, it.second) }.toTypedArray()
        try {
            MediaScannerConnection.scanFile(context.applicationContext, paths, null, null)
        } catch (ignored: Exception) {
        }
    }

    private fun freeTarget(dir: File, wantedName: String): File? {
        val first = File(dir, wantedName)
        if (!first.exists()) {
            return first
        }

        val dot = wantedName.lastIndexOf('.')
        val hasExtension = dot > 0
        val base = if (hasExtension) wantedName.substring(0, dot) else wantedName
        val extension = if (hasExtension) wantedName.substring(dot) else ""
        for (i in 1 until MAX_NAME_ATTEMPTS) {
            val candidate = File(dir, "$base ($i)$extension")
            if (!candidate.exists()) {
                return candidate
            }
        }
        return null
    }

    private fun getType(path: String) = when {
        path.isGif() -> TYPE_GIFS
        path.isRawFast() -> TYPE_RAWS
        path.isSvg() -> TYPE_SVGS
        else -> TYPE_IMAGES
    }

    private fun HiddenItem.toMedium() = Medium(
        id = null,
        name = path.getFilenameFromPath(),
        path = path,
        parentPath = path.getParentPath(),
        modified = lastModified,
        taken = dateTaken,
        size = size,
        type = type,
        videoDuration = 0,
        isFavorite = false,
        deletedTS = 0L,
        mediaStoreId = 0L
    )
}
