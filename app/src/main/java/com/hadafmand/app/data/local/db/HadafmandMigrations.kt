package com.hadafmand.app.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hadafmand.app.data.local.entity.SystemMetadataEntity

/**
 * Single row returned by SQLite `PRAGMA foreign_key_check`.
 */
data class ForeignKeyViolation(
    val table: String,
    val rowId: Long?,
    val parentTable: String,
    val foreignKeyIndex: Int
)

/**
 * Raised when a migration or post-migration verification detects a broken foreign key, missing
 * integrity trigger/index, unexpected row loss during table rebuild, or invalid migration registry.
 *
 * Always causes the enclosing migration savepoint/transaction to roll back completely; never
 * swallowed silently.
 */
class DatabaseMigrationIntegrityException(
    message: String,
    val violations: List<ForeignKeyViolation> = emptyList(),
    cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Diagnostic snapshot of a live SQLite database instance backing [HadafmandDatabase].
 */
data class DatabaseStatusReport(
    val userVersion: Int,
    val journalMode: String,
    val foreignKeysEnabled: Boolean,
    val roomIdentityHash: String?,
    val userTables: Set<String>,
    val installedPartialIndexes: Set<String>,
    val installedTriggers: Set<String>,
    val missingBaselineTables: Set<String>,
    val missingIntegrityIndexes: Set<String>,
    val missingIntegrityTriggers: Set<String>,
    val foreignKeyViolations: List<ForeignKeyViolation>,
    val schemaIntegrityVersion: Int?,
    val hasLastMigrationUtcMillisColumn: Boolean,
    val lastMigrationUtcMillis: Long?
) {
    val isHealthy: Boolean
        get() = foreignKeysEnabled &&
            missingBaselineTables.isEmpty() &&
            missingIntegrityIndexes.isEmpty() &&
            missingIntegrityTriggers.isEmpty() &&
            foreignKeyViolations.isEmpty()
}

/**
 * Central Room/SQLite migration registry and Safe Migration Protocol for `hadafmand.db`
 * (Phase 2 Sub-phase G).
 *
 * Architectural guarantees:
 * 1. **Zero Destructive Fallback**: [HadafmandDatabase] never registers
 *    `fallbackToDestructiveMigration*`. Missing migration paths fail fast instead of wiping
 *    student academic records.
 * 2. **Honest Registry State**: Schema v1 (`version = 1`, identityHash
 *    `5de301454db6bbdd96ecc5259902ba06`) contains the 11 core operational tables. Future tables
 *    belong to subsequent phases; therefore [ALL_MIGRATIONS] is intentionally empty at v1 and
 *    contains no synthetic or speculative migrations. Future `MIGRATION_1_2`, `MIGRATION_2_3`, ...
 *    will be registered here only when their real target entities and schema JSON exist.
 * 3. **Safe Migration Protocol**: Every future migration built with [createSafeMigration] executes
 *    inside an atomic SQLite transaction or nested `SAVEPOINT`, preserves all data, re-installs
 *    [HadafmandDatabaseIntegrity], enforces zero violations via `PRAGMA foreign_key_check`,
 *    verifies table/index/trigger completeness, and records `lastMigrationUtcMillis` in
 *    `system_metadata` ONLY after all checks succeed.
 */
object HadafmandMigrations {

    const val EXPECTED_V1_IDENTITY_HASH: String = "5de301454db6bbdd96ecc5259902ba06"

    /**
     * Target metadata column name for recording the UTC timestamp of the last successful migration.
     *
     * Note on Schema v1 compatibility: Schema v1 (`identityHash = 5de301454db6bbdd96ecc5259902ba06`)
     * intentionally does not include this column yet so v1 remains untouched. When a future v1->v2
     * migration adds `lastMigrationUtcMillis` to `system_metadata`, [recordMigrationSuccess]
     * automatically detects and populates it strictly after all integrity checks pass.
     */
    const val LAST_MIGRATION_UTC_MILLIS_COLUMN: String = "lastMigrationUtcMillis"

    val EXPECTED_V1_TABLES: Set<String> = setOf(
        "system_metadata",
        "student_profile",
        "subjects",
        "class_sessions",
        "assignments",
        "exams",
        "study_plans",
        "plan_items",
        "study_sessions",
        "reminders",
        "attachments"
    )

    private val SAFE_SQL_IDENTIFIER_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /**
     * Central production migration registry wired into [HadafmandDatabase.create].
     *
     * Currently empty because production schema is at version 1 (`SCHEMA_VERSION = 1`).
     * Do NOT insert dummy or speculative migrations here before real v2+ entities exist.
     */
    val ALL_MIGRATIONS: Array<Migration> = emptyArray()

    /**
     * Validates that a migration registry is strictly forward-only, free of duplicate transitions,
     * does not exceed [currentSchemaVersion], and provides a reachable path from version 1 to
     * [currentSchemaVersion].
     */
    fun validateMigrationRegistry(
        migrations: Array<Migration> = ALL_MIGRATIONS,
        currentSchemaVersion: Int = HadafmandDatabase.SCHEMA_VERSION
    ) {
        require(currentSchemaVersion >= 1) {
            "currentSchemaVersion must be >= 1, got $currentSchemaVersion"
        }

        val seenEdges = mutableSetOf<Pair<Int, Int>>()
        val adjacency = mutableMapOf<Int, MutableSet<Int>>()

        for (migration in migrations) {
            if (migration.startVersion < 1 || migration.endVersion <= migration.startVersion) {
                throw DatabaseMigrationIntegrityException(
                    "Invalid migration version range ${migration.startVersion} -> ${migration.endVersion}"
                )
            }
            if (migration.endVersion > currentSchemaVersion) {
                throw DatabaseMigrationIntegrityException(
                    "Migration ${migration.startVersion} -> ${migration.endVersion} exceeds current schema version $currentSchemaVersion"
                )
            }
            val edge = migration.startVersion to migration.endVersion
            if (!seenEdges.add(edge)) {
                throw DatabaseMigrationIntegrityException(
                    "Duplicate migration registered for version transition ${edge.first} -> ${edge.second}"
                )
            }
            adjacency.getOrPut(migration.startVersion) { mutableSetOf() }.add(migration.endVersion)
        }

        if (currentSchemaVersion == 1 && migrations.isNotEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "Schema version 1 must not register migrations in ALL_MIGRATIONS"
            )
        }

        if (currentSchemaVersion > 1) {
            val visited = mutableSetOf<Int>()
            val queue = ArrayDeque<Int>()
            queue.add(1)
            visited.add(1)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (current == currentSchemaVersion) return
                for (next in adjacency[current].orEmpty()) {
                    if (visited.add(next)) {
                        queue.add(next)
                    }
                }
            }
            throw DatabaseMigrationIntegrityException(
                "No valid migration chain reaches schema version $currentSchemaVersion from version 1"
            )
        }
    }

    /**
     * Factory creating a Room [Migration] wrapped in the Hadafmand Safe Migration Protocol.
     *
     * Guarantees:
     * - Atomic execution (uses SQLite `SAVEPOINT` when already inside Room's upgrade transaction,
     *   or starts an explicit transaction when invoked standalone) so any failure rolls back 100%
     *   of DDL/DML changes without partial state.
     * - Re-installs [HadafmandDatabaseIntegrity] after schema changes (unless disabled for
     *   specialized intermediate steps).
     * - Enforces `PRAGMA foreign_key_check` == 0 violations across the entire database.
     * - Verifies all baseline tables + [additionalRequiredTables], triggers, and partial unique
     *   indexes are intact.
     * - Records `lastMigrationUtcMillis` (when the column exists in `system_metadata`) and updates
     *   `updatedAtUtcMillis` ONLY after every verification check succeeds.
     */
    fun createSafeMigration(
        startVersion: Int,
        endVersion: Int,
        additionalRequiredTables: Set<String> = emptySet(),
        targetIntegrityVersion: Int = SystemMetadataEntity.CURRENT_SCHEMA_INTEGRITY_VERSION,
        reinstallIntegrityContract: Boolean = true,
        nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
        migrateBody: (SupportSQLiteDatabase) -> Unit
    ): Migration {
        require(startVersion >= 1 && endVersion > startVersion) {
            "Safe migration requires 1 <= startVersion < endVersion, got $startVersion -> $endVersion"
        }
        return object : Migration(startVersion, endVersion) {
            override fun migrate(db: SupportSQLiteDatabase) {
                executeSafeMigration(
                    db = db,
                    startVersion = startVersion,
                    endVersion = endVersion,
                    additionalRequiredTables = additionalRequiredTables,
                    targetIntegrityVersion = targetIntegrityVersion,
                    reinstallIntegrityContract = reinstallIntegrityContract,
                    nowUtcMillisProvider = nowUtcMillisProvider,
                    migrateBody = migrateBody
                )
            }
        }
    }

    /**
     * Executes a single schema migration step under full transactional / savepoint protection,
     * integrity contract re-installation, `PRAGMA foreign_key_check`, and post-success metadata
     * recording.
     *
     * Note: Deliberately avoids modifying non-transactional PRAGMAs such as `PRAGMA foreign_keys`
     * inside an active transaction (which SQLite ignores).
     */
    fun executeSafeMigration(
        db: SupportSQLiteDatabase,
        startVersion: Int,
        endVersion: Int,
        additionalRequiredTables: Set<String> = emptySet(),
        targetIntegrityVersion: Int = SystemMetadataEntity.CURRENT_SCHEMA_INTEGRITY_VERSION,
        reinstallIntegrityContract: Boolean = true,
        nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
        migrateBody: (SupportSQLiteDatabase) -> Unit
    ) {
        require(startVersion >= 1 && endVersion > startVersion) {
            "Safe migration requires 1 <= startVersion < endVersion, got $startVersion -> $endVersion"
        }
        require(!db.isReadOnly) {
            "Cannot execute migration $startVersion -> $endVersion on a read-only database"
        }

        val alreadyInTransaction = db.inTransaction()
        val savepointName = "sp_hadafmand_mig_${startVersion}_to_${endVersion}"

        if (alreadyInTransaction) {
            db.execSQL("SAVEPOINT $savepointName")
        } else {
            db.beginTransaction()
        }

        var succeeded = false
        try {
            migrateBody(db)

            if (reinstallIntegrityContract) {
                HadafmandDatabaseIntegrity.install(db)
            }

            verifyRequiredTablesExist(db, EXPECTED_V1_TABLES + additionalRequiredTables)
            if (reinstallIntegrityContract) {
                verifyIntegrityContractInstalled(db)
            }
            verifyForeignKeyIntegrity(db)

            recordMigrationSuccess(
                db = db,
                migrationUtcMillis = nowUtcMillisProvider(),
                targetIntegrityVersion = targetIntegrityVersion
            )

            if (alreadyInTransaction) {
                db.execSQL("RELEASE SAVEPOINT $savepointName")
            } else {
                db.setTransactionSuccessful()
            }
            succeeded = true
        } catch (t: Throwable) {
            if (alreadyInTransaction) {
                runCatching {
                    db.execSQL("ROLLBACK TO SAVEPOINT $savepointName")
                    db.execSQL("RELEASE SAVEPOINT $savepointName")
                }
            }
            throw t
        } finally {
            if (!alreadyInTransaction) {
                db.endTransaction()
            } else if (!succeeded) {
                // Savepoint was rolled back in catch; outer Room transaction will also abort on rethrow.
            }
        }
    }

    /**
     * Executes a data-preserving SQLite Table Rebuild inside an active migration transaction:
     * 1. Validates table identifiers to prevent malformed SQL.
     * 2. Counts rows in [tableName] before rebuild.
     * 3. Creates [tempTableName] with the target schema ([createTempTableSql]).
     * 4. Copies all rows using [copyDataSql].
     * 5. Verifies row count preservation when [verifyRowCountPreserved] is true (aborts before
     *    dropping [tableName] if any row would be lost).
     * 6. Drops [tableName] and atomically renames [tempTableName] to [tableName].
     * 7. Recreates any table-scoped standard indexes ([recreateStandardIndexesSql]).
     *
     * Callers using [executeSafeMigration] automatically get [HadafmandDatabaseIntegrity.install]
     * and `PRAGMA foreign_key_check` executed immediately after rebuild.
     */
    fun rebuildTableSafely(
        db: SupportSQLiteDatabase,
        tableName: String,
        tempTableName: String = "${tableName}_migration_new",
        createTempTableSql: String,
        copyDataSql: String,
        recreateStandardIndexesSql: List<String> = emptyList(),
        verifyRowCountPreserved: Boolean = true
    ) {
        requireValidSqlIdentifier(tableName, "tableName")
        requireValidSqlIdentifier(tempTableName, "tempTableName")
        require(tableName != tempTableName) {
            "tempTableName must differ from tableName ('$tableName')"
        }
        require(hasTable(db, tableName)) {
            "Cannot rebuild missing table '$tableName'"
        }

        val originalCount = countTableRows(db, tableName)

        db.execSQL("DROP TABLE IF EXISTS $tempTableName")
        db.execSQL(createTempTableSql)
        db.execSQL(copyDataSql)

        if (verifyRowCountPreserved) {
            val copiedCount = countTableRows(db, tempTableName)
            if (copiedCount != originalCount) {
                throw DatabaseMigrationIntegrityException(
                    "Table rebuild row count mismatch for '$tableName': expected $originalCount rows, copied $copiedCount"
                )
            }
        }

        db.execSQL("DROP TABLE $tableName")
        db.execSQL("ALTER TABLE $tempTableName RENAME TO $tableName")

        for (indexSql in recreateStandardIndexesSql) {
            db.execSQL(indexSql)
        }
    }

    /**
     * Runs `PRAGMA foreign_key_check` across the entire database and returns all violations.
     */
    fun runForeignKeyCheck(db: SupportSQLiteDatabase): List<ForeignKeyViolation> {
        val violations = mutableListOf<ForeignKeyViolation>()
        db.query("PRAGMA foreign_key_check").use { cursor ->
            while (cursor.moveToNext()) {
                val table = cursor.getString(0)
                val rowId = if (cursor.isNull(1)) null else cursor.getLong(1)
                val parentTable = cursor.getString(2)
                val fkIndex = cursor.getInt(3)
                violations += ForeignKeyViolation(
                    table = table,
                    rowId = rowId,
                    parentTable = parentTable,
                    foreignKeyIndex = fkIndex
                )
            }
        }
        return violations
    }

    /**
     * Throws [DatabaseMigrationIntegrityException] if `PRAGMA foreign_key_check` reports any
     * broken foreign key reference.
     */
    fun verifyForeignKeyIntegrity(db: SupportSQLiteDatabase) {
        val violations = runForeignKeyCheck(db)
        if (violations.isNotEmpty()) {
            val summary = violations.joinToString(limit = 5) { v ->
                "${v.table}(rowid=${v.rowId}) -> ${v.parentTable}[fk=${v.foreignKeyIndex}]"
            }
            throw DatabaseMigrationIntegrityException(
                message = "PRAGMA foreign_key_check detected ${violations.size} violation(s): $summary",
                violations = violations
            )
        }
    }

    /**
     * Checks whether [tableName] exists in `sqlite_master`.
     */
    fun hasTable(db: SupportSQLiteDatabase, tableName: String): Boolean {
        db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(tableName)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    /**
     * Checks whether [columnName] exists on [tableName] using `PRAGMA table_info`.
     */
    fun hasColumn(db: SupportSQLiteDatabase, tableName: String, columnName: String): Boolean {
        requireValidSqlIdentifier(tableName, "tableName")
        if (!hasTable(db, tableName)) return false
        db.query("PRAGMA table_info($tableName)").use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIdx) == columnName) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Inspects the live SQLite database and produces a full diagnostic [DatabaseStatusReport]
     * covering version, journal mode, FK enforcement, Room identity hash, tables, triggers,
     * partial unique indexes, `PRAGMA foreign_key_check`, and migration metadata.
     */
    fun inspectDatabaseStatus(db: SupportSQLiteDatabase): DatabaseStatusReport {
        val userVersion = db.query("PRAGMA user_version").use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
        val journalMode = db.query("PRAGMA journal_mode").use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0).lowercase() else "unknown"
        }
        val foreignKeysEnabled = db.query("PRAGMA foreign_keys").use { cursor ->
            cursor.moveToFirst() && cursor.getInt(0) == 1
        }

        val roomIdentityHash = if (hasTable(db, "room_master_table")) {
            db.query("SELECT identity_hash FROM room_master_table WHERE id = 42 LIMIT 1").use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } else {
            null
        }

        val userTables = queryMasterNames(
            db = db,
            sql = """
                SELECT name FROM sqlite_master
                WHERE type = 'table'
                  AND name NOT LIKE 'sqlite_%'
                  AND name NOT IN ('android_metadata', 'room_master_table')
            """.trimIndent()
        )
        val allIndexes = queryMasterNames(db, "SELECT name FROM sqlite_master WHERE type = 'index'")
        val allTriggers = queryMasterNames(db, "SELECT name FROM sqlite_master WHERE type = 'trigger'")

        val installedPartialIndexes = allIndexes.intersect(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES)
        val installedTriggers = allTriggers.intersect(HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES)

        val hasLastMigColumn = hasColumn(db, "system_metadata", LAST_MIGRATION_UTC_MILLIS_COLUMN)
        var schemaIntegrityVersion: Int? = null
        var lastMigrationUtcMillis: Long? = null

        if (hasTable(db, "system_metadata")) {
            val selectSql = if (hasLastMigColumn) {
                "SELECT schemaIntegrityVersion, $LAST_MIGRATION_UTC_MILLIS_COLUMN FROM system_metadata WHERE id = 1 LIMIT 1"
            } else {
                "SELECT schemaIntegrityVersion FROM system_metadata WHERE id = 1 LIMIT 1"
            }
            db.query(selectSql).use { cursor ->
                if (cursor.moveToFirst()) {
                    schemaIntegrityVersion = if (cursor.isNull(0)) null else cursor.getInt(0)
                    if (hasLastMigColumn && !cursor.isNull(1)) {
                        lastMigrationUtcMillis = cursor.getLong(1)
                    }
                }
            }
        }

        val violations = runForeignKeyCheck(db)

        return DatabaseStatusReport(
            userVersion = userVersion,
            journalMode = journalMode,
            foreignKeysEnabled = foreignKeysEnabled,
            roomIdentityHash = roomIdentityHash,
            userTables = userTables,
            installedPartialIndexes = installedPartialIndexes,
            installedTriggers = installedTriggers,
            missingBaselineTables = EXPECTED_V1_TABLES - userTables,
            missingIntegrityIndexes = HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES - installedPartialIndexes,
            missingIntegrityTriggers = HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES - installedTriggers,
            foreignKeyViolations = violations,
            schemaIntegrityVersion = schemaIntegrityVersion,
            hasLastMigrationUtcMillisColumn = hasLastMigColumn,
            lastMigrationUtcMillis = lastMigrationUtcMillis
        )
    }

    /**
     * Records migration success metadata on `system_metadata` (`id = 1`) ONLY after all migration
     * steps and integrity checks have passed.
     *
     * When `system_metadata.lastMigrationUtcMillis` exists (v2+ schemas), writes the exact
     * [migrationUtcMillis] timestamp there as well as advancing `updatedAtUtcMillis` monotonically.
     */
    internal fun recordMigrationSuccess(
        db: SupportSQLiteDatabase,
        migrationUtcMillis: Long,
        targetIntegrityVersion: Int = SystemMetadataEntity.CURRENT_SCHEMA_INTEGRITY_VERSION
    ) {
        require(migrationUtcMillis > 0L) {
            "migrationUtcMillis must be positive, got $migrationUtcMillis"
        }
        if (!hasTable(db, "system_metadata")) {
            throw DatabaseMigrationIntegrityException(
                "Cannot record migration success: system_metadata table is missing"
            )
        }
        if (hasColumn(db, "system_metadata", LAST_MIGRATION_UTC_MILLIS_COLUMN)) {
            db.execSQL(
                """
                UPDATE system_metadata
                SET $LAST_MIGRATION_UTC_MILLIS_COLUMN = ?,
                    updatedAtUtcMillis = MAX(updatedAtUtcMillis, ?),
                    schemaIntegrityVersion = MAX(schemaIntegrityVersion, ?)
                WHERE id = ?
                """.trimIndent(),
                arrayOf<Any?>(
                    migrationUtcMillis,
                    migrationUtcMillis,
                    targetIntegrityVersion,
                    SystemMetadataEntity.SINGLETON_ID
                )
            )
        } else {
            db.execSQL(
                """
                UPDATE system_metadata
                SET updatedAtUtcMillis = MAX(updatedAtUtcMillis, ?),
                    schemaIntegrityVersion = MAX(schemaIntegrityVersion, ?)
                WHERE id = ?
                """.trimIndent(),
                arrayOf<Any?>(
                    migrationUtcMillis,
                    targetIntegrityVersion,
                    SystemMetadataEntity.SINGLETON_ID
                )
            )
        }
    }

    private fun verifyRequiredTablesExist(db: SupportSQLiteDatabase, requiredTables: Set<String>) {
        val present = queryMasterNames(
            db = db,
            sql = """
                SELECT name FROM sqlite_master
                WHERE type = 'table'
                  AND name NOT LIKE 'sqlite_%'
                  AND name NOT IN ('android_metadata', 'room_master_table')
            """.trimIndent()
        )
        val missing = requiredTables - present
        if (missing.isNotEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "Post-migration table verification failed; missing tables: ${missing.sorted()}"
            )
        }
    }

    private fun verifyIntegrityContractInstalled(db: SupportSQLiteDatabase) {
        val indexes = queryMasterNames(db, "SELECT name FROM sqlite_master WHERE type = 'index'")
        val triggers = queryMasterNames(db, "SELECT name FROM sqlite_master WHERE type = 'trigger'")

        val missingIndexes = HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES - indexes
        val missingTriggers = HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES - triggers

        if (missingIndexes.isNotEmpty() || missingTriggers.isNotEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "Post-migration integrity contract incomplete: missingIndexes=${missingIndexes.sorted()}, " +
                    "missingTriggers=${missingTriggers.sorted()}"
            )
        }
    }

    private fun countTableRows(db: SupportSQLiteDatabase, tableName: String): Long {
        requireValidSqlIdentifier(tableName, "tableName")
        db.query("SELECT COUNT(*) FROM $tableName").use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    private fun queryMasterNames(db: SupportSQLiteDatabase, sql: String): Set<String> {
        val names = mutableSetOf<String>()
        db.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                names += cursor.getString(0)
            }
        }
        return names
    }

    private fun requireValidSqlIdentifier(identifier: String, paramName: String) {
        require(SAFE_SQL_IDENTIFIER_REGEX.matches(identifier)) {
            "Invalid SQLite identifier for $paramName: '$identifier'"
        }
    }
}
