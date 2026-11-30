package org.fossify.gallery.interfaces

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.fossify.gallery.models.HiddenItem

@Dao
interface HiddenItemsDao {
    @Query("SELECT * FROM hidden_media")
    fun getAll(): List<HiddenItem>

    @Query("SELECT * FROM hidden_media WHERE full_path = :path")
    fun getByPath(path: String): HiddenItem?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(item: HiddenItem): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIfMissing(items: List<HiddenItem>)

    @Query("UPDATE hidden_media SET state = :state WHERE full_path = :path")
    fun updateState(path: String, state: Int)

    @Query("DELETE FROM hidden_media WHERE full_path = :path")
    fun deletePath(path: String)

    @Query("SELECT COUNT(*) FROM hidden_media")
    fun count(): Int
}
