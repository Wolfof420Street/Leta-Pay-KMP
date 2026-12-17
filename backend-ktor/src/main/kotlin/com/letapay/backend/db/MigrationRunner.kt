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
                val v1Sql = loadResource("/db/migration/$V1_VERSION.sql")
                val v1Checksum = sha256(v1Sql)
                val v2Sql = loadResource("/db/migration/$V2_VERSION.sql")
                val v2Checksum = sha256(v2Sql)

                val baselinedExisting = ensureV1Applied(conn, v1Sql, v1Checksum, applied)
                ensureV2Applied(conn, v2Sql, v2Checksum, applied)

                return MigrationResult(
                    appliedVersions = applied,
                    baselinedExistingV1 = baselinedExisting,
                )
            } finally {
                releaseAdvisoryLockQuietly(conn)
            }
        }
    }

    private fun ensureV1Applied(
        conn: Connection,
        v1Sql: String,
        v1Checksum: String,
        applied: MutableList<String>,
    ): Boolean {
        return if (tableExists(conn, "schema_migrations")) {
            verifyRecordedChecksum(conn, V1_VERSION, v1Checksum)
            false
        } else {
            val publicTables = listPublicTables(conn)
            if (publicTables.isEmpty()) {
                runSerializable(conn) {
                    createHistoryTable(conn)
                    executeSqlScript(conn, v1Sql)
                    insertHistory(conn, V1_VERSION, "baseline_schema", v1Checksum)
                }
                applied += V1_VERSION
                false
            } else {
                ExistingV1SchemaValidator.validate(conn, publicTables)
                runSerializable(conn) {
                    createHistoryTable(conn)
                    insertHistory(conn, V1_VERSION, "baselined_existing_v1", v1Checksum)
                }
                applied += "$V1_VERSION(baselined)"
                true
            }
        }
    }

    private fun ensureV2Applied(
        conn: Connection,
        v2Sql: String,
        v2Checksum: String,
        applied: MutableList<String>,
    ) {
        val existingV2 = findRecordedChecksum(conn, V2_VERSION)
        if (existingV2 != null) {
            if (existingV2 != v2Checksum) {
                throw MigrationStateException(
                    "Checksum mismatch for $V2_VERSION: recorded=$existingV2 expected=$v2Checksum",
                )
            }
            return
        }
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

    fun reconcileAfterUncertainCommit(dataSource: DataSource): CommitReconciliationStatus {
        val v2Checksum = sha256(loadResource("/db/migration/$V2_VERSION.sql"))
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            acquireAdvisoryLock(conn)
            try {
                if (!tableExists(conn, "schema_migrations")) {
                    throw MigrationStateException(
                        "schema_migrations table missing during uncertain commit reconciliation.",
                    )
                }
                val recorded = findRecordedChecksum(conn, V2_VERSION)
                val mixedCaseCount = countMixedCaseRows(conn)
                conn.rollback()

                return evaluateReconciliationStatus(recorded, v2Checksum, mixedCaseCount)
            } finally {
                releaseAdvisoryLockQuietly(conn)
            }
        }
    }

    private fun evaluateReconciliationStatus(
        recorded: String?,
        v2Checksum: String,
        mixedCaseCount: Long,
    ): CommitReconciliationStatus = when {
        recorded != null && recorded == v2Checksum && mixedCaseCount == 0L ->
            CommitReconciliationStatus.COMMITTED
        recorded == null && mixedCaseCount > 0L ->
            CommitReconciliationStatus.UNCOMMITTED
        recorded != null && recorded != v2Checksum ->
            throw MigrationStateException("Checksum mismatch for $V2_VERSION during reconciliation.")
        recorded == null ->
            throw MigrationStateException(
                "Anomalous state: V2 not recorded in schema_migrations, yet 0 mixed-case rows remain.",
            )
        else ->
            throw MigrationStateException(
                "Anomalous state: V2 recorded in schema_migrations, " +
                    "yet $mixedCaseCount mixed-case rows remain.",
            )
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
                    collisions += "key=${rs.getString(1)},wallet=${rs.getString(2)}," +
                        "endpoint=${rs.getString(3)},rows=${rs.getInt(4)}"
                }
            }
        }
        if (collisions.isNotEmpty()) {
            val summary = collisions.joinToString("; ")
            throw MigrationConflictException(
                "Aborted V2 migration due to ${collisions.size} idempotency collision/inconsistent group(s): $summary",
            )
        }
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
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = 'public' AND table_type = 'BASE TABLE'",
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
            throw MigrationStateException(
                "Checksum mismatch for $version: recorded=$recorded expected=$expectedChecksum",
            )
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
}
