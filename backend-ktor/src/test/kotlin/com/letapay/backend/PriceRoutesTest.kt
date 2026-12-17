/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package com.letapay.backend

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals

class PriceRoutesTest {
    @Test
    fun `public price endpoint enforces per-client request budget`() = testBackendApplication {
        application { configureApp(backendTestOverrides()) }

        repeat(60) {
            assertEquals(HttpStatusCode.OK, client.get("/prices/ethereum/ETH").status)
        }

        assertEquals(HttpStatusCode.TooManyRequests, client.get("/prices/ethereum/ETH").status)
    }

    @Test
    fun `client supplied x forward header cannot rotate the price request budget`() = testBackendApplication {
        application { configureApp(backendTestOverrides()) }

        repeat(60) { attempt ->
            assertEquals(
                HttpStatusCode.OK,
                client.get("/prices/ethereum/ETH") {
                    header("X-Forwarded-For", "198.51.100.$attempt")
                }.status,
            )
        }

        assertEquals(
            HttpStatusCode.TooManyRequests,
            client.get("/prices/ethereum/ETH") {
                header("X-Forwarded-For", "203.0.113.199")
            }.status,
        )
    }

    @Test
    fun `fly client ip buckets are distinct`() = testBackendApplication {
        application { configureApp(backendTestOverrides()) }

        repeat(60) {
            assertEquals(
                HttpStatusCode.OK,
                client.get("/prices/ethereum/ETH") { header("Fly-Client-IP", "198.51.100.10") }.status,
            )
        }
        assertEquals(
            HttpStatusCode.TooManyRequests,
            client.get("/prices/ethereum/ETH") { header("Fly-Client-IP", "198.51.100.10") }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.get("/prices/ethereum/ETH") { header("Fly-Client-IP", "198.51.100.11") }.status,
        )
    }
}
