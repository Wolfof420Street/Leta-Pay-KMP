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

import com.letapay.backend.error.TransactionExecutionUnavailableError
import com.letapay.backend.middleware.enforceWalletRateLimit
import com.letapay.backend.middleware.killSwitchGuard
import com.letapay.backend.security.WalletPrincipal
import com.letapay.backend.service.RateLimiterService
import com.letapay.backend.service.YieldService
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import org.koin.ktor.ext.inject

/** Yield execution is disabled until positions are derived from authoritative chain evidence. */
fun Route.configureYieldRoutes() {
    val yieldService by inject<YieldService>()
    val rateLimiter by inject<RateLimiterService>()

    authenticate("session-auth") {
        route("/yield") {
            get("/opportunities") {
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                call.enforceWalletRateLimit(rateLimiter, principal.walletAddress)
                val chainParam = call.request.queryParameters["chain"]
                val chain = chainParam?.toLongOrNull()
                    ?: chainParam?.let {
                        throw com.letapay.backend.error.InvalidRequestError(
                            "chain must be a valid numeric chain id.",
                        )
                    }
                call.respond(yieldService.getOpportunities(chain))
            }

            post("/stake") {
                call.rejectUnavailableYieldMutation(rateLimiter)
            }

            post("/unstake") {
                call.rejectUnavailableYieldMutation(rateLimiter)
            }

            get("/positions") {
                call.rejectUnavailableYieldPositions(rateLimiter)
            }
        }
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.rejectUnavailableYieldMutation(
    rateLimiter: RateLimiterService,
): Nothing {
    killSwitchGuard()
    val principal = requireNotNull(principal<WalletPrincipal>())
    enforceWalletRateLimit(rateLimiter, principal.walletAddress)
    throw TransactionExecutionUnavailableError()
}

private suspend fun io.ktor.server.application.ApplicationCall.rejectUnavailableYieldPositions(
    rateLimiter: RateLimiterService,
): Nothing {
    val principal = requireNotNull(principal<WalletPrincipal>())
    enforceWalletRateLimit(rateLimiter, principal.walletAddress)
    throw TransactionExecutionUnavailableError()
}
