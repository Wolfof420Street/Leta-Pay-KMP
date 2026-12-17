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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SwapRoutesTest {
    @Test
    fun `recognized chain quote remains unavailable until explicitly approved`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.post("/swap/quote") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            contentType(ContentType.Application.Json)
            setBody("""{"fromAsset":"ETH","toAsset":"USDC","amount":"0.1","chain":1,"slippageBps":50}""")
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("UNSUPPORTED_CHAIN"))
        assertFalse(response.bodyAsText().contains("quoteId"))
    }

    @Test
    fun `unknown chain quote is rejected without fallback`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.post("/swap/quote") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            contentType(ContentType.Application.Json)
            setBody("""{"fromAsset":"ETH","toAsset":"USDC","amount":"0.1","chain":10,"slippageBps":50}""")
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("UNSUPPORTED_CHAIN"))
    }

    @Test
    fun `swap execute never returns construction or execution success`() = testApplication {
        application { configureApp(backendTestOverrides()) }

        val response = client.post("/swap/execute") {
            header(HttpHeaders.Authorization, "Bearer ${testJwt()}")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("TRANSACTION_EXECUTION_UNAVAILABLE"))
        assertFalse(response.bodyAsText().contains("unsignedTx"))
    }

    private fun testJwt(): String =
        TestAuthSessionFactory.issueToken(
            wallet = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e",
            sessionId = "swap-session-test",
        )
}
