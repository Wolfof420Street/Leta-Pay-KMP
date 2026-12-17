/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.app.core.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import template.core.base.database.initializeAndMigrateDesktopDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqlDelightMigrationTest {

    @Test
    fun `fresh desktop database creates v2 schema and sets user_version to 2`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.use {
            initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
            assertEquals(2L, readUserVersion(driver))
            val db = LetaPayDatabase(driver)
            assertTrue(db.letaPayDatabaseQueries.selectTransactionRecords().executeAsList().isEmpty())
        }
    }

    @Test
    fun `v1 database migrates to v2 normalizing valid addresses and preserving collisions and spot keys`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.use {
            seedV1Schema(driver, userVersion = 1L)

            val ownerMixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
            val ownerLower = ownerMixed.lowercase()
            val contactUpper = "0xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            val contactLower = contactUpper.lowercase()
            val otherMixed = "0x1234567890AbCdEf1234567890aBcDeF12345678"
            val otherLower = otherMixed.lowercase()

            // Identical contact duplicates -> should merge cleanly
            driver.execute(null, "INSERT INTO contact VALUES ('$ownerMixed', '$contactUpper', 'Alice', 1, 100, 'local')", 0)
            driver.execute(null, "INSERT INTO contact VALUES ('$ownerLower', '$contactLower', 'Alice', 1, 100, 'local')", 0)

            // Messages, staking, idempotency_record
            driver.execute(null, "INSERT INTO chat_message VALUES ('m1', 't1', '$ownerMixed', '$contactUpper', 'hi', 'Delivered', 1)", 0)
            driver.execute(null, "INSERT INTO pending_message VALUES ('p1', 't1', '$ownerMixed', '$contactUpper', '{}', 'Queued', 0, NULL, 2)", 0)
            driver.execute(null, "INSERT INTO staking_position VALUES ('sp1', '$ownerMixed', 1, 'ETH', '1.0', 'lido', 3)", 0)
            driver.execute(null, "INSERT INTO idempotency_record VALUES ('k1', '$ownerMixed', '/swap', 'h1', 999)", 0)

            // Portfolio cache: non-colliding valid hex, colliding pair, invalid hex, and spot:* key
            driver.execute(null, "INSERT INTO portfolio_cache VALUES ('$otherMixed', '$otherMixed', '{\"bal\":\"1\"}', 0)", 0)
            driver.execute(null, "INSERT INTO portfolio_cache VALUES ('$ownerMixed', '$ownerMixed', '{\"bal\":\"2\"}', 0)", 0)
            driver.execute(null, "INSERT INTO portfolio_cache VALUES ('$ownerLower', '$ownerLower', '{\"bal\":\"3\"}', 0)", 0)
            driver.execute(null, "INSERT INTO portfolio_cache VALUES ('0xZZZZ567890AbCdEf1234567890aBcDeF12345678', '0xZZZZ567890AbCdEf1234567890aBcDeF12345678', '{}', 0)", 0)
            driver.execute(null, "INSERT INTO portfolio_cache VALUES ('spot:1:ETH:USDC', '1:ETH:USDC', '3000.0', 10)", 0)

            initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
            assertEquals(2L, readUserVersion(driver))

            val db = LetaPayDatabase(driver)
            val contacts = db.letaPayDatabaseQueries.selectContactsByOwner(ownerLower).executeAsList()
            assertEquals(1, contacts.size)
            assertEquals(contactLower, contacts.single().contact_wallet)
            assertEquals("Alice", contacts.single().alias)

            val chat = db.letaPayDatabaseQueries.selectChatMessagesByThread("t1").executeAsList().single()
            assertEquals(ownerLower, chat.sender_wallet)
            assertEquals(contactLower, chat.recipient_wallet)

            val pending = db.letaPayDatabaseQueries.selectAllPendingMessages().executeAsList().single()
            assertEquals(ownerLower, pending.sender_wallet)

            val staking = db.letaPayDatabaseQueries.selectStakingPositionsByWallet(ownerLower).executeAsList().single()
            assertEquals(ownerLower, staking.wallet_address)

            assertEquals(ownerLower, querySingleString(driver, "SELECT wallet_address FROM idempotency_record WHERE idempotency_key = 'k1'"))
            assertEquals("{\"bal\":\"1\"}", db.letaPayDatabaseQueries.selectPortfolioCache(otherLower).executeAsOne().serialized_data)
            assertEquals(2L, querySingleLong(driver, "SELECT COUNT(*) FROM portfolio_cache WHERE LOWER(id) = '$ownerLower'"))
            assertEquals("3000.0", db.letaPayDatabaseQueries.selectPortfolioCache("1:ETH:USDC").executeAsOne().serialized_data)
            assertEquals(1L, querySingleLong(driver, "SELECT COUNT(*) FROM portfolio_cache WHERE id LIKE '0xZZZZ%'"))
        }
    }

    @Test
    fun `differing canonical contact duplicates abort migration and preserve user_version 1`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.use {
            seedV1Schema(driver, userVersion = 1L)
            val ownerMixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
            val ownerLower = ownerMixed.lowercase()
            val contact = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

            driver.execute(null, "INSERT INTO contact VALUES ('$ownerMixed', '$contact', 'Alice', 1, 100, 'local')", 0)
            driver.execute(null, "INSERT INTO contact VALUES ('$ownerLower', '$contact', 'Bob', 0, 200, 'remote')", 0)

            assertFailsWith<Exception> {
                initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
            }
            assertEquals(1L, readUserVersion(driver))
            assertEquals(2L, querySingleLong(driver, "SELECT COUNT(*) FROM contact"))
        }
    }

    @Test
    fun `partial v1 schema with user_version 0 fails closed without migrating`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.use {
            driver.execute(
                null,
                "CREATE TABLE contact (owner_wallet TEXT NOT NULL, contact_wallet TEXT NOT NULL, PRIMARY KEY (owner_wallet, contact_wallet))",
                0,
            )
            assertFailsWith<IllegalStateException> {
                initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
            }
            assertEquals(0L, readUserVersion(driver))
        }
    }

    @Test
    fun `full valid v1 schema with user_version 0 validates, migrates to v2, and preserves data`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.use {
            seedV1Schema(driver, userVersion = 0L)
            val ownerMixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
            val contactMixed = "0xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            driver.execute(null, "INSERT INTO contact VALUES ('$ownerMixed', '$contactMixed', 'Alice', 1, 100, 'local')", 0)

            initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
            assertEquals(2L, readUserVersion(driver))

            val db = LetaPayDatabase(driver)
            val contacts = db.letaPayDatabaseQueries.selectContactsByOwner(ownerMixed.lowercase()).executeAsList()
            assertEquals(1, contacts.size)
            assertEquals(contactMixed.lowercase(), contacts.single().contact_wallet)
        }
    }

    @Test
    fun `user_version 0 with unexpected table, extra column, wrong type, or wrong PK fails closed`() {
        val mutations = listOf(
            "unexpected table" to "CREATE TABLE rogue_local (id TEXT PRIMARY KEY)",
            "extra column" to "ALTER TABLE contact ADD COLUMN extra_col TEXT",
            "wrong PK" to "DROP TABLE device_token; CREATE TABLE device_token (token TEXT NOT NULL, platform TEXT NOT NULL, registered_at INTEGER NOT NULL)",
            "wrong column type" to "DROP TABLE device_token; CREATE TABLE device_token (token INTEGER NOT NULL PRIMARY KEY, platform TEXT NOT NULL, registered_at INTEGER NOT NULL)",
        )
        mutations.forEach { (_, sql) ->
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            driver.use {
                seedV1Schema(driver, userVersion = 0L)
                sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach {
                    driver.execute(null, it, 0)
                }
                assertFailsWith<IllegalStateException> {
                    initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
                }
                assertEquals(0L, readUserVersion(driver))
            }
        }
    }

    @Test
    fun `downgrade from newer user_version fails closed without modifying database`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.use {
            seedV1Schema(driver, userVersion = 99L)
            assertFailsWith<IllegalStateException> {
                initializeAndMigrateDesktopDatabase(driver, LetaPayDatabase.Schema)
            }
            assertEquals(99L, readUserVersion(driver))
        }
    }

    private fun seedV1Schema(driver: SqlDriver, userVersion: Long) {
        LetaPayDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA user_version = $userVersion", 0)
    }

    private fun readUserVersion(driver: SqlDriver): Long =
        querySingleLong(driver, "PRAGMA user_version")

    private fun querySingleLong(driver: SqlDriver, sql: String): Long =
        driver.executeQuery(
            null,
            sql,
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
            0,
        ).value

    private fun querySingleString(driver: SqlDriver, sql: String): String =
        driver.executeQuery(
            null,
            sql,
            { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0).orEmpty() else "") },
            0,
        ).value
}
