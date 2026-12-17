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

import com.letapay.app.core.domain.SiweMessageValidator
import com.letapay.app.core.model.blockchain.WalletAddress
import com.letapay.backend.error.InvalidRequestError
import com.letapay.backend.error.UpstreamTimeoutError
import com.letapay.backend.middleware.attachPreAuthWallet
import com.letapay.backend.middleware.enforcePreAuthRateLimit
import com.letapay.backend.middleware.enforceRefreshRateLimit
import com.letapay.backend.model.auth.FirebaseTokenResponse
import com.letapay.backend.model.auth.NonceRequest
import com.letapay.backend.model.auth.NonceResponse
import com.letapay.backend.model.auth.RefreshRequest
import com.letapay.backend.model.auth.VerifyRequest
import com.letapay.backend.security.JwtTokenService
import com.letapay.backend.security.WalletPrincipal
import com.letapay.backend.service.AuthService
import com.letapay.backend.service.RateLimiterService
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.koin.ktor.ext.inject

fun Route.configureAuthRoutes() {
    val authService by inject<AuthService>()
    val rateLimiter by inject<RateLimiterService>()
    val tokenService by inject<JwtTokenService>()
    val siweValidator = SiweMessageValidator()

    route("/.well-known") {
        get("/jwks.json") {
            call.respond(tokenService.getJwks())
        }
    }

    route("/auth") {
        post("/request-nonce") {
            val request = call.receive<NonceRequest>()
            val canonicalWallet = WalletAddress.normalizeOrNull(request.walletAddress)
                ?: throw InvalidRequestError("walletAddress must be a 42-char 0x address.")
            call.attachPreAuthWallet(canonicalWallet)
            call.enforcePreAuthRateLimit(rateLimiter)
            val nonce = withUpstreamTimeout { authService.generateNonce(canonicalWallet) }
            call.respond(
                NonceResponse(
                    nonce = nonce.nonce,
                    expiresAt = nonce.expiresAt,
                ),
            )
        }

        post("/verify-signature") {
            val request = call.receive<VerifyRequest>()
            val parsedSiwe = siweValidator.parse(request.message).getOrNull()
            if (parsedSiwe != null) {
                call.attachPreAuthWallet(parsedSiwe.canonicalAddress)
            }
            call.enforcePreAuthRateLimit(rateLimiter)
            if (parsedSiwe == null) {
                throw InvalidRequestError("Invalid SIWE message format")
            }
            call.respond(withUpstreamTimeout { authService.verify(request) })
        }

        post("/refresh-token") {
            val request = call.receive<RefreshRequest>()
            call.enforceRefreshRateLimit(rateLimiter, request.refreshToken)
            call.respond(
                withUpstreamTimeout {
                    authService.rotateRefreshToken(
                        rawToken = request.refreshToken,
                        deviceFingerprint = call.request.headers["X-Device-Fingerprint"],
                    )
                },
            )
        }

        authenticate("session-auth") {
            post("/firebase-token") {
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                call.respond(
                    FirebaseTokenResponse(
                        firebaseToken = withUpstreamTimeout {
                            authService.mintFirebaseToken(
                                walletAddress = principal.walletAddress,
                                sessionId = principal.sessionId,
                            )
                        },
                    ),
                )
            }

            post("/revoke-session") {
                val principal = requireNotNull(call.principal<WalletPrincipal>())
                authService.revokeSession(principal.sessionId)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private suspend fun <T> withUpstreamTimeout(block: suspend () -> T): T =
    try {
        withTimeout(10_000L) { block() }
    } catch (_: TimeoutCancellationException) {
        throw UpstreamTimeoutError()
    }
