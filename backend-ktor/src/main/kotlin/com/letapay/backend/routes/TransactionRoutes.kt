/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.routes

import com.letapay.app.core.model.PaginatedRequest
import com.letapay.backend.blockchain.SupportedChainRegistry
import com.letapay.backend.blockchain.TransactionOperation
import com.letapay.backend.error.InvalidRequestError
import com.letapay.backend.error.InvalidTxHashError
import com.letapay.backend.error.MissingIdempotencyKeyError
import com.letapay.backend.error.TransactionExecutionUnavailableError
import com.letapay.backend.middleware.enforceWalletRateLimit
import com.letapay.backend.middleware.killSwitchGuard
import com.letapay.backend.model.transaction.BuildRequest
import com.letapay.backend.security.WalletPrincipal
import com.letapay.backend.service.RateLimiterService
import com.letapay.backend.service.TransactionCommandService
import com.letapay.backend.service.TransactionService
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import org.koin.ktor.ext.inject

fun Route.configureTransactionRoutes() {
    val transactionCommandService by inject<TransactionCommandService>()
    val transactionService by inject<TransactionService>()
    val chainRegistry by inject<SupportedChainRegistry>()
    val rateLimiter by inject<RateLimiterService>()

    authenticate("session-auth") {
        route("/transactions") {
            configureBuildRoute(
                transactionCommandService = transactionCommandService,
                chainRegistry = chainRegistry,
                rateLimiter = rateLimiter,
            )
            configureSendRoute(
                rateLimiter = rateLimiter,
            )

            get("/history") {
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
                val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
                val request = PaginatedRequest(limit, offset)
                call.respond(transactionService.history(principal.walletAddress, request))
            }

            get("/status/{txHash}") {
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                val txHash = requireNotNull(call.parameters["txHash"])
                if (!TX_HASH_REGEX.matches(txHash)) {
                    // Fix: invalid hashes now return the required machine code
                    // instead of a generic bad-request payload.
                    throw InvalidTxHashError()
                }
                call.respond(transactionService.status(principal.walletAddress, txHash))
            }
        }
    }
}

private fun Route.configureBuildRoute(
    transactionCommandService: TransactionCommandService,
    chainRegistry: SupportedChainRegistry,
    rateLimiter: RateLimiterService,
) {
    post("/build") {
        call.killSwitchGuard()
        val principal = requireNotNull(call.principal<WalletPrincipal>())
        call.enforceWalletRateLimit(rateLimiter, principal.walletAddress)
        if (call.request.headers["Idempotency-Key"].isNullOrBlank()) throw MissingIdempotencyKeyError()
        val request = call.receive<BuildRequest>()
        val chainId = call.requirePositiveChainId()
        chainRegistry.requireCapability(chainId, TransactionOperation.TRANSFER)
        call.respond(
            transactionCommandService.build(
                walletAddress = principal.walletAddress,
                request = request,
                chainId = chainId,
            ),
        )
    }
}

private fun io.ktor.server.application.ApplicationCall.requirePositiveChainId(): Long {
    val chainHeader = request.headers["X-Chain-Id"]
        ?: throw InvalidRequestError("X-Chain-Id header is required.")
    return chainHeader.toLongOrNull()?.takeIf { it > 0 }
        ?: throw InvalidRequestError("X-Chain-Id must be a positive integer.")
}

private fun Route.configureSendRoute(
    rateLimiter: RateLimiterService,
) {
    post("/send") {
        call.killSwitchGuard()
        val principal = requireNotNull(call.principal<WalletPrincipal>())
        call.enforceWalletRateLimit(rateLimiter, principal.walletAddress)
        throw TransactionExecutionUnavailableError()
    }
}

private val TX_HASH_REGEX = Regex("^0x[a-fA-F0-9]{64}$")
