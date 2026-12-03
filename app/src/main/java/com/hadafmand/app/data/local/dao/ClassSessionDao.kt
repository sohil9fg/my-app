package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ClassSessionDao {

    @Query("SELECT * FROM class_sessions ORDER BY weekdayIndex ASC, startMinuteOfDay ASC")
    fun observeAllClassSessions(): Flow<List<ClassSessionEntity>>

    @Query("SELECT * FROM class_sessions WHERE weekdayIndex = :weekdayIndex ORDER BY startMinuteOfDay ASC")
    fun observeClassSessionsByWeekday(weekdayIndex: Int): Flow<List<ClassSessionEntity>>

    @Query("SELECT * FROM class_sessions WHERE subjectId = :subjectId ORDER BY weekdayIndex ASC, startMinuteOfDay ASC")
    fun observeClassSessionsForSubject(subjectId: Long): Flow<List<ClassSessionEntity>>

    @Query("SELECT * FROM class_sessions WHERE id = :id LIMIT 1")
    suspend fun getClassSessionById(id: Long): ClassSessionEntity?

    @Query("SELECT * FROM class_sessions ORDER BY weekdayIndex ASC, startMinuteOfDay ASC, id ASC")
    suspend fun getAllClassSessions(): List<ClassSessionEntity>

    @Query("SELECT * FROM class_sessions WHERE subjectId = :subjectId")
    suspend fun getClassSessionsForSubject(subjectId: Long): List<ClassSessionEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertClassSession(session: ClassSessionEntity): Long

    @Update
    suspend fun updateClassSession(session: ClassSessionEntity): Int

    @Query("DELETE FROM class_sessions WHERE id = :id")
    suspend fun deleteClassSessionById(id: Long): Int
}
