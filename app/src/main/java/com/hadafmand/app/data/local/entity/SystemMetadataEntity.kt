package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock

/**
 * Singleton system metadata table (`id = 1`) holding persistent app-level technical metadata:
 * active attachment generation ID, school timezone, active holiday pack version/hash,
 * leap calendar provenance version/hash, and schema integrity version.
 */
@Entity(tableName = "system_metadata")
data class SystemMetadataEntity(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    val activeAttachmentGenerationId: String,
    val schoolTimeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
    val activeHolidayPackVersion: String? = null,
    val activeHolidayPackSha256: String? = null,
    val leapCalendarSourceVersion: String = JalaliCalendarEngine.DEFAULT_TABLE_VERSION,
    val leapCalendarSourceSha256: String? = null,
    val schemaIntegrityVersion: Int = CURRENT_SCHEMA_INTEGRITY_VERSION,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        require(id == SINGLETON_ID) {
            "SystemMetadataEntity must use fixed singleton id=$SINGLETON_ID, got $id"
        }
        require(activeAttachmentGenerationId.isNotBlank()) {
            "activeAttachmentGenerationId must not be blank"
        }
        require(schoolTimeZoneId.isNotBlank()) {
            "schoolTimeZoneId must not be blank"
        }
        require(leapCalendarSourceVersion.isNotBlank()) {
            "leapCalendarSourceVersion must not be blank"
        }
        require(schemaIntegrityVersion >= 1) {
            "schemaIntegrityVersion must be >= 1, got $schemaIntegrityVersion"
        }
        if (activeHolidayPackSha256 != null) {
            require(SHA256_REGEX.matches(activeHolidayPackSha256)) {
                "activeHolidayPackSha256 must be a valid 64-character hex string"
            }
        }
        if (leapCalendarSourceSha256 != null) {
            require(SHA256_REGEX.matches(leapCalendarSourceSha256)) {
                "leapCalendarSourceSha256 must be a valid 64-character hex string"
            }
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }

    companion object {
        const val SINGLETON_ID: Int = 1
        const val CURRENT_SCHEMA_INTEGRITY_VERSION: Int = 1
        const val DEFAULT_INITIAL_GENERATION_ID: String = "gen_initial_v1"
        private val SHA256_REGEX = Regex("^[a-fA-F0-9]{64}$")
    }
}
