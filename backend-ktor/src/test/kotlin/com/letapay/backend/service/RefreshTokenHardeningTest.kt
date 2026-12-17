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

import com.letapay.app.core.domain.RateLimiter
import com.letapay.backend.config.AppConfig
import com.letapay.backend.config.RuntimeEnvironment
import com.letapay.backend.db.Nonces
import com.letapay.backend.db.Sessions
import com.letapay.backend.error.InvalidRefreshTokenError
import com.letapay.backend.error.RateLimiterUnavailableError
import com.letapay.backend.error.RefreshTokenExpiredError
import com.letapay.backend.error.TokenFamilyRevokedError
import com.letapay.backend.plugins.RequestStartedKey
import com.letapay.backend.plugins.configureSerialization
import com.letapay.backend.plugins.configureStatusPages
import com.letapay.backend.routes.configureAuthRoutes
import com.letapay.backend.security.DevJwtKeyProvider
import com.letapay.backend.security.JwtTokenService
import de.mkammerer.argon2.Argon2Factory
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RefreshTokenHardeningTest {
    private val config = AppConfig(
        environment = RuntimeEnvironment.DEVELOPMENT,
        jwtIssuer = "leta-pay-backend",
        jwtAudience = "leta-pay-clients",
        jwtSecret = "dev-jwt-secret-change-me-0123456789",
        refreshTokenPepper = "dev-refresh-pepper-change-me",
        parseModel = "gpt-4o-mini",
        planModel = "gpt-4o",
        chatModel = "gpt-4o-mini",
        agentKitSidecarUrl = "http://127.0.0.1:3100",
        hasExplicitAgentKitSidecarUrl = false,
        sidecarSecret = "dev-sidecar-secret",
        jwtPrivateKey = null,
        jwtPublicKey = null,
        appDomain = "letapay.app",
        appOrigin = "https://letapay.app",
        redisUrl = "",
        databaseUrl = null,
        dbMinPoolSize = 1,
        dbMaxPoolSize = 4,
        dbConnectionTimeoutMs = 5_000L,
        maxTransactionValueEth = null,
    )
    private val jwtTokenService = JwtTokenService(config, DevJwtKeyProvider())
    private val firebaseTokenService = object : FirebaseTokenService {
        override fun createCustomToken(walletAddress: String, sessionId: String): String = "firebase-token-$sessionId"
    }
    private val authService = DefaultAuthService(config, jwtTokenService, firebaseTokenService)
    private val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)

    @BeforeTest
    fun setupDb() {
        Database.connect(
            url = "jdbc:h2:mem:refresh-test-${UUID.randomUUID()};" +
                "MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
            driver = "org.h2.Driver",
            user = "sa",
            password = "",
        )
        transaction {
            SchemaUtils.create(Nonces, Sessions)
        }
    }

    @Test
    fun `refresh-token route enforces fail-closed rate limit before invoking AuthService`() = testApplication {
        val observedKeys = mutableListOf<String>()
        var authServiceCalls = 0
        val recordingLimiter = object : RateLimiter {
            private val delegate = InMemoryRateLimiter()
            override suspend fun isAllowed(key: String, maxRequests: Int, windowSeconds: Long): Boolean {
                observedKeys += key
                return delegate.isAllowed(key, maxRequests, windowSeconds)
            }

            override suspend fun reset(key: String) = delegate.reset(key)
        }
        val spyAuthService = object : AuthService {
            override suspend fun generateNonce(walletAddress: String) = error("unused")
            override suspend fun verify(request: com.letapay.backend.model.auth.VerifyRequest) = error("unused")
            override suspend fun mintFirebaseToken(walletAddress: String, sessionId: String) = error("unused")
            override suspend fun revokeSession(sessionId: String) = error("unused")
            override suspend fun rotateRefreshToken(rawToken: String, deviceFingerprint: String?) =
                throw InvalidRefreshTokenError().also { authServiceCalls += 1 }
        }

        application {
            intercept(ApplicationCallPipeline.Plugins) {
                call.attributes.put(RequestStartedKey, System.currentTimeMillis())
            }
            configureSerialization()
            configureStatusPages()
            install(Authentication) {
                jwt("session-auth") {
                    verifier(jwtTokenService.verifier)
                    validate { null }
                }
            }
            install(Koin) {
                modules(
                    module {
                        single { config }
                        single<AuthService> { spyAuthService }
                        single { RateLimiterService(recordingLimiter) }
                        single { jwtTokenService }
                    },
                )
            }
            routing { configureAuthRoutes() }
        }

        val secret = "super-secret-value-never-log"
        val rawToken = "selector-123:$secret"

        repeat(10) {
            val res = client.post("/auth/refresh-token") {
                contentType(ContentType.Application.Json)
                setBody("""{"refreshToken":"$rawToken"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, res.status)
        }
        assertEquals(10, authServiceCalls)

        val limited = client.post("/auth/refresh-token") {
            contentType(ContentType.Application.Json)
            setBody("""{"refreshToken":"$rawToken"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue(limited.bodyAsText().contains("RATE_LIMIT_EXCEEDED"))
        // Rate limiter blocked the 11th request before AuthService (Argon2id) was invoked.
        assertEquals(10, authServiceCalls)
        assertTrue(observedKeys.none { it.contains(secret) })
        assertTrue(observedKeys.none { it.contains("selector-123") })
    }

    @Test
    fun `refresh-token route fails closed with 503 when Redis rate limiter fails`() = testApplication {
        var authServiceCalls = 0
        val failingLimiter = object : RateLimiter {
            override suspend fun isAllowed(key: String, maxRequests: Int, windowSeconds: Long): Boolean {
                error("Redis connection lost")
            }

            override suspend fun reset(key: String) {}
        }
        val spyAuthService = object : AuthService {
            override suspend fun generateNonce(walletAddress: String) = error("unused")
            override suspend fun verify(request: com.letapay.backend.model.auth.VerifyRequest) = error("unused")
            override suspend fun mintFirebaseToken(walletAddress: String, sessionId: String) = error("unused")
            override suspend fun revokeSession(sessionId: String) = error("unused")
            override suspend fun rotateRefreshToken(rawToken: String, deviceFingerprint: String?) =
                throw InvalidRefreshTokenError().also { authServiceCalls += 1 }
        }

        application {
            intercept(ApplicationCallPipeline.Plugins) {
                call.attributes.put(RequestStartedKey, System.currentTimeMillis())
            }
            configureSerialization()
            configureStatusPages()
            install(Authentication) {
                jwt("session-auth") {
                    verifier(jwtTokenService.verifier)
                    validate { null }
                }
            }
            install(Koin) {
                modules(
                    module {
                        single { config }
                        single<AuthService> { spyAuthService }
                        single { RateLimiterService(failingLimiter) }
                        single { jwtTokenService }
                    },
                )
            }
            routing { configureAuthRoutes() }
        }

        val response = client.post("/auth/refresh-token") {
            contentType(ContentType.Application.Json)
            setBody("""{"refreshToken":"sel:sec"}""")
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("RATE_LIMITER_UNAVAILABLE"))
        assertEquals(0, authServiceCalls)
    }

    @Test
    fun `enforceFailClosed rejects on limiter timeout`() = runBlocking {
        val slowLimiter = object : RateLimiter {
            override suspend fun isAllowed(key: String, maxRequests: Int, windowSeconds: Long): Boolean {
                delay(500L)
                return true
            }

            override suspend fun reset(key: String) {}
        }
        val service = RateLimiterService(slowLimiter)
        assertFailsWith<RateLimiterUnavailableError> {
            service.enforceFailClosed("k", limit = 5, windowMs = 60_000L, timeoutMs = 50L)
        }
        Unit
    }

    @Test
    fun `sequential refresh rotations work and reuse revokes family`(): Unit = runBlocking {
        val walletA = "0x1111111111111111111111111111111111111111"
        val walletB = "0x2222222222222222222222222222222222222222"
        val familyA = UUID.randomUUID().toString()
        val familyB = UUID.randomUUID().toString()
        val tokenA = seedSession(walletA, familyA, expiresAt = System.currentTimeMillis() + 60_000L)
        val tokenB = seedSession(walletB, familyB, expiresAt = System.currentTimeMillis() + 60_000L)
        val expiredToken = seedSession(
            walletA,
            UUID.randomUUID().toString(),
            expiresAt = System.currentTimeMillis() - 1_000L,
        )

        // Invalid secret fails without mutating familyA
        assertFailsWith<InvalidRefreshTokenError> {
            authService.rotateRefreshToken("${tokenA.substringBefore(":")}:wrong-secret", null)
        }

        // Expired token fails
        assertFailsWith<RefreshTokenExpiredError> {
            authService.rotateRefreshToken(expiredToken, null)
        }

        // Multiple ordinary rotations must remain usable even though ancestors are revoked.
        val rotated = authService.rotateRefreshToken(tokenA, "fp-1")
        assertFalse(rotated.refreshToken == tokenA)
        val rotatedAgain = authService.rotateRefreshToken(rotated.refreshToken, null)
        assertFalse(rotatedAgain.refreshToken == rotated.refreshToken)

        // Reuse of original tokenA revokes familyA
        assertFailsWith<TokenFamilyRevokedError> {
            authService.rotateRefreshToken(tokenA, null)
        }
        assertFailsWith<TokenFamilyRevokedError> {
            authService.rotateRefreshToken(rotatedAgain.refreshToken, null)
        }

        // Cross-wallet isolation: walletB's familyB remains valid
        val rotatedB = authService.rotateRefreshToken(tokenB, null)
        assertNotNull(rotatedB.sessionToken)
        Unit
    }

    @Test
    fun `concurrent refresh attempts against same token allow at most one winner and revoke family on race`() =
        runBlocking {
            val wallet = "0x3333333333333333333333333333333333333333"
            val familyId = UUID.randomUUID().toString()
            val token = seedSession(wallet, familyId, expiresAt = System.currentTimeMillis() + 60_000L)

            val results = listOf(
                async { runCatching { authService.rotateRefreshToken(token, null) } },
                async { runCatching { authService.rotateRefreshToken(token, null) } },
            ).awaitAll()

            val successes = results.count { it.isSuccess }
            val failures = results.mapNotNull { it.exceptionOrNull() }

            assertEquals(1, successes, "Expected 1 winner, got failures=$failures")
            assertEquals(1, failures.size)
            assertTrue(failures.single() is TokenFamilyRevokedError)

            // Because the losing concurrent call detected reuse, the entire family is revoked atomically.
            val activeRows = transaction {
                Sessions.selectAll()
                    .where { Sessions.familyId eq familyId }
                    .count { it[Sessions.revokedAt] == null }
            }
            assertEquals(0, activeRows)
        }

    private fun seedSession(walletAddress: String, familyId: String, expiresAt: Long): String {
        val selector = UUID.randomUUID().toString()
        val secret = UUID.randomUUID().toString()
        val hash = argon2.hash(3, 65536, 4, "$secret${config.refreshTokenPepper}")
        transaction {
            Sessions.insert {
                it[id] = UUID.randomUUID().toString()
                it[Sessions.walletAddress] = walletAddress
                it[refreshTokenSelector] = selector
                it[refreshTokenHash] = hash
                it[Sessions.familyId] = familyId
                it[deviceFingerprint] = null
                it[Sessions.expiresAt] = expiresAt
                it[revokedAt] = null
            }
        }
        return "$selector:$secret"
    }
}
