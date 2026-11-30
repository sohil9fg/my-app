package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.ExamEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ExamDao {

    @Query("SELECT * FROM exams ORDER BY examDateJalali ASC, startMinuteOfDay ASC, id ASC")
    fun observeAllExams(): Flow<List<ExamEntity>>

    @Query("SELECT * FROM exams WHERE examDateJalali = :examDateJalali ORDER BY startMinuteOfDay ASC, id ASC")
    fun observeExamsByDate(examDateJalali: Int): Flow<List<ExamEntity>>

    @Query("SELECT * FROM exams WHERE examDateJalali >= :fromDateJalali ORDER BY examDateJalali ASC, startMinuteOfDay ASC")
    fun observeUpcomingExams(fromDateJalali: Int): Flow<List<ExamEntity>>

    @Query("SELECT * FROM exams WHERE subjectId = :subjectId ORDER BY examDateJalali ASC")
    fun observeExamsForSubject(subjectId: Long): Flow<List<ExamEntity>>

    @Query("SELECT * FROM exams WHERE id = :id LIMIT 1")
    suspend fun getExamById(id: Long): ExamEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertExam(exam: ExamEntity): Long

    @Update
    suspend fun updateExam(exam: ExamEntity): Int

    @Query(
        """
        UPDATE exams
        SET scoreObtained = :scoreObtained,
            maxScore = :maxScore,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE id = :id
        """
    )
    suspend fun updateExamScore(
        id: Long,
        scoreObtained: Double?,
        maxScore: Double?,
        updatedAtUtcMillis: Long
    ): Int

    @Query("DELETE FROM exams WHERE id = :id")
    suspend fun deleteExamById(id: Long): Int
}
