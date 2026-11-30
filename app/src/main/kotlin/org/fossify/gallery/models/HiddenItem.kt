package org.fossify.gallery.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * fork: index of images hidden through this app (renamed in place with a leading dot).
 * The hidden space reads only this table, so it opens without scanning storage and never shows
 * unrelated hidden content such as app caches in .nomedia folders.
 */
@Entity(tableName = "hidden_media", indices = [Index(value = ["full_path"], unique = true)])
data class HiddenItem(
    @PrimaryKey(autoGenerate = true) var id: Long?,
    @ColumnInfo(name = "full_path") var path: String,
    @ColumnInfo(name = "original_path") var originalPath: String,
    @ColumnInfo(name = "date_taken") var dateTaken: Long,
    @ColumnInfo(name = "last_modified") var lastModified: Long,
    @ColumnInfo(name = "size") var size: Long,
    @ColumnInfo(name = "type") var type: Int,
    @ColumnInfo(name = "state") var state: Int,
    @ColumnInfo(name = "hidden_at") var hiddenAt: Long
) {
    companion object {
        // journal states, so an interrupted rename can be reconciled on the next start
        const val STATE_HIDING = 0
        const val STATE_HIDDEN = 1
        const val STATE_UNHIDING = 2
    }
}
