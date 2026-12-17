/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.service

import com.letapay.backend.error.TransactionConstructionUnavailableException
import com.letapay.backend.model.swap.SwapQuote
import com.letapay.backend.model.swap.SwapQuoteRequest
import com.letapay.backend.model.swap.UnsignedTx
import com.letapay.backend.model.yield.StakeRequest

/** User transaction construction only. This boundary must never expose a wallet or signer. */
interface TransactionConstructionProvider {
    suspend fun buildTransfer(
        fromAddress: String,
        toAddress: String,
        asset: String,
        amount: String,
        chainId: Long,
    ): Result<UnsignedTx>

    suspend fun getSwapQuote(fromAddress: String, request: SwapQuoteRequest): Result<SwapQuote>

    suspend fun buildSwap(fromAddress: String, quote: SwapQuote): Result<UnsignedTx>

    suspend fun buildStake(fromAddress: String, request: StakeRequest, chainId: Long): Result<UnsignedTx>
}

/** Explicit fail-closed binding until a wallet-less, verified construction provider is approved. */
class UnavailableTransactionConstructionProvider : TransactionConstructionProvider {
    private fun unavailable(): Result<Nothing> = Result.failure(TransactionConstructionUnavailableException())

    override suspend fun buildTransfer(
        fromAddress: String,
        toAddress: String,
        asset: String,
        amount: String,
        chainId: Long,
    ): Result<UnsignedTx> = unavailable()

    override suspend fun getSwapQuote(fromAddress: String, request: SwapQuoteRequest): Result<SwapQuote> = unavailable()

    override suspend fun buildSwap(fromAddress: String, quote: SwapQuote): Result<UnsignedTx> = unavailable()

    override suspend fun buildStake(
        fromAddress: String,
        request: StakeRequest,
        chainId: Long,
    ): Result<UnsignedTx> = unavailable()
}
