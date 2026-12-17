/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend

import com.letapay.backend.db.Transactions
import com.letapay.backend.service.isLegacySyntheticTransactionHash
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransactionRoutesTest {
    private val wallet = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"

    @Test
    fun `build rejects missing chain instead of defaulting to ethereum`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.post("/transactions/build") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            header("Idempotency-Key", "build-key-missing-chain")
            contentType(ContentType.Application.Json)
            setBody("""{"to":"0x1111111111111111111111111111111111111111"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("X-Chain-Id header is required"))
    }

    @Test
    fun `build rejects malformed and unapproved chain ids`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val malformed = client.post("/transactions/build") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            header("Idempotency-Key", "build-key-malformed-chain")
            header("X-Chain-Id", "ethereum")
            contentType(ContentType.Application.Json)
            setBody("""{"to":"0x1111111111111111111111111111111111111111"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)

        val unapproved = client.post("/transactions/build") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            header("Idempotency-Key", "build-key-unapproved-chain")
            header("X-Chain-Id", "1")
            contentType(ContentType.Application.Json)
            setBody("""{"to":"0x1111111111111111111111111111111111111111"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, unapproved.status)
        assertTrue(unapproved.bodyAsText().contains("UNSUPPORTED_CHAIN"))
    }

    @Test
    fun `send fails closed and does not create a transaction or notification`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.post("/transactions/send") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            header("Idempotency-Key", "send-fail-closed")
            contentType(ContentType.Application.Json)
            setBody("""{"signedTx":"not-a-verified-signed-transaction"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("TRANSACTION_EXECUTION_UNAVAILABLE"))
        assertFalse(response.bodyAsText().contains("txHash"))

        val history = client.get("/transactions/history") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
        }
        assertEquals(HttpStatusCode.OK, history.status)
        assertFalse(history.bodyAsText().contains("send-fail-closed"))
    }

    @Test
    fun `transaction status does not disclose another wallet transaction`() = testApplication {
        application { configureApp(backendTestOverrides()) }
        client.get("/capabilities/chains")

        val ownerWallet = "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val txHash = "0x${"ab".repeat(32)}"
        val ownerToken = TestAuthSessionFactory.issueToken(ownerWallet, "owner-session")
        transaction {
            Transactions.insert {
                it[Transactions.txHash] = txHash
                it[Transactions.walletAddress] = ownerWallet
                it[Transactions.toAddress] = "0xcccccccccccccccccccccccccccccccccccccccc"
                it[Transactions.status] = "confirmed"
                it[Transactions.signedTx] = "synthetic-test-only"
                it[Transactions.createdAt] = 1L
            }
        }

        val ownerResponse = client.get("/transactions/status/$txHash") {
            header(HttpHeaders.Authorization, "Bearer $ownerToken")
        }
        assertEquals(HttpStatusCode.OK, ownerResponse.status)
        assertTrue(ownerResponse.bodyAsText().contains("confirmed"))

        val otherWalletResponse = client.get("/transactions/status/$txHash") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
        }
        assertEquals(HttpStatusCode.OK, otherWalletResponse.status)
        assertTrue(otherWalletResponse.bodyAsText().contains("unknown"))
        assertFalse(otherWalletResponse.bodyAsText().contains("confirmed"))
    }

    @Test
    fun `chain capability discovery does not advertise transaction support`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.get("/capabilities/chains")

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("\"productionApproved\":false"))
        assertTrue(body.contains("\"enabledOperations\":[]"))
    }

    @Test
    fun `legacy uuid shaped synthetic hashes are classified as unverified`() {
        assertTrue(
            "0x0123456789abcdef0123456789abcdef00000000000000000000000000000000"
                .isLegacySyntheticTransactionHash(),
        )
        assertFalse(
            "0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                .isLegacySyntheticTransactionHash(),
        )
    }

    private fun testJwt(): String =
        TestAuthSessionFactory.issueToken(wallet = wallet, sessionId = "a1-transaction-test")
}
