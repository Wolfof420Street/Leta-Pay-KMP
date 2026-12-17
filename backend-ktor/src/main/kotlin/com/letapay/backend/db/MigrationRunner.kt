/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.db

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

class MigrationConflictException(message: String) : IllegalStateException(message)

class MigrationStateException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

enum class CommitReconciliationStatus {
    COMMITTED,
    UNCOMMITTED,
}

data class MigrationResult(
    val appliedVersions: List<String>,
    val baselinedExistingV1: Boolean,
)

object MigrationRunner {
    const val ADVISORY_LOCK_KEY = 7281940311202603L
    const val V1_VERSION = "V1__baseline_schema"
    const val V2_VERSION = "V2__canonicalize_wallet_addresses"

    fun migrate(dataSource: DataSource): MigrationResult {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            acquireAdvisoryLock(conn)
            try {
                val applied = mutableListOf<String>()
                var baselinedExisting = false

                val v1Sql = loadResource("/db/migration/$V1_VERSION.sql")
                val v1Checksum = sha256(v1Sql)
                val v2Sql = loadResource("/db/migration/$V2_VERSION.sql")
                val v2Checksum = sha256(v2Sql)

                val hasHistoryTable = tableExists(conn, "schema_migrations")
                if (!hasHistoryTable) {
                    val publicTables = listPublicTables(conn)
                    if (publicTables.isEmpty()) {
                        runSerializable(conn) {
                            createHistoryTable(conn)
                            executeSqlScript(conn, v1Sql)
                            insertHistory(conn, V1_VERSION, "baseline_schema", v1Checksum)
                        }
                        applied += V1_VERSION
                    } else {
                        validateExistingV1Schema(conn, publicTables)
                        runSerializable(conn) {
                            createHistoryTable(conn)
                            insertHistory(conn, V1_VERSION, "baselined_existing_v1", v1Checksum)
                        }
                        baselinedExisting = true
                        applied += "$V1_VERSION(baselined)"
                    }
                } else {
                    verifyRecordedChecksum(conn, V1_VERSION, v1Checksum)
                }

                val existingV2 = findRecordedChecksum(conn, V2_VERSION)
                if (existingV2 != null) {
                    if (existingV2 != v2Checksum) {
                        throw MigrationStateException(
                            "Checksum mismatch for $V2_VERSION: recorded=$existingV2 expected=$v2Checksum",
                        )
                    }
                } else {
                    runSerializable(conn) {
                        assertNoIdempotencyAnomalies(conn)
                        executeSqlScript(conn, v2Sql)
                        insertHistory(conn, V2_VERSION, "canonicalize_wallet_addresses", v2Checksum)
                    }
                    val remainingMixedCase = countMixedCaseRows(conn)
                    if (remainingMixedCase != 0L) {
                        throw MigrationStateException(
                            "Post-migration verification failed: $remainingMixedCase mixed-case rows remain.",
                        )
                    }
                    applied += V2_VERSION
                }

                return MigrationResult(
                    appliedVersions = applied,
                    baselinedExistingV1 = baselinedExisting,
                )
            } finally {
                releaseAdvisoryLockQuietly(conn)
            }
        }
    }

    fun reconcileAfterUncertainCommit(dataSource: DataSource): CommitReconciliationStatus {
        val v2Checksum = sha256(loadResource("/db/migration/$V2_VERSION.sql"))
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            acquireAdvisoryLock(conn)
            try {
                if (!tableExists(conn, "schema_migrations")) {
                    throw MigrationStateException("schema_migrations table missing during uncertain commit reconciliation.")
                }
                val recorded = findRecordedChecksum(conn, V2_VERSION)
                val mixedCaseCount = countMixedCaseRows(conn)
                conn.rollback()

                return when {
                    recorded != null && recorded == v2Checksum && mixedCaseCount == 0L ->
                        CommitReconciliationStatus.COMMITTED
                    recorded != null && recorded != v2Checksum ->
                        throw MigrationStateException("Checksum mismatch for $V2_VERSION during reconciliation.")
                    recorded == null && mixedCaseCount > 0L ->
                        CommitReconciliationStatus.UNCOMMITTED
                    recorded == null && mixedCaseCount == 0L ->
                        throw MigrationStateException(
                            "Anomalous state: V2 not recorded in schema_migrations, yet 0 mixed-case rows remain.",
                        )
                    else ->
                        throw MigrationStateException(
                            "Anomalous state: V2 recorded in schema_migrations, yet $mixedCaseCount mixed-case rows remain.",
                        )
                }
            } finally {
                releaseAdvisoryLockQuietly(conn)
            }
        }
    }

    fun countMixedCaseRows(conn: Connection): Long {
        val sql = """
            SELECT SUM(cnt) FROM (
                SELECT COUNT(*) AS cnt FROM sessions WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM nonces WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM idempotency_keys WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM transactions WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM transactions WHERE to_address <> LOWER(to_address)
                UNION ALL SELECT COUNT(*) FROM swap_quotes WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM staking_positions WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM device_tokens WHERE wallet_address <> LOWER(wallet_address)
                UNION ALL SELECT COUNT(*) FROM pending_notifications WHERE wallet_address <> LOWER(wallet_address)
            ) t
        """.trimIndent()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                val count = if (rs.next()) rs.getLong(1) else 0L
                conn.rollback()
                return count
            }
        }
    }

    private fun assertNoIdempotencyAnomalies(conn: Connection) {
        val sql = """
            SELECT
                LEFT(ENCODE(SHA256(CONVERT_TO(key, 'UTF8')), 'hex'), 12) AS key_digest,
                LEFT(ENCODE(SHA256(CONVERT_TO(LOWER(wallet_address), 'UTF8')), 'hex'), 12) AS wallet_digest,
                endpoint,
                COUNT(*) AS total_rows
            FROM idempotency_keys
            GROUP BY key, LOWER(wallet_address), endpoint
            HAVING COUNT(*) > 1
                OR COUNT(*) FILTER (WHERE response_snapshot IS NULL AND response_status IS NOT NULL) > 0
                OR COUNT(*) FILTER (WHERE response_snapshot IS NOT NULL AND response_status IS NULL) > 0
        """.trimIndent()
        val collisions = mutableListOf<String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    collisions += "key=${rs.getString(1)},wallet=${rs.getString(2)},endpoint=${rs.getString(3)},rows=${rs.getInt(4)}"
                }
            }
        }
        if (collisions.isNotEmpty()) {
            throw MigrationConflictException(
                "Aborted V2 migration due to ${collisions.size} idempotency collision/inconsistent group(s): ${collisions.joinToString("; ")}",
            )
        }
    }

    private fun validateExistingV1Schema(conn: Connection, actualTables: Set<String>) {
        try {
            val missingTables = EXPECTED_V1_COLUMNS.keys - actualTables
            if (missingTables.isNotEmpty()) {
                throw MigrationStateException(
                    "Cannot baseline existing DB: missing expected V1 tables: ${missingTables.sorted()}",
                )
            }
            val extraTables = actualTables - EXPECTED_V1_COLUMNS.keys
            if (extraTables.isNotEmpty()) {
                throw MigrationStateException(
                    "Cannot baseline existing DB: unexpected tables in public schema: ${extraTables.sorted()}",
                )
            }

            EXPECTED_V1_COLUMNS.forEach { (table, expectedCols) ->
                val actualCols = loadTableColumns(conn, table)
                val extraCols = actualCols.keys - expectedCols.keys
                if (extraCols.isNotEmpty()) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: unexpected column(s) on $table: ${extraCols.sorted()}",
                    )
                }
                val missingCols = expectedCols.keys - actualCols.keys
                if (missingCols.isNotEmpty()) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: missing column(s) on $table: ${missingCols.sorted()}",
                    )
                }
                val actualColumnOrder = actualCols.entries.sortedBy { it.value.position }.map { it.key }
                val expectedColumnOrder = expectedCols.keys.toList()
                if (actualColumnOrder != expectedColumnOrder) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: $table column order=$actualColumnOrder, expected=$expectedColumnOrder",
                    )
                }
                expectedCols.forEach { (colName, spec) ->
                    val actual = actualCols[colName]
                        ?: throw MigrationStateException("Cannot baseline existing DB: missing column $table.$colName")
                    if (actual.nullable != spec.nullable) {
                        throw MigrationStateException(
                            "Cannot baseline existing DB: $table.$colName nullability=${actual.nullable}, expected=${spec.nullable}",
                        )
                    }
                    if (actual.udtName !in spec.allowedUdtNames) {
                        throw MigrationStateException(
                            "Cannot baseline existing DB: $table.$colName type=${actual.udtName}, expected=${spec.allowedUdtNames}",
                        )
                    }
                    if (spec.maxLength != null && actual.maxLength != spec.maxLength) {
                        throw MigrationStateException(
                            "Cannot baseline existing DB: $table.$colName length=${actual.maxLength}, expected=${spec.maxLength}",
                        )
                    }
                    if (actual.defaultExpression != spec.expectedDefault) {
                        throw MigrationStateException(
                            "Cannot baseline existing DB: $table.$colName default=${actual.defaultExpression ?: "<none>"}, " +
                                "expected=${spec.expectedDefault ?: "<none>"}",
                        )
                    }
                }

                val actualPk = loadPrimaryKeyColumns(conn, table)
                val expectedPk = EXPECTED_V1_PKS.getValue(table)
                if (actualPk != expectedPk) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: $table PK=$actualPk, expected=$expectedPk",
                    )
                }

                val actualFks = loadForeignKeys(conn, table)
                if (actualFks.isNotEmpty()) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: unexpected foreign key(s) on $table: $actualFks",
                    )
                }

                val actualIndexes = loadTableIndexes(conn, table)
                val expectedIndexes = EXPECTED_V1_INDEXES[table].orEmpty()
                if (actualIndexes.size != expectedIndexes.size) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: $table index set mismatch: " +
                            "actual=${actualIndexes.sortedBy { it.name }.map { it.name }} " +
                            "expected=${expectedIndexes.sortedBy { it.name }.map { it.name }}",
                    )
                }
                expectedIndexes.forEach { req ->
                    val actual = actualIndexes.firstOrNull { it.name == req.name }
                        ?: throw MigrationStateException(
                            "Cannot baseline existing DB: $table missing required index '${req.name}'",
                        )
                    if (
                        actual.isUnique != req.isUnique ||
                        !actual.isValid ||
                        !actual.isReady ||
                        actual.accessMethod != req.accessMethod ||
                        actual.columns != req.columns ||
                        actual.includedColumns != req.includedColumns ||
                        actual.predicate != req.predicate ||
                        actual.expression != req.expression
                        ||
                        normalizeIndexDefinition(actual.definition) !=
                        normalizeIndexDefinition(buildExpectedIndexDefinition(table, req))
                    ) {
                        throw MigrationStateException(
                            "Cannot baseline existing DB: $table index '${req.name}' definition mismatch: " +
                                "actual=${actual.describe()}",
                        )
                    }
                }

                val actualChecks = loadCheckConstraints(conn, table)
                if (actualChecks.isNotEmpty()) {
                    throw MigrationStateException(
                        "Cannot baseline existing DB: unexpected check constraint(s) on $table: " +
                            actualChecks.joinToString { "${it.name}=${it.definition}" },
                    )
                }
            }
        } finally {
            runCatching { conn.rollback() }
        }
    }

    private fun loadTableColumns(conn: Connection, tableName: String): Map<String, ActualColumn> {
        val sql = """
            SELECT
                c.column_name,
                c.ordinal_position,
                c.is_nullable,
                c.udt_name,
                c.character_maximum_length,
                pg_get_expr(ad.adbin, ad.adrelid) AS column_default
            FROM information_schema.columns c
            JOIN pg_attribute a
              ON a.attrelid = (quote_ident(c.table_schema) || '.' || quote_ident(c.table_name))::regclass
             AND a.attname = c.column_name
            LEFT JOIN pg_attrdef ad
              ON ad.adrelid = a.attrelid
             AND ad.adnum = a.attnum
            WHERE c.table_schema = 'public' AND c.table_name = ?
            ORDER BY c.ordinal_position
        """.trimIndent()
        val result = linkedMapOf<String, ActualColumn>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val maxLen = rs.getObject(5)?.let { (it as Number).toInt() }
                    result[rs.getString(1)] = ActualColumn(
                        position = rs.getInt(2),
                        nullable = rs.getString(3) == "YES",
                        udtName = rs.getString(4),
                        maxLength = maxLen,
                        defaultExpression = rs.getString(6),
                    )
                }
            }
        }
        return result
    }

    private fun loadForeignKeys(conn: Connection, tableName: String): List<String> {
        val sql = """
            SELECT constraint_name
            FROM information_schema.table_constraints
            WHERE table_schema = 'public'
              AND table_name = ?
              AND constraint_type = 'FOREIGN KEY'
        """.trimIndent()
        val fks = mutableListOf<String>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    fks += rs.getString(1)
                }
            }
        }
        return fks
    }

    private fun loadTableIndexes(conn: Connection, tableName: String): List<IndexSpec> {
        val sql = """
            SELECT
                ic.relname AS index_name,
                ix.indisunique,
                ix.indisvalid,
                ix.indisready,
                am.amname,
                COALESCE(pg_get_expr(ix.indpred, ix.indrelid), ''),
                COALESCE(pg_get_expr(ix.indexprs, ix.indrelid), ''),
                ARRAY(
                    SELECT CASE WHEN k.attnum > 0 THEN a.attname::text ELSE '' END
                    FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord)
                    LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                    WHERE k.ord <= ix.indnkeyatts
                    ORDER BY k.ord
                ) AS key_columns,
                ARRAY(
                    SELECT a.attname::text
                    FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord)
                    JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                    WHERE k.ord > ix.indnkeyatts
                    ORDER BY k.ord
                ) AS included_columns,
                pg_get_indexdef(ix.indexrelid, 0, true) AS index_definition
            FROM pg_index ix
            JOIN pg_class ic ON ic.oid = ix.indexrelid
            JOIN pg_class t ON t.oid = ix.indrelid
            JOIN pg_namespace n ON n.oid = t.relnamespace
            JOIN pg_am am ON am.oid = ic.relam
            WHERE n.nspname = 'public'
              AND t.relname = ?
              AND t.relkind = 'r'
              AND NOT ix.indisprimary
        """.trimIndent()
        val indexes = mutableListOf<IndexSpec>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val keyArray = rs.getArray(8)
                    val includedArray = rs.getArray(9)
                    val keyCols = (keyArray.array as Array<*>).map { it.toString() }.filter { it.isNotEmpty() }
                    val includedCols = (includedArray.array as Array<*>).map { it.toString() }
                    indexes += IndexSpec(
                        name = rs.getString(1),
                        isUnique = rs.getBoolean(2),
                        isValid = rs.getBoolean(3),
                        isReady = rs.getBoolean(4),
                        accessMethod = rs.getString(5),
                        predicate = rs.getString(6).takeIf { it.isNotBlank() },
                        expression = rs.getString(7).takeIf { it.isNotBlank() },
                        columns = keyCols,
                        includedColumns = includedCols,
                        definition = rs.getString(10),
                    )
                }
            }
        }
        return indexes
    }

    private fun buildExpectedIndexDefinition(tableName: String, spec: IndexSpec): String {
        val unique = if (spec.isUnique) "UNIQUE " else ""
        return "CREATE ${unique}INDEX ${spec.name} ON $tableName USING ${spec.accessMethod} (${spec.columns.joinToString(", ")})"
    }

    private fun normalizeIndexDefinition(raw: String?): String =
        raw.orEmpty()
            .trim()
            .lowercase()
            .replace(" on public.", " on ")
            .replace(Regex("\\s+"), " ")

    private data class CheckConstraint(val name: String, val definition: String, val isValid: Boolean)

    private fun loadCheckConstraints(conn: Connection, tableName: String): List<CheckConstraint> {
        val sql = """
            SELECT c.conname, pg_get_constraintdef(c.oid, true), c.convalidated
            FROM pg_constraint c
            JOIN pg_class t ON t.oid = c.conrelid
            JOIN pg_namespace n ON n.oid = t.relnamespace
            WHERE n.nspname = 'public'
              AND t.relname = ?
              AND c.contype = 'c'
        """.trimIndent()
        val checks = mutableListOf<CheckConstraint>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    checks += CheckConstraint(
                        name = rs.getString(1),
                        definition = rs.getString(2).orEmpty(),
                        isValid = rs.getBoolean(3),
                    )
                }
            }
        }
        return checks
    }

    private fun loadPrimaryKeyColumns(conn: Connection, tableName: String): List<String> {
        val sql = """
            SELECT kcu.column_name
            FROM information_schema.table_constraints tc
            JOIN information_schema.key_column_usage kcu
              ON tc.constraint_name = kcu.constraint_name
             AND tc.table_schema = kcu.table_schema
            WHERE tc.table_schema = 'public'
              AND tc.table_name = ?
              AND tc.constraint_type = 'PRIMARY KEY'
            ORDER BY kcu.ordinal_position
        """.trimIndent()
        val cols = mutableListOf<String>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    cols += rs.getString(1)
                }
            }
        }
        return cols
    }

    private fun acquireAdvisoryLock(conn: Connection) {
        conn.prepareStatement("SELECT pg_try_advisory_lock(?)").use { ps ->
            ps.setLong(1, ADVISORY_LOCK_KEY)
            ps.executeQuery().use { rs ->
                if (!rs.next() || !rs.getBoolean(1)) {
                    throw MigrationStateException("Another migration runner holds advisory lock $ADVISORY_LOCK_KEY.")
                }
            }
        }
        conn.commit()
    }

    private fun releaseAdvisoryLockQuietly(conn: Connection) {
        try {
            if (!conn.isClosed) {
                conn.prepareStatement("SELECT pg_advisory_unlock(?)").use { ps ->
                    ps.setLong(1, ADVISORY_LOCK_KEY)
                    ps.execute()
                }
                conn.commit()
            }
        } catch (_: SQLException) {
            // PostgreSQL releases session-scoped advisory locks automatically on disconnect.
        }
    }

    private fun runSerializable(conn: Connection, block: () -> Unit) {
        val previousIsolation = conn.transactionIsolation
        conn.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
        try {
            block()
            conn.commit()
        } catch (t: Throwable) {
            try {
                conn.rollback()
            } catch (_: SQLException) {
            }
            throw t
        } finally {
            try {
                conn.transactionIsolation = previousIsolation
            } catch (_: SQLException) {
            }
        }
    }

    private fun createHistoryTable(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE schema_migrations (
                    version TEXT PRIMARY KEY,
                    description TEXT NOT NULL,
                    checksum TEXT NOT NULL,
                    applied_at BIGINT NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    private fun tableExists(conn: Connection, tableName: String): Boolean {
        conn.prepareStatement(
            "SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = ?",
        ).use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs ->
                val exists = rs.next()
                conn.rollback()
                return exists
            }
        }
    }

    private fun listPublicTables(conn: Connection): Set<String> {
        val tables = mutableSetOf<String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE'",
            ).use { rs ->
                while (rs.next()) {
                    tables += rs.getString(1)
                }
            }
        }
        conn.rollback()
        return tables
    }

    private fun findRecordedChecksum(conn: Connection, version: String): String? {
        conn.prepareStatement("SELECT checksum FROM schema_migrations WHERE version = ?").use { ps ->
            ps.setString(1, version)
            ps.executeQuery().use { rs ->
                val checksum = if (rs.next()) rs.getString(1) else null
                conn.rollback()
                return checksum
            }
        }
    }

    private fun verifyRecordedChecksum(conn: Connection, version: String, expectedChecksum: String) {
        val recorded = findRecordedChecksum(conn, version)
            ?: throw MigrationStateException("schema_migrations exists but $version is missing.")
        if (recorded != expectedChecksum) {
            throw MigrationStateException("Checksum mismatch for $version: recorded=$recorded expected=$expectedChecksum")
        }
    }

    private fun insertHistory(conn: Connection, version: String, description: String, checksum: String) {
        conn.prepareStatement(
            "INSERT INTO schema_migrations(version, description, checksum, applied_at) VALUES (?, ?, ?, ?)",
        ).use { ps ->
            ps.setString(1, version)
            ps.setString(2, description)
            ps.setString(3, checksum)
            ps.setLong(4, System.currentTimeMillis())
            ps.executeUpdate()
        }
    }

    /**
     * Executes a PostgreSQL migration script using PostgreSQL's native simple-query protocol
     * rather than naive semicolon splitting, preserving server-side parsing of comments,
     * string literals, and dollar-quoted blocks within the active transaction.
     */
    private fun executeSqlScript(conn: Connection, script: String) {
        if (script.isBlank()) return
        conn.createStatement().use { stmt ->
            stmt.execute(script)
        }
    }

    private fun loadResource(path: String): String =
        MigrationRunner::class.java.getResourceAsStream(path)
            ?.bufferedReader(StandardCharsets.UTF_8)
            ?.use { it.readText() }
            ?: throw MigrationStateException("Missing migration resource: $path")

    internal fun sha256(content: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private data class ColumnSpec(
        val allowedUdtNames: Set<String>,
        val maxLength: Int? = null,
        val nullable: Boolean = false,
        val expectedDefault: String? = null,
    )

    private data class ActualColumn(
        val position: Int,
        val nullable: Boolean,
        val udtName: String,
        val maxLength: Int?,
        val defaultExpression: String?,
    )

    private data class IndexSpec(
        val name: String,
        val columns: List<String>,
        val isUnique: Boolean,
        val isValid: Boolean = true,
        val isReady: Boolean = true,
        val accessMethod: String = "btree",
        val includedColumns: List<String> = emptyList(),
        val predicate: String? = null,
        val expression: String? = null,
        val definition: String? = null,
    ) {
        fun describe(): String =
            "name=$name,unique=$isUnique,valid=$isValid,ready=$isReady,method=$accessMethod," +
                "columns=$columns,included=$includedColumns,predicate=${predicate ?: "<none>"},expression=${expression ?: "<none>"}"
    }

    private val EXPECTED_V1_INDEXES: Map<String, List<IndexSpec>> = mapOf(
        "sessions" to listOf(
            IndexSpec(name = "sessions_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "sessions_refresh_token_selector", columns = listOf("refresh_token_selector"), isUnique = true),
            IndexSpec(name = "sessions_family_id", columns = listOf("family_id"), isUnique = false),
        ),
        "nonces" to listOf(
            IndexSpec(name = "nonces_nonce_unique", columns = listOf("nonce"), isUnique = true),
            IndexSpec(name = "nonces_expires_at", columns = listOf("expires_at"), isUnique = false),
        ),
        "transactions" to listOf(
            IndexSpec(name = "transactions_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "transactions_created_at", columns = listOf("created_at"), isUnique = false),
        ),
        "swap_quotes" to listOf(
            IndexSpec(name = "swap_quotes_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "swap_quotes_expires_at", columns = listOf("expires_at"), isUnique = false),
        ),
        "staking_positions" to listOf(
            IndexSpec(name = "staking_positions_opportunity_id", columns = listOf("opportunity_id"), isUnique = false),
            IndexSpec(name = "staking_positions_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "staking_positions_created_at", columns = listOf("created_at"), isUnique = false),
        ),
        "device_tokens" to listOf(
            IndexSpec(name = "device_tokens_wallet_address", columns = listOf("wallet_address"), isUnique = false),
        ),
        "pending_notifications" to listOf(
            IndexSpec(name = "pending_notifications_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "pending_notifications_tx_hash", columns = listOf("tx_hash"), isUnique = false),
        ),
    )

    private val VARCHAR_36 = ColumnSpec(setOf("varchar"), 36, false)
    private val VARCHAR_42 = ColumnSpec(setOf("varchar"), 42, false)
    private val TEXT_NN = ColumnSpec(setOf("text"), null, false)
    private val TEXT_NULL = ColumnSpec(setOf("text"), null, true)
    private val INT8_NN = ColumnSpec(setOf("int8"), null, false)
    private val INT8_NULL = ColumnSpec(setOf("int8"), null, true)
    private val INT4_NN = ColumnSpec(setOf("int4"), null, false)
    private val INT4_NULL = ColumnSpec(setOf("int4"), null, true)
    private val BOOL_NN = ColumnSpec(setOf("bool"), null, false)

    private val EXPECTED_V1_PKS: Map<String, List<String>> = mapOf(
        "sessions" to listOf("id"),
        "nonces" to listOf("nonce"),
        "idempotency_keys" to listOf("key", "wallet_address", "endpoint"),
        "transactions" to listOf("tx_hash"),
        "swap_quotes" to listOf("quote_id"),
        "staking_positions" to listOf("position_id"),
        "device_tokens" to listOf("id"),
        "pending_notifications" to listOf("id"),
    )

    private val EXPECTED_V1_COLUMNS: Map<String, Map<String, ColumnSpec>> = mapOf(
        "sessions" to mapOf(
            "id" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "refresh_token_selector" to VARCHAR_36,
            "refresh_token_hash" to TEXT_NN,
            "family_id" to VARCHAR_36,
            "device_fingerprint" to TEXT_NULL,
            "expires_at" to INT8_NN,
            "revoked_at" to INT8_NULL,
        ),
        "nonces" to mapOf(
            "nonce" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "expires_at" to INT8_NN,
            "used_at" to INT8_NULL,
        ),
        "idempotency_keys" to mapOf(
            "key" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "endpoint" to ColumnSpec(setOf("varchar"), 200, false),
            "request_hash" to ColumnSpec(setOf("varchar"), 64, true),
            "response_snapshot" to TEXT_NULL,
            "response_status" to INT4_NULL,
            "created_at" to INT8_NN,
            "expires_at" to INT8_NN,
        ),
        "transactions" to mapOf(
            "tx_hash" to ColumnSpec(setOf("varchar"), 66, false),
            "wallet_address" to VARCHAR_42,
            "to_address" to VARCHAR_42,
            "status" to ColumnSpec(setOf("varchar"), 40, false),
            "signed_tx" to TEXT_NN,
            "notification_type" to ColumnSpec(
                setOf("varchar"),
                30,
                false,
                expectedDefault = "'TX_CONFIRMED'::character varying",
            ),
            "asset" to ColumnSpec(setOf("varchar"), 20, false, expectedDefault = "'ETH'::character varying"),
            "amount" to ColumnSpec(setOf("varchar"), 80, false, expectedDefault = "'0'::character varying"),
            "chain_id" to ColumnSpec(setOf("int8"), null, false, expectedDefault = "1"),
            "created_at" to INT8_NN,
        ),
        "swap_quotes" to mapOf(
            "quote_id" to ColumnSpec(setOf("varchar"), 64, false),
            "wallet_address" to VARCHAR_42,
            "from_asset" to ColumnSpec(setOf("varchar"), 20, false),
            "to_asset" to ColumnSpec(setOf("varchar"), 20, false),
            "from_amount" to ColumnSpec(setOf("varchar"), 80, false),
            "to_amount" to ColumnSpec(setOf("varchar"), 80, false),
            "rate" to ColumnSpec(setOf("varchar"), 80, false),
            "price_impact_bps" to INT4_NN,
            "estimated_fee_usd" to ColumnSpec(setOf("varchar"), 40, false),
            "expires_at" to INT8_NN,
            "calldata" to TEXT_NN,
            "chain_id" to INT8_NN,
        ),
        "staking_positions" to mapOf(
            "position_id" to ColumnSpec(setOf("varchar"), 64, false),
            "opportunity_id" to ColumnSpec(setOf("varchar"), 64, false),
            "wallet_address" to VARCHAR_42,
            "staked_amount" to ColumnSpec(setOf("varchar"), 80, false),
            "current_value" to ColumnSpec(setOf("varchar"), 80, false),
            "current_value_usd" to ColumnSpec(setOf("varchar"), 80, false),
            "accrued_rewards" to ColumnSpec(setOf("varchar"), 80, false),
            "status" to ColumnSpec(setOf("varchar"), 40, false),
            "chain_id" to INT8_NN,
            "created_at" to INT8_NN,
        ),
        "device_tokens" to mapOf(
            "id" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "fcm_token" to TEXT_NN,
            "platform" to ColumnSpec(setOf("varchar"), 10, false),
            "updated_at" to INT8_NN,
            "active" to ColumnSpec(setOf("bool"), null, false, expectedDefault = "true"),
        ),
        "pending_notifications" to mapOf(
            "id" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "tx_hash" to ColumnSpec(setOf("varchar"), 66, false),
            "chain" to INT8_NN,
            "asset" to ColumnSpec(setOf("varchar"), 20, false),
            "amount" to ColumnSpec(setOf("varchar"), 80, false),
            "notification_type" to ColumnSpec(setOf("varchar"), 30, false),
            "status" to ColumnSpec(
                setOf("varchar"),
                20,
                false,
                expectedDefault = "'WATCHING'::character varying",
            ),
            "watch_until" to INT8_NN,
            "created_at" to INT8_NN,
        ),
    )
}
