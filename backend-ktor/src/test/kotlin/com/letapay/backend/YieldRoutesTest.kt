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

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class YieldRoutesTest {
    @Test
    fun `read only yield opportunities remain available`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.get("/yield/opportunities") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("lido-eth-1"))
    }

    @Test
    fun `stake and unstake are unavailable and do not create projected positions`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val stake = client.post("/yield/stake") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            contentType(ContentType.Application.Json)
            setBody("""{"opportunityId":"lido-eth-1","amount":"0.5","idempotencyKey":"stake-a1"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, stake.status)
        assertTrue(stake.bodyAsText().contains("TRANSACTION_EXECUTION_UNAVAILABLE"))

        val unstake = client.post("/yield/unstake") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, unstake.status)

        val positions = client.get("/yield/positions") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, positions.status)
    }

    private fun testJwt(): String =
        TestAuthSessionFactory.issueToken(
            wallet = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e",
            sessionId = "yield-a1-test",
        )
}
