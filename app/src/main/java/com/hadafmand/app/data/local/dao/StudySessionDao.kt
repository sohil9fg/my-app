package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.StudySessionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface StudySessionDao {

    @Query("SELECT * FROM study_sessions ORDER BY sessionDateJalali DESC, startedAtUtcMillis DESC")
    fun observeAllStudySessions(): Flow<List<StudySessionEntity>>

    @Query("SELECT * FROM study_sessions WHERE sessionDateJalali = :sessionDateJalali ORDER BY startedAtUtcMillis ASC")
    fun observeStudySessionsByDate(sessionDateJalali: Int): Flow<List<StudySessionEntity>>

    @Query("SELECT * FROM study_sessions WHERE sessionDateJalali = :sessionDateJalali ORDER BY startedAtUtcMillis ASC")
    suspend fun getStudySessionsByDate(sessionDateJalali: Int): List<StudySessionEntity>

    @Query("SELECT * FROM study_sessions WHERE id = :id LIMIT 1")
    suspend fun getStudySessionById(id: Long): StudySessionEntity?

    @Query("SELECT COALESCE(SUM(focusedMinutes), 0) FROM study_sessions WHERE sessionDateJalali = :sessionDateJalali")
    suspend fun getTotalFocusedMinutesForDate(sessionDateJalali: Int): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStudySession(session: StudySessionEntity): Long

    @Update
    suspend fun updateStudySession(session: StudySessionEntity): Int

    @Query("DELETE FROM study_sessions WHERE id = :id")
    suspend fun deleteStudySessionById(id: Long): Int
}
