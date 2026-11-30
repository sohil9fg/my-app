package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface StudentProfileDao {

    @Query("SELECT * FROM student_profile WHERE id = :id LIMIT 1")
    fun observeProfile(id: Int = StudentProfileEntity.SINGLETON_ID): Flow<StudentProfileEntity?>

    @Query("SELECT * FROM student_profile WHERE id = :id LIMIT 1")
    suspend fun getProfile(id: Int = StudentProfileEntity.SINGLETON_ID): StudentProfileEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertProfile(profile: StudentProfileEntity): Long

    @Update
    suspend fun updateProfile(profile: StudentProfileEntity): Int

    @Query("DELETE FROM student_profile WHERE id = :id")
    suspend fun deleteProfile(id: Int = StudentProfileEntity.SINGLETON_ID): Int
}
