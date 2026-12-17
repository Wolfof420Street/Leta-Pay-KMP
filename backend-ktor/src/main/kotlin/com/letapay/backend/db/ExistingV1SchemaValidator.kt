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

import java.sql.Connection
import java.sql.ResultSet

/** Validates that an existing schema exactly matches the V1 migration before baselining it. */
private data class SchemaTableName(val value: String) {
    override fun toString(): String = value
}

internal object ExistingV1SchemaValidator {
    fun validate(conn: Connection, actualTables: Set<String>) {
        try {
            validateTableSet(actualTables)
            EXPECTED_V1_COLUMNS.forEach { (table, expectedColumns) ->
                validateTable(conn, table, expectedColumns)
            }
        } finally {
            runCatching { conn.rollback() }
        }
    }

    private fun validateTableSet(actualTables: Set<String>) {
        val actualTableNames = actualTables.map(::SchemaTableName).toSet()
        val missingTables = EXPECTED_V1_COLUMNS.keys - actualTableNames
        if (missingTables.isNotEmpty()) {
            fail("Cannot baseline existing DB: missing expected V1 tables: ${missingTables.map { it.value }.sorted()}")
        }
        val extraTables = actualTableNames - EXPECTED_V1_COLUMNS.keys
        if (extraTables.isNotEmpty()) {
            val unexpected = extraTables.map { it.value }.sorted()
            fail("Cannot baseline existing DB: unexpected tables in public schema: $unexpected")
        }
    }

    private fun validateTable(conn: Connection, table: SchemaTableName, expectedColumns: Map<String, ColumnSpec>) {
        val actualColumns = loadTableColumns(conn, table)
        validateColumnSet(table, actualColumns, expectedColumns)
        validateColumnDefinitions(table, actualColumns, expectedColumns)
        validatePrimaryKey(conn, table)
        validateNoForeignKeys(conn, table)
        validateIndexes(conn, table)
        validateNoChecks(conn, table)
    }

    private fun validateColumnSet(
        table: SchemaTableName,
        actualColumns: Map<String, ActualColumn>,
        expectedColumns: Map<String, ColumnSpec>,
    ) {
        val extra = actualColumns.keys - expectedColumns.keys
        if (extra.isNotEmpty()) fail("Cannot baseline existing DB: unexpected column(s) on $table: ${extra.sorted()}")
        val missing = expectedColumns.keys - actualColumns.keys
        if (missing.isNotEmpty()) fail("Cannot baseline existing DB: missing column(s) on $table: ${missing.sorted()}")
        val actualOrder = actualColumns.entries.sortedBy { it.value.position }.map { it.key }
        if (actualOrder != expectedColumns.keys.toList()) {
            fail("Cannot baseline existing DB: $table column order=$actualOrder, expected=${expectedColumns.keys}")
        }
    }

    private fun validateColumnDefinitions(
        table: SchemaTableName,
        actualColumns: Map<String, ActualColumn>,
        expectedColumns: Map<String, ColumnSpec>,
    ) {
        expectedColumns.forEach { (column, spec) ->
            val actual = actualColumns.getValue(column)
            if (actual.nullable != spec.nullable) {
                fail(
                    "Cannot baseline existing DB: $table.$column " +
                        "nullability=${actual.nullable}, expected=${spec.nullable}",
                )
            }
            if (actual.udtName !in spec.allowedUdtNames) {
                fail(
                    "Cannot baseline existing DB: $table.$column " +
                        "type=${actual.udtName}, expected=${spec.allowedUdtNames}",
                )
            }
            if (spec.maxLength != null && actual.maxLength != spec.maxLength) {
                fail(
                    "Cannot baseline existing DB: $table.$column " +
                        "length=${actual.maxLength}, expected=${spec.maxLength}",
                )
            }
            if (actual.defaultExpression != spec.expectedDefault) {
                fail(
                    "Cannot baseline existing DB: $table.$column default=${actual.defaultExpression ?: "<none>"}, " +
                        "expected=${spec.expectedDefault ?: "<none>"}",
                )
            }
        }
    }

    private fun validatePrimaryKey(conn: Connection, table: SchemaTableName) {
        val actual = loadPrimaryKeyColumns(conn, table)
        val expected = EXPECTED_V1_PKS.getValue(table)
        if (actual != expected) fail("Cannot baseline existing DB: $table PK=$actual, expected=$expected")
    }

    private fun validateNoForeignKeys(conn: Connection, table: SchemaTableName) {
        val foreignKeys = loadForeignKeys(conn, table)
        if (foreignKeys.isNotEmpty()) {
            fail("Cannot baseline existing DB: unexpected foreign key(s) on $table: $foreignKeys")
        }
    }

    private fun validateIndexes(conn: Connection, table: SchemaTableName) {
        val actual = loadTableIndexes(conn, table)
        val expected = EXPECTED_V1_INDEXES[table].orEmpty()
        if (actual.size != expected.size) {
            fail(
                "Cannot baseline existing DB: $table index set mismatch: " +
                    "actual=${actual.sortedBy { it.name }.map { it.name }} " +
                    "expected=${expected.sortedBy { it.name }.map { it.name }}",
            )
        }
        expected.forEach { required ->
            val index = actual.firstOrNull { it.name == required.name }
                ?: fail("Cannot baseline existing DB: $table missing required index '${required.name}'")
            if (!matchesExpectedIndex(table, index, required)) {
                fail(
                    "Cannot baseline existing DB: $table index '${required.name}' " +
                        "definition mismatch: ${index.describe()}",
                )
            }
        }
    }

    private fun matchesExpectedIndex(table: SchemaTableName, actual: IndexSpec, expected: IndexSpec): Boolean =
        actual.isUnique == expected.isUnique &&
            actual.isValid &&
            actual.isReady &&
            actual.accessMethod == expected.accessMethod &&
            actual.columns == expected.columns &&
            actual.includedColumns == expected.includedColumns &&
            actual.predicate == expected.predicate &&
            actual.expression == expected.expression &&
            normalizeIndexDefinition(actual.definition) ==
            normalizeIndexDefinition(buildExpectedIndexDefinition(table, expected))

    private fun validateNoChecks(conn: Connection, table: SchemaTableName) {
        val checks = loadCheckConstraints(conn, table)
        if (checks.isNotEmpty()) {
            fail(
                "Cannot baseline existing DB: unexpected check constraint(s) on $table: " +
                    checks.joinToString { "${it.name}=${it.definition}" },
            )
        }
    }

    private fun fail(message: String): Nothing = throw MigrationStateException(message)

    private fun loadTableColumns(conn: Connection, tableName: SchemaTableName): Map<String, ActualColumn> {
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
            ps.setString(1, tableName.value)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val (name, column) = readColumnRow(rs)
                    result[name] = column
                }
            }
        }
        return result
    }

    private fun readColumnRow(rs: ResultSet): Pair<String, ActualColumn> {
        val maxLen = rs.getObject(5)?.let { (it as Number).toInt() }
        return rs.getString(1) to ActualColumn(
            position = rs.getInt(2),
            nullable = rs.getString(3) == "YES",
            udtName = rs.getString(4),
            maxLength = maxLen,
            defaultExpression = rs.getString(6),
        )
    }

    private fun loadForeignKeys(conn: Connection, tableName: SchemaTableName): List<String> {
        val sql = """
            SELECT constraint_name
            FROM information_schema.table_constraints
            WHERE table_schema = 'public'
              AND table_name = ?
              AND constraint_type = 'FOREIGN KEY'
        """.trimIndent()
        val fks = mutableListOf<String>()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tableName.value)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    fks += rs.getString(1)
                }
            }
        }
        return fks
    }

    private fun loadTableIndexes(conn: Connection, tableName: SchemaTableName): List<IndexSpec> {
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
            ps.setString(1, tableName.value)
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

    private fun buildExpectedIndexDefinition(tableName: SchemaTableName, spec: IndexSpec): String {
        val unique = if (spec.isUnique) "UNIQUE " else ""
        val cols = spec.columns.joinToString(", ")
        return "CREATE ${unique}INDEX ${spec.name} ON ${tableName.value} USING ${spec.accessMethod} ($cols)"
    }

    private fun normalizeIndexDefinition(raw: String?): String =
        raw.orEmpty()
            .trim()
            .lowercase()
            .replace(" on public.", " on ")
            .replace(Regex("\\s+"), " ")

    private data class CheckConstraint(val name: String, val definition: String, val isValid: Boolean)

    private fun loadCheckConstraints(conn: Connection, tableName: SchemaTableName): List<CheckConstraint> {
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
            ps.setString(1, tableName.value)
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

    private fun loadPrimaryKeyColumns(conn: Connection, tableName: SchemaTableName): List<String> {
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
            ps.setString(1, tableName.value)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    cols += rs.getString(1)
                }
            }
        }
        return cols
    }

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
                "columns=$columns,included=$includedColumns," +
                "predicate=${predicate ?: "<none>"},expression=${expression ?: "<none>"}"
    }

    private val EXPECTED_V1_INDEXES: Map<SchemaTableName, List<IndexSpec>> = mapOf(
        SchemaTableName("sessions") to listOf(
            IndexSpec(name = "sessions_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(
                name = "sessions_refresh_token_selector",
                columns = listOf("refresh_token_selector"),
                isUnique = true,
            ),
            IndexSpec(name = "sessions_family_id", columns = listOf("family_id"), isUnique = false),
        ),
        SchemaTableName("nonces") to listOf(
            IndexSpec(name = "nonces_nonce_unique", columns = listOf("nonce"), isUnique = true),
            IndexSpec(name = "nonces_expires_at", columns = listOf("expires_at"), isUnique = false),
        ),
        SchemaTableName("transactions") to listOf(
            IndexSpec(name = "transactions_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "transactions_created_at", columns = listOf("created_at"), isUnique = false),
        ),
        SchemaTableName("swap_quotes") to listOf(
            IndexSpec(name = "swap_quotes_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "swap_quotes_expires_at", columns = listOf("expires_at"), isUnique = false),
        ),
        SchemaTableName("staking_positions") to listOf(
            IndexSpec(name = "staking_positions_opportunity_id", columns = listOf("opportunity_id"), isUnique = false),
            IndexSpec(name = "staking_positions_wallet_address", columns = listOf("wallet_address"), isUnique = false),
            IndexSpec(name = "staking_positions_created_at", columns = listOf("created_at"), isUnique = false),
        ),
        SchemaTableName("device_tokens") to listOf(
            IndexSpec(name = "device_tokens_wallet_address", columns = listOf("wallet_address"), isUnique = false),
        ),
        SchemaTableName("pending_notifications") to listOf(
            IndexSpec(
                name = "pending_notifications_wallet_address",
                columns = listOf("wallet_address"),
                isUnique = false,
            ),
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
    private val EXPECTED_V1_PKS: Map<SchemaTableName, List<String>> = mapOf(
        SchemaTableName("sessions") to listOf("id"),
        SchemaTableName("nonces") to listOf("nonce"),
        SchemaTableName("idempotency_keys") to listOf("key", "wallet_address", "endpoint"),
        SchemaTableName("transactions") to listOf("tx_hash"),
        SchemaTableName("swap_quotes") to listOf("quote_id"),
        SchemaTableName("staking_positions") to listOf("position_id"),
        SchemaTableName("device_tokens") to listOf("id"),
        SchemaTableName("pending_notifications") to listOf("id"),
    )

    private val EXPECTED_V1_COLUMNS: Map<SchemaTableName, Map<String, ColumnSpec>> = mapOf(
        SchemaTableName("sessions") to mapOf(
            "id" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "refresh_token_selector" to VARCHAR_36,
            "refresh_token_hash" to TEXT_NN,
            "family_id" to VARCHAR_36,
            "device_fingerprint" to TEXT_NULL,
            "expires_at" to INT8_NN,
            "revoked_at" to INT8_NULL,
        ),
        SchemaTableName("nonces") to mapOf(
            "nonce" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "expires_at" to INT8_NN,
            "used_at" to INT8_NULL,
        ),
        SchemaTableName("idempotency_keys") to mapOf(
            "key" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "endpoint" to ColumnSpec(setOf("varchar"), 200, false),
            "request_hash" to ColumnSpec(setOf("varchar"), 64, true),
            "response_snapshot" to TEXT_NULL,
            "response_status" to INT4_NULL,
            "created_at" to INT8_NN,
            "expires_at" to INT8_NN,
        ),
        SchemaTableName("transactions") to mapOf(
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
        SchemaTableName("swap_quotes") to mapOf(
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
        SchemaTableName("staking_positions") to mapOf(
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
        SchemaTableName("device_tokens") to mapOf(
            "id" to VARCHAR_36,
            "wallet_address" to VARCHAR_42,
            "fcm_token" to TEXT_NN,
            "platform" to ColumnSpec(setOf("varchar"), 10, false),
            "updated_at" to INT8_NN,
            "active" to ColumnSpec(setOf("bool"), null, false, expectedDefault = "true"),
        ),
        SchemaTableName("pending_notifications") to mapOf(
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
