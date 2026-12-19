package com.hadafmand.app.domain.assistant

import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.StudySessionEntity
import org.json.JSONObject

/** Complete, versioned snapshots. Missing legacy fields never authorize a destructive undo. */
internal object AcademicUndoSnapshots {
    fun assignment(a: AssignmentEntity): String = snapshot("ASSIGNMENT", linkedMapOf(
        "id" to a.id, "subjectId" to a.subjectId, "subjectNameSnapshot" to a.subjectNameSnapshot,
        "title" to a.title, "description" to a.description, "dueDateJalali" to a.dueDateJalali,
        "dueMinuteOfDay" to a.dueMinuteOfDay, "priority" to a.priority.name, "status" to a.status.name,
        "estimatedMinutes" to a.estimatedMinutes, "actualMinutes" to a.actualMinutes,
        "completedAtUtcMillis" to a.completedAtUtcMillis, "createdAtUtcMillis" to a.createdAtUtcMillis,
        "updatedAtUtcMillis" to a.updatedAtUtcMillis
    ))

    fun exam(e: ExamEntity): String = snapshot("EXAM", linkedMapOf(
        "id" to e.id, "subjectId" to e.subjectId, "subjectNameSnapshot" to e.subjectNameSnapshot,
        "title" to e.title, "syllabusNotes" to e.syllabusNotes, "examDateJalali" to e.examDateJalali,
        "startMinuteOfDay" to e.startMinuteOfDay, "durationMinutes" to e.durationMinutes,
        "examType" to e.examType.name, "scoreObtained" to e.scoreObtained, "maxScore" to e.maxScore,
        "createdAtUtcMillis" to e.createdAtUtcMillis, "updatedAtUtcMillis" to e.updatedAtUtcMillis
    ))

    fun studySession(s: StudySessionEntity): String = snapshot("STUDY_SESSION", linkedMapOf(
        "id" to s.id, "subjectId" to s.subjectId, "planItemId" to s.planItemId,
        "assignmentId" to s.assignmentId, "sessionDateJalali" to s.sessionDateJalali,
        "subjectNameSnapshot" to s.subjectNameSnapshot, "startedAtUtcMillis" to s.startedAtUtcMillis,
        "endedAtUtcMillis" to s.endedAtUtcMillis, "focusedMinutes" to s.focusedMinutes,
        "selfFocusRating" to s.selfFocusRating, "notes" to s.notes
    ))

    fun overlay(o: com.hadafmand.app.core.holidays.CalendarDayOverlay): String = snapshot("CALENDAR_OVERLAY", linkedMapOf(
        "id" to o.id, "jalaliDateInt" to o.jalaliDateInt, "layer" to o.layer.name,
        "title" to o.title, "notes" to o.notes, "createdAtUtcMillis" to o.createdAtUtcMillis
    ))

    fun parseOverlay(recorded: String?): com.hadafmand.app.core.holidays.CalendarDayOverlay? = runCatching {
        if (recorded == null) return null
        val json = JSONObject(recorded)
        val candidate = com.hadafmand.app.core.holidays.CalendarDayOverlay(
            id = json.getString("id"), jalaliDateInt = json.getInt("jalaliDateInt"),
            layer = com.hadafmand.app.core.holidays.CalendarHolidayLayer.valueOf(json.getString("layer")),
            title = json.getString("title"), notes = if (json.isNull("notes")) null else json.getString("notes"),
            createdAtUtcMillis = json.getLong("createdAtUtcMillis")
        )
        candidate.takeIf { matches(recorded, overlay(it)) }
    }.getOrNull()

    fun matches(recorded: String?, live: String): Boolean = runCatching {
        if (recorded == null) return false
        val expected = JSONObject(live)
        val actual = JSONObject(recorded)
        if (actual.length() != expected.length()) return false
        expected.keys().asSequence().all { key ->
            if (!actual.has(key)) return@all false
            val value = expected.get(key)
            val recordedValue = actual.get(key)
            when {
                value === JSONObject.NULL -> recordedValue === JSONObject.NULL
                value is Number -> recordedValue is Number && value.toString() == recordedValue.toString()
                else -> value == recordedValue
            }
        }
    }.getOrDefault(false)

    private fun snapshot(type: String, fields: Map<String, Any?>): String = JSONObject().apply {
        put("snapshotVersion", 2)
        put("entityType", type)
        fields.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
    }.toString()
}
