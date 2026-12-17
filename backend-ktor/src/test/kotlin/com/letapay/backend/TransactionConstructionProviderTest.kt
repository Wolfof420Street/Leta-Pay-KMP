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

import com.letapay.backend.error.TransactionConstructionUnavailableException
import com.letapay.backend.model.swap.SwapQuote
import com.letapay.backend.model.swap.SwapQuoteRequest
import com.letapay.backend.service.UnavailableTransactionConstructionProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TransactionConstructionProviderTest {
    @Test
    fun `provider absence is explicit for every construction capability`() = runTest {
        val provider = UnavailableTransactionConstructionProvider()
        fun <T> assertUnavailable(result: Result<T>) {
            val exception = assertFailsWith<TransactionConstructionUnavailableException> {
                result.getOrThrow()
            }
            assertEquals("TRANSACTION_CONSTRUCTION_UNAVAILABLE", exception.code)
        }

        assertUnavailable(provider.buildTransfer("from", "to", "ETH", "1", 1L))
        assertUnavailable(provider.getSwapQuote("from", SwapQuoteRequest("ETH", "USDC", "1", 1L, 50)))
        assertUnavailable(
            provider.buildSwap(
                "from",
                SwapQuote("quote", "ETH", "USDC", "1", "1", "1", 0, "0", 1L, "0x", 1L, 50),
            ),
        )
        assertUnavailable(
            provider.buildStake(
                "from",
                com.letapay.backend.model.yield.StakeRequest("opportunity", "1", "key"),
                1L,
            ),
        )
    }
}
