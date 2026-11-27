/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package com.letapay.backend.routes

import com.letapay.backend.blockchain.SupportedChainRegistry
import com.letapay.backend.blockchain.TransactionOperation
import com.letapay.backend.error.TransactionExecutionUnavailableError
import com.letapay.backend.error.UnsupportedChainError
import com.letapay.backend.middleware.enforceGlobalAndWalletRateLimit
import com.letapay.backend.middleware.killSwitchGuard
import com.letapay.backend.model.swap.SwapQuoteRequest
import com.letapay.backend.security.WalletPrincipal
import com.letapay.backend.service.RateLimiterService
import com.letapay.backend.service.SwapService
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import org.koin.ktor.ext.inject

fun Route.configureSwapRoutes() {
    val chainRegistry by inject<SupportedChainRegistry>()
    val rateLimiter by inject<RateLimiterService>()
    val swapService by inject<SwapService>()

    authenticate("session-auth") {
        route("/swap") {
            post("/quote") {
                call.killSwitchGuard()
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                call.enforceGlobalAndWalletRateLimit(rateLimiter, principal.walletAddress)
                val request = call.receive<SwapQuoteRequest>()
                if (!chainRegistry.isKnown(request.chain)) throw UnsupportedChainError()
                chainRegistry.requireCapability(request.chain, TransactionOperation.SWAP_QUOTE)
                swapService.validateQuoteRequest(request)
                throw TransactionExecutionUnavailableError()
            }

            post("/execute") {
                call.killSwitchGuard()
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                call.enforceGlobalAndWalletRateLimit(rateLimiter, principal.walletAddress)
                throw TransactionExecutionUnavailableError()
            }
        }
    }
}
