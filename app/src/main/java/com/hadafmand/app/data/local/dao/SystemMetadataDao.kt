package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SystemMetadataDao {

    @Query("SELECT * FROM system_metadata WHERE id = :id LIMIT 1")
    fun observeMetadata(id: Int = SystemMetadataEntity.SINGLETON_ID): Flow<SystemMetadataEntity?>

    @Query("SELECT * FROM system_metadata WHERE id = :id LIMIT 1")
    suspend fun getMetadata(id: Int = SystemMetadataEntity.SINGLETON_ID): SystemMetadataEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMetadataIfAbsent(metadata: SystemMetadataEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMetadata(metadata: SystemMetadataEntity): Long

    @Update
    suspend fun updateMetadata(metadata: SystemMetadataEntity): Int

    @Query("SELECT COUNT(*) FROM system_metadata")
    suspend fun countRows(): Int
}
