/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package com.letapay.backend

import io.ktor.client.request.get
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
}
