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

import java.lang.reflect.Proxy
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExistingV1SchemaValidatorTest {
    private val expectedTables = setOf(
        "sessions",
        "nonces",
        "idempotency_keys",
        "transactions",
        "swap_quotes",
        "staking_positions",
        "device_tokens",
        "pending_notifications",
    )

    @Test
    fun `missing expected table fails closed`() {
        val error = assertFailsWith<MigrationStateException> {
            ExistingV1SchemaValidator.validate(noOpConnection(), expectedTables - "sessions")
        }
        assertTrue(error.message.orEmpty().contains("missing expected V1 tables: [sessions]"))
    }

    @Test
    fun `unexpected extra table fails closed`() {
        val error = assertFailsWith<MigrationStateException> {
            ExistingV1SchemaValidator.validate(noOpConnection(), expectedTables + "rogue_table")
        }
        assertTrue(error.message.orEmpty().contains("unexpected tables in public schema: [rogue_table]"))
    }

    @Test
    fun `matching table set proceeds past table-set check into column inspection`() {
        val error = assertFailsWith<IllegalStateException> {
            ExistingV1SchemaValidator.validate(failingPrepareConnection(), expectedTables)
        }
        assertTrue(error.message == "prepareStatement reached")
    }

    private fun noOpConnection(): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "rollback", "close" -> Unit
                else -> error("Unexpected call: ${method.name}")
            }
        } as Connection

    private fun failingPrepareConnection(): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "prepareStatement" -> error("prepareStatement reached")
                "rollback", "close" -> Unit
                else -> error("Unexpected call: ${method.name}")
            }
        } as Connection
}
