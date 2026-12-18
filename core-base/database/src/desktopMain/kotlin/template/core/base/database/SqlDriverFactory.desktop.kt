/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package template.core.base.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver

actual fun createSqlDriver(
    schema: SqlSchema<QueryResult.Value<Unit>>,
    databaseName: String,
    platformContext: Any?,
): SqlDriver {
    val databasePath = AppDatabaseFactory().databasePath(databaseName = databaseName)
    val driver = JdbcSqliteDriver(url = "jdbc:sqlite:$databasePath")
    initializeAndMigrateDesktopDatabase(driver, schema)
    return driver
}

fun initializeAndMigrateDesktopDatabase(
    driver: SqlDriver,
    schema: SqlSchema<QueryResult.Value<Unit>>,
) {
    driver.execute(null, "BEGIN IMMEDIATE", 0)
    try {
        migrateDesktopSchema(driver, schema)
        driver.execute(null, "COMMIT", 0)
    } catch (t: Throwable) {
        runCatching { driver.execute(null, "ROLLBACK", 0) }
        throw t
    }
}

private fun migrateDesktopSchema(
    driver: SqlDriver,
    schema: SqlSchema<QueryResult.Value<Unit>>,
) {
    val currentVersion = readUserVersion(driver)
    when {
        currentVersion == 0L -> migrateFromUnknownSchema(driver, schema)
        currentVersion < schema.version -> migrateFromOlderSchema(driver, schema, currentVersion)
        currentVersion > schema.version -> error(
            "Database schema version $currentVersion is newer than supported ${schema.version}.",
        )
    }
}

private fun migrateFromUnknownSchema(
    driver: SqlDriver,
    schema: SqlSchema<QueryResult.Value<Unit>>,
) {
    val existingTables = readExistingTables(driver)
    if (existingTables.isEmpty()) {
        schema.create(driver)
    } else {
        validateExistingV1Schema(driver, existingTables)
        if (schema.version > 1L) {
            schema.migrate(driver, 1L, schema.version)
        }
    }
    driver.execute(null, "PRAGMA user_version = ${schema.version}", 0)
}

private fun migrateFromOlderSchema(
    driver: SqlDriver,
    schema: SqlSchema<QueryResult.Value<Unit>>,
    currentVersion: Long,
) {
    schema.migrate(driver, currentVersion, schema.version)
    driver.execute(null, "PRAGMA user_version = ${schema.version}", 0)
}

private fun readUserVersion(driver: SqlDriver): Long =
    driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L)
        },
        parameters = 0,
    ).value

private fun readExistingTables(driver: SqlDriver): Set<String> =
    driver.executeQuery(
        identifier = null,
        sql = "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
        mapper = { cursor ->
            val tables = mutableSetOf<String>()
            while (cursor.next().value) {
                cursor.getString(0)?.let { tables += it }
            }
            QueryResult.Value(tables)
        },
        parameters = 0,
    ).value

private data class SqliteColumnSpec(
    val type: String,
    val notNull: Boolean,
)

private data class ActualSqliteColumn(
    val type: String,
    val notNull: Boolean,
    val pkOrder: Int,
)

private data class SqliteTableSpec(
    val columns: Map<String, SqliteColumnSpec>,
    val primaryKey: List<String>,
)

private fun validateExistingV1Schema(driver: SqlDriver, existingTables: Set<String>) {
    val missingTables = EXPECTED_V1_SQLITE_TABLES.keys - existingTables
    if (missingTables.isNotEmpty()) {
        error(
            "Desktop DB has user_version=0 with partial/unknown schema; missing tables: ${missingTables.sorted()}",
        )
    }
    val extraTables = existingTables - EXPECTED_V1_SQLITE_TABLES.keys
    if (extraTables.isNotEmpty()) {
        error(
            "Desktop DB has user_version=0 with unexpected tables: ${extraTables.sorted()}",
        )
    }
    EXPECTED_V1_SQLITE_TABLES.forEach { (table, spec) ->
        val actualCols = readActualColumns(driver, table)
        validateTableColumns(table, spec, actualCols)
        validateTablePrimaryKey(table, spec.primaryKey, actualCols)
        validateSqliteTableIndexes(driver, table, spec.primaryKey)
    }
}

private fun readActualColumns(driver: SqlDriver, table: String): Map<String, ActualSqliteColumn> =
    driver.executeQuery(
        identifier = null,
        sql = "PRAGMA table_info($table)",
        mapper = { cursor ->
            val cols = mutableMapOf<String, ActualSqliteColumn>()
            while (cursor.next().value) {
                val name = cursor.getString(1) ?: continue
                val type = cursor.getString(2).orEmpty().uppercase()
                val notNull = (cursor.getLong(3) ?: 0L) != 0L
                val pkOrder = (cursor.getLong(5) ?: 0L).toInt()
                cols[name] = ActualSqliteColumn(type, notNull, pkOrder)
            }
            QueryResult.Value(cols)
        },
        parameters = 0,
    ).value

private fun validateTableColumns(
    table: String,
    spec: SqliteTableSpec,
    actualCols: Map<String, ActualSqliteColumn>,
) {
    val missingCols = spec.columns.keys - actualCols.keys
    val extraCols = actualCols.keys - spec.columns.keys
    if (missingCols.isNotEmpty() || extraCols.isNotEmpty()) {
        error(
            "Desktop DB table '$table' columns mismatch: " +
                "missing=${missingCols.sorted()} extra=${extraCols.sorted()}",
        )
    }
    spec.columns.forEach { (colName, colSpec) ->
        val actual = actualCols.getValue(colName)
        if (actual.type != colSpec.type) {
            error("Desktop DB table '$table.$colName' type=${actual.type}, expected=${colSpec.type}")
        }
        if (actual.notNull != colSpec.notNull) {
            error(
                "Desktop DB table '$table.$colName' notNull=${actual.notNull}, " +
                    "expected=${colSpec.notNull}",
            )
        }
    }
}

private fun validateTablePrimaryKey(
    table: String,
    expectedPk: List<String>,
    actualCols: Map<String, ActualSqliteColumn>,
) {
    val actualPk = actualCols.entries
        .filter { it.value.pkOrder > 0 }
        .sortedBy { it.value.pkOrder }
        .map { it.key }
    if (actualPk != expectedPk) {
        error("Desktop DB table '$table' PK=$actualPk, expected=$expectedPk")
    }
}

private fun validateSqliteTableIndexes(driver: SqlDriver, table: String, expectedPk: List<String>) {
    val indexNames = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA index_list($table)",
        mapper = { cursor ->
            val list = mutableListOf<Pair<String, Boolean>>()
            while (cursor.next().value) {
                val idxName = cursor.getString(1) ?: continue
                val unique = (cursor.getLong(2) ?: 0L) != 0L
                list += idxName to unique
            }
            QueryResult.Value(list)
        },
        parameters = 0,
    ).value

    indexNames.forEach { (idxName, unique) ->
        if (unique && !idxName.startsWith("sqlite_autoindex_")) {
            validateUniqueIndex(driver, table, idxName, expectedPk)
        }
    }
}

private fun validateUniqueIndex(
    driver: SqlDriver,
    table: String,
    indexName: String,
    expectedPk: List<String>,
) {
    val cols = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA index_info($indexName)",
        mapper = { cursor ->
            val colList = mutableListOf<String>()
            while (cursor.next().value) {
                cursor.getString(2)?.let { colList += it }
            }
            QueryResult.Value(colList)
        },
        parameters = 0,
    ).value
    if (cols != expectedPk) {
        error("Desktop DB table '$table' has unexpected UNIQUE index '$indexName' on $cols")
    }
}

private val TXT_NN = SqliteColumnSpec("TEXT", notNull = true)
private val TXT_NULL = SqliteColumnSpec("TEXT", notNull = false)
private val INT_NN = SqliteColumnSpec("INTEGER", notNull = true)

private val EXPECTED_V1_SQLITE_TABLES: Map<String, SqliteTableSpec> = mapOf(
    "chat_message" to SqliteTableSpec(
        columns = mapOf(
            "id" to TXT_NN,
            "thread_id" to TXT_NN,
            "sender_wallet" to TXT_NN,
            "recipient_wallet" to TXT_NN,
            "content" to TXT_NN,
            "status" to TXT_NN,
            "created_at" to INT_NN,
        ),
        primaryKey = listOf("id"),
    ),
    "pending_message" to SqliteTableSpec(
        columns = mapOf(
            "id" to TXT_NN,
            "thread_id" to TXT_NN,
            "sender_wallet" to TXT_NN,
            "recipient_wallet" to TXT_NN,
            "local_payload" to TXT_NN,
            "status" to TXT_NN,
            "retry_count" to INT_NN,
            "last_error" to TXT_NULL,
            "created_at" to INT_NN,
        ),
        primaryKey = listOf("id"),
    ),
    "transaction_record" to SqliteTableSpec(
        columns = mapOf(
            "idempotency_key" to TXT_NN,
            "tx_hash" to TXT_NULL,
            "asset_id" to TXT_NN,
            "chain_id" to INT_NN,
            "amount" to TXT_NN,
            "status" to TXT_NN,
            "updated_at" to INT_NN,
        ),
        primaryKey = listOf("idempotency_key"),
    ),
    "idempotency_record" to SqliteTableSpec(
        columns = mapOf(
            "idempotency_key" to TXT_NN,
            "wallet_address" to TXT_NN,
            "endpoint" to TXT_NN,
            "payload_hash" to TXT_NN,
            "expires_at" to INT_NN,
        ),
        primaryKey = listOf("idempotency_key"),
    ),
    "token_metadata" to SqliteTableSpec(
        columns = mapOf(
            "asset_id" to TXT_NN,
            "symbol" to TXT_NN,
            "decimals" to INT_NN,
            "name" to TXT_NN,
            "updated_at" to INT_NN,
        ),
        primaryKey = listOf("asset_id"),
    ),
    "staking_position" to SqliteTableSpec(
        columns = mapOf(
            "id" to TXT_NN,
            "wallet_address" to TXT_NN,
            "chain_id" to INT_NN,
            "asset_id" to TXT_NN,
            "amount" to TXT_NN,
            "provider_id" to TXT_NN,
            "updated_at" to INT_NN,
        ),
        primaryKey = listOf("id"),
    ),
    "device_token" to SqliteTableSpec(
        columns = mapOf(
            "token" to TXT_NN,
            "platform" to TXT_NN,
            "registered_at" to INT_NN,
        ),
        primaryKey = listOf("token"),
    ),
    "contact" to SqliteTableSpec(
        columns = mapOf(
            "owner_wallet" to TXT_NN,
            "contact_wallet" to TXT_NN,
            "alias" to TXT_NULL,
            "is_favorite" to INT_NN,
            "last_interaction_at" to INT_NN,
            "source" to TXT_NN,
        ),
        primaryKey = listOf("owner_wallet", "contact_wallet"),
    ),
    "portfolio_cache" to SqliteTableSpec(
        columns = mapOf(
            "id" to TXT_NN,
            "wallet_address" to TXT_NN,
            "serialized_data" to TXT_NN,
            "updated_at" to INT_NN,
        ),
        primaryKey = listOf("id"),
    ),
)
