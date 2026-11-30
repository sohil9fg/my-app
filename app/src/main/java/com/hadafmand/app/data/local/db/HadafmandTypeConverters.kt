package com.hadafmand.app.data.local.db

import androidx.room.TypeConverter
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType

/**
 * Deterministic String-backed Room [TypeConverter]s for all domain enums stored in `hadafmand.db`.
 * Uses exact enum names (never ordinal positions) so schema stability is preserved across versions.
 */
class HadafmandTypeConverters {

    @TypeConverter
    fun fromAssignmentStatus(value: AssignmentStatus): String = value.name

    @TypeConverter
    fun toAssignmentStatus(value: String): AssignmentStatus = AssignmentStatus.valueOf(value)

    @TypeConverter
    fun fromAssignmentPriority(value: AssignmentPriority): String = value.name

    @TypeConverter
    fun toAssignmentPriority(value: String): AssignmentPriority = AssignmentPriority.valueOf(value)

    @TypeConverter
    fun fromExamType(value: ExamType): String = value.name

    @TypeConverter
    fun toExamType(value: String): ExamType = ExamType.valueOf(value)

    @TypeConverter
    fun fromStudyPlanType(value: StudyPlanType): String = value.name

    @TypeConverter
    fun toStudyPlanType(value: String): StudyPlanType = StudyPlanType.valueOf(value)

    @TypeConverter
    fun fromStudyPlanStatus(value: StudyPlanStatus): String = value.name

    @TypeConverter
    fun toStudyPlanStatus(value: String): StudyPlanStatus = StudyPlanStatus.valueOf(value)

    @TypeConverter
    fun fromPlanItemStatus(value: PlanItemStatus): String = value.name

    @TypeConverter
    fun toPlanItemStatus(value: String): PlanItemStatus = PlanItemStatus.valueOf(value)

    @TypeConverter
    fun fromAttachmentLifecycleState(value: AttachmentLifecycleState): String = value.name

    @TypeConverter
    fun toAttachmentLifecycleState(value: String): AttachmentLifecycleState =
        AttachmentLifecycleState.valueOf(value)
}
