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
 * Describes a foreign key constraint declared on [childTable] that references [parentTable].
 * Used by [HadafmandMigrations.findIncomingForeignKeyReferences] to prevent unsafe parent-table
 * rebuilds while foreign key constraints are active.
 */
data class IncomingForeignKeyReference(
    val childTable: String,
    val parentTable: String,
    val fromColumn: String,
    val toColumn: String,
    val onDeleteAction: String,
    val onUpdateAction: String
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
     * Validates that a migration registry forms **strictly one** unambiguous, forward-only,
     * acyclic migration chain from [initialSchemaVersion] (default `1`) to [currentSchemaVersion],
     * with zero unused, disconnected, parallel, duplicate, cyclic, or dead-end migrations.
     *
     * Special baseline case:
     * - When [currentSchemaVersion] == [initialSchemaVersion] (currently Schema v1 -> v1),
     *   an empty registry is valid and any registered migration is rejected.
     *
     * Rejected graph defects (all throwing [DatabaseMigrationIntegrityException]):
     * 1. Self-loop (`startVersion == endVersion`).
     * 2. Versions outside `[initialSchemaVersion..currentSchemaVersion]`.
     * 3. Duplicate / parallel migrations sharing the same `(startVersion, endVersion)`.
     * 4. Cycles in the migration graph (e.g., `1 -> 2 -> 1` or `1 -> 2 -> 3 -> 1`).
     * 5. Downgrade / reverse migrations (`endVersion < startVersion`).
     * 6. Missing path / gap failing to reach [currentSchemaVersion] from [initialSchemaVersion].
     * 7. Dead-end branches that diverge from the chain without reaching [currentSchemaVersion].
     * 8. Disconnected / orphan migrations unreachable from [initialSchemaVersion].
     * 9. Ambiguous / multiple valid paths from [initialSchemaVersion] to [currentSchemaVersion].
     */
    fun validateMigrationRegistry(
        migrations: Array<Migration> = ALL_MIGRATIONS,
        currentSchemaVersion: Int = HadafmandDatabase.SCHEMA_VERSION,
        initialSchemaVersion: Int = 1
    ) {
        if (initialSchemaVersion < 1) {
            throw DatabaseMigrationIntegrityException(
                "initialSchemaVersion must be >= 1, got $initialSchemaVersion"
            )
        }
        if (currentSchemaVersion < initialSchemaVersion) {
            throw DatabaseMigrationIntegrityException(
                "currentSchemaVersion ($currentSchemaVersion) must be >= initialSchemaVersion ($initialSchemaVersion)"
            )
        }

        if (currentSchemaVersion == initialSchemaVersion) {
            if (migrations.isNotEmpty()) {
                val edgeList = migrations.joinToString { "${it.startVersion} -> ${it.endVersion}" }
                throw DatabaseMigrationIntegrityException(
                    "Schema version $currentSchemaVersion requires an empty migration registry, but found: [$edgeList]"
                )
            }
            return
        }

        if (migrations.isEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "No migrations registered to reach schema version $currentSchemaVersion from version $initialSchemaVersion"
            )
        }

        val seenEdges = mutableSetOf<Pair<Int, Int>>()
        val rawAdjacency = mutableMapOf<Int, MutableList<Int>>()
        val allNodes = mutableSetOf<Int>()

        // Phase 1: Validate individual version bounds, self-loops, and exact duplicate/parallel edges.
        for (migration in migrations) {
            val start = migration.startVersion
            val end = migration.endVersion

            if (start == end) {
                throw DatabaseMigrationIntegrityException(
                    "Invalid self-loop migration $start -> $end (startVersion and endVersion must differ)"
                )
            }
            if (start < initialSchemaVersion || end < initialSchemaVersion) {
                throw DatabaseMigrationIntegrityException(
                    "Invalid migration $start -> $end: versions must be >= initialSchemaVersion ($initialSchemaVersion)"
                )
            }
            if (start > currentSchemaVersion || end > currentSchemaVersion) {
                throw DatabaseMigrationIntegrityException(
                    "Invalid migration $start -> $end: versions exceed currentSchemaVersion ($currentSchemaVersion)"
                )
            }

            val edge = start to end
            if (!seenEdges.add(edge)) {
                throw DatabaseMigrationIntegrityException(
                    "Duplicate/parallel migration registered for version transition $start -> $end"
                )
            }

            rawAdjacency.getOrPut(start) { mutableListOf() }.add(end)
            allNodes += start
            allNodes += end
        }

        // Phase 2: Explicit 3-color DFS cycle detection across all registered nodes.
        detectCycleOrThrow(allNodes = allNodes, adjacency = rawAdjacency)

        // Phase 3: Enforce strict forward-only transitions (no downgrades/reverse edges).
        for (migration in migrations) {
            if (migration.endVersion < migration.startVersion) {
                throw DatabaseMigrationIntegrityException(
                    "Downgrade/reverse migration ${migration.startVersion} -> ${migration.endVersion} is strictly forbidden"
                )
            }
        }

        // Phase 4: Build deterministic forward and reverse adjacency maps.
        val forwardAdjacency = rawAdjacency.mapValues { (_, targets) -> targets.sorted() }
        val reverseAdjacency = mutableMapOf<Int, MutableList<Int>>()
        for ((from, targets) in forwardAdjacency) {
            for (to in targets) {
                reverseAdjacency.getOrPut(to) { mutableListOf() }.add(from)
            }
        }

        val forwardReachable = collectReachableNodes(initialSchemaVersion, forwardAdjacency)
        val backwardReachable = collectReachableNodes(currentSchemaVersion, reverseAdjacency)

        // Phase 5: Ensure target schema version is reachable from initialSchemaVersion.
        if (currentSchemaVersion !in forwardReachable) {
            val disconnected = migrations
                .filter { it.startVersion !in forwardReachable }
                .map { "${it.startVersion} -> ${it.endVersion}" }
            val extraDetail = if (disconnected.isNotEmpty()) {
                "; disconnected migration(s): $disconnected"
            } else {
                ""
            }
            throw DatabaseMigrationIntegrityException(
                "No valid migration path reaches schema version $currentSchemaVersion from version $initialSchemaVersion$extraDetail"
            )
        }

        // Phase 6: Reject disconnected / orphan migrations not reachable from initialSchemaVersion.
        val disconnectedEdges = migrations
            .filter { it.startVersion !in forwardReachable }
            .map { "${it.startVersion} -> ${it.endVersion}" }
        if (disconnectedEdges.isNotEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "Disconnected migration(s) unreachable from version $initialSchemaVersion: $disconnectedEdges"
            )
        }

        // Phase 7: Reject dead-end branches reachable from initialSchemaVersion that never reach currentSchemaVersion.
        val deadEndEdges = migrations
            .filter { it.startVersion in forwardReachable && it.endVersion !in backwardReachable }
            .map { "${it.startVersion} -> ${it.endVersion}" }
        if (deadEndEdges.isNotEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "Dead-end migration branch(es) that do not reach schema version $currentSchemaVersion: $deadEndEdges"
            )
        }

        // Phase 8: Verify there is strictly ONE unambiguous path from initialSchemaVersion to currentSchemaVersion.
        val discoveredPaths = findDistinctPathsUpToLimit(
            start = initialSchemaVersion,
            target = currentSchemaVersion,
            adjacency = forwardAdjacency,
            maxPaths = 2
        )
        if (discoveredPaths.size > 1) {
            val formattedPaths = discoveredPaths.joinToString(" and ") { path ->
                path.joinToString(" -> ", prefix = "[", postfix = "]")
            }
            throw DatabaseMigrationIntegrityException(
                "Ambiguous migration registry: multiple valid paths reach schema version $currentSchemaVersion " +
                    "from version $initialSchemaVersion: $formattedPaths"
            )
        }
        if (discoveredPaths.isEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "No valid migration path reaches schema version $currentSchemaVersion from version $initialSchemaVersion"
            )
        }

        // Final invariant: every registered migration must lie on the single unique chain.
        val uniquePath = discoveredPaths.first()
        val uniqueChainEdges = uniquePath.zipWithNext().toSet()
        val extraneousEdges = migrations
            .filter { (it.startVersion to it.endVersion) !in uniqueChainEdges }
            .map { "${it.startVersion} -> ${it.endVersion}" }
        if (extraneousEdges.isNotEmpty()) {
            throw DatabaseMigrationIntegrityException(
                "Extraneous migration(s) outside the unique chain ${uniquePath.joinToString(" -> ")}: $extraneousEdges"
            )
        }
    }

    private fun detectCycleOrThrow(
        allNodes: Set<Int>,
        adjacency: Map<Int, List<Int>>
    ) {
        // 0 = UNVISITED, 1 = VISITING (on current recursion stack), 2 = VISITED
        val state = mutableMapOf<Int, Int>()
        val stack = mutableListOf<Int>()

        fun dfs(node: Int) {
            state[node] = 1
            stack.add(node)
            for (next in adjacency[node].orEmpty().sorted()) {
                when (state[next] ?: 0) {
                    1 -> {
                        val cycleStartIdx = stack.indexOf(next)
                        val cyclePath = stack.subList(cycleStartIdx, stack.size) + next
                        throw DatabaseMigrationIntegrityException(
                            "Cycle detected in migration registry: ${cyclePath.joinToString(" -> ")}"
                        )
                    }
                    0 -> dfs(next)
                }
            }
            stack.removeAt(stack.lastIndex)
            state[node] = 2
        }

        for (node in allNodes.sorted()) {
            if ((state[node] ?: 0) == 0) {
                dfs(node)
            }
        }
    }

    private fun collectReachableNodes(
        start: Int,
        adjacency: Map<Int, List<Int>>
    ): Set<Int> {
        val visited = mutableSetOf(start)
        val queue = ArrayDeque<Int>()
        queue.add(start)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (next in adjacency[current].orEmpty()) {
                if (visited.add(next)) {
                    queue.add(next)
                }
            }
        }
        return visited
    }

    private fun findDistinctPathsUpToLimit(
        start: Int,
        target: Int,
        adjacency: Map<Int, List<Int>>,
        maxPaths: Int
    ): List<List<Int>> {
        val results = mutableListOf<List<Int>>()
        val currentPath = mutableListOf(start)

        fun dfs(node: Int) {
            if (results.size >= maxPaths) return
            if (node == target) {
                results.add(currentPath.toList())
                return
            }
            for (next in adjacency[node].orEmpty()) {
                if (results.size >= maxPaths) return
                currentPath.add(next)
                dfs(next)
                currentPath.removeAt(currentPath.lastIndex)
            }
        }

        dfs(start)
        return results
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
     * Inspects live SQLite metadata (`sqlite_master` + `PRAGMA foreign_key_list`) and returns all
     * foreign key constraints across all user tables that reference [targetTableName] (including
     * self-referencing foreign keys).
     */
    fun findIncomingForeignKeyReferences(
        db: SupportSQLiteDatabase,
        targetTableName: String
    ): List<IncomingForeignKeyReference> {
        requireValidSqlIdentifier(targetTableName, "targetTableName")
        val userTables = queryMasterNames(
            db = db,
            sql = """
                SELECT name FROM sqlite_master
                WHERE type = 'table'
                  AND name NOT LIKE 'sqlite_%'
                  AND name NOT IN ('android_metadata', 'room_master_table')
            """.trimIndent()
        ).sorted()

        val incoming = mutableListOf<IncomingForeignKeyReference>()
        for (childTable in userTables) {
            if (!SAFE_SQL_IDENTIFIER_REGEX.matches(childTable)) continue
            db.query("PRAGMA foreign_key_list($childTable)").use { cursor ->
                val tableIdx = cursor.getColumnIndexOrThrow("table")
                val fromIdx = cursor.getColumnIndexOrThrow("from")
                val toIdx = cursor.getColumnIndexOrThrow("to")
                val onUpdateIdx = cursor.getColumnIndexOrThrow("on_update")
                val onDeleteIdx = cursor.getColumnIndexOrThrow("on_delete")
                while (cursor.moveToNext()) {
                    val referencedTable = cursor.getString(tableIdx)
                    if (referencedTable.equals(targetTableName, ignoreCase = true)) {
                        incoming += IncomingForeignKeyReference(
                            childTable = childTable,
                            parentTable = referencedTable,
                            fromColumn = cursor.getString(fromIdx),
                            toColumn = cursor.getString(toIdx) ?: "",
                            onDeleteAction = cursor.getString(onDeleteIdx) ?: "NO ACTION",
                            onUpdateAction = cursor.getString(onUpdateIdx) ?: "NO ACTION"
                        )
                    }
                }
            }
        }
        return incoming
    }

    /**
     * Executes a data-preserving SQLite Table Rebuild inside an active migration transaction for
     * **leaf or standalone tables only** (tables with zero incoming Foreign Key references).
     *
     * Explicit Parent-Table Safety Restriction (Phase 3 Sub-phase A):
     * - Before executing ANY destructive DDL (`CREATE`, `INSERT`, `DROP`, `RENAME`), this function
     *   inspects live `PRAGMA foreign_key_list` across all tables via
     *   [findIncomingForeignKeyReferences].
     * - If ANY table (including [tableName] itself) declares a Foreign Key referencing [tableName],
     *   the rebuild is **immediately aborted** with [DatabaseMigrationIntegrityException] BEFORE
     *   any mutation occurs. Dropping a parent table inside an active transaction while
     *   `PRAGMA foreign_keys = ON` is unsafe (and toggling `PRAGMA foreign_keys = OFF` inside an
     *   active SQLite transaction is ignored by SQLite). Parent-table rebuilds in future schema
     *   versions require a dedicated, separately verified out-of-transaction migration protocol.
     *
     * Safety protocol for eligible leaf/standalone tables:
     * 1. Requires an active transaction (`db.inTransaction()`) and writable database.
     * 2. Validates SQL identifiers and ensures [tempTableName] does not collide with an existing table.
     * 3. Verifies zero incoming Foreign Key references to [tableName].
     * 4. Counts rows in [tableName] before rebuild.
     * 5. Creates [tempTableName] with [createTempTableSql], verifies creation, and copies rows via [copyDataSql].
     * 6. Verifies row count preservation when [verifyRowCountPreserved] is true (aborts BEFORE
     *    dropping [tableName] if any row would be lost).
     * 7. Drops [tableName], renames [tempTableName] to [tableName], and recreates standard indexes.
     * 8. Executes `PRAGMA foreign_key_check` via [verifyForeignKeyIntegrity] to guarantee zero FK violations.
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
        require(!db.isReadOnly) {
            "Cannot rebuild table '$tableName' on a read-only database"
        }
        if (!db.inTransaction()) {
            throw DatabaseMigrationIntegrityException(
                "rebuildTableSafely for '$tableName' must be executed inside an active transaction or executeSafeMigration"
            )
        }
        if (!hasTable(db, tableName)) {
            throw DatabaseMigrationIntegrityException(
                "Cannot rebuild missing table '$tableName'"
            )
        }
        if (hasTable(db, tempTableName)) {
            throw DatabaseMigrationIntegrityException(
                "Temporary rebuild table '$tempTableName' already exists; refusing to drop an existing table"
            )
        }

        // Pre-flight Foreign Key dependency guard: strictly forbid unsafe parent-table rebuilds.
        val incomingRefs = findIncomingForeignKeyReferences(db, tableName)
        if (incomingRefs.isNotEmpty()) {
            val details = incomingRefs.joinToString("; ") { ref ->
                "${ref.childTable}.${ref.fromColumn} -> ${ref.parentTable}.${ref.toColumn} (ON DELETE ${ref.onDeleteAction})"
            }
            throw DatabaseMigrationIntegrityException(
                "Unsafe parent-table rebuild blocked for '$tableName': referenced by ${incomingRefs.size} " +
                    "incoming Foreign Key(s) [$details]. Dropping a parent table inside an active transaction " +
                    "while foreign keys are enforced is prohibited; parent-table rebuilds require a dedicated, " +
                    "separately verified migration protocol."
            )
        }

        val originalCount = countTableRows(db, tableName)

        db.execSQL(createTempTableSql)
        if (!hasTable(db, tempTableName)) {
            throw DatabaseMigrationIntegrityException(
                "createTempTableSql did not create expected temporary table '$tempTableName' for rebuild of '$tableName'"
            )
        }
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

        verifyForeignKeyIntegrity(db)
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
