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
import com.letapay.app.core.model.PaginatedRequest
import com.letapay.app.core.model.blockchain.WalletAddress
import com.letapay.backend.config.AppConfig
import com.letapay.backend.config.RuntimeEnvironment
import com.letapay.backend.db.DeviceTokens
import com.letapay.backend.db.Nonces
import com.letapay.backend.db.Sessions
import com.letapay.backend.db.StakingPositions
import com.letapay.backend.db.Transactions
import com.letapay.backend.error.InvalidRequestError
import com.letapay.backend.error.InvalidWalletSignatureError
import com.letapay.backend.error.NonceAlreadyUsedError
import com.letapay.backend.model.auth.VerifyRequest
import com.letapay.backend.plugins.RequestStartedKey
import com.letapay.backend.plugins.configureSerialization
import com.letapay.backend.plugins.configureStatusPages
import com.letapay.backend.routes.configureAuthRoutes
import com.letapay.backend.security.DevJwtKeyProvider
import com.letapay.backend.security.JwtTokenService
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
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import org.web3j.crypto.Credentials
import org.web3j.crypto.Keys
import org.web3j.crypto.Sign
import java.nio.charset.StandardCharsets
import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SiweWalletCanonicalizationTest {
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
    private val recordedFirebaseClaims = mutableListOf<Pair<String, String>>()
    private val firebaseTokenService = object : FirebaseTokenService {
        override fun createCustomToken(walletAddress: String, sessionId: String): String {
            recordedFirebaseClaims += walletAddress to sessionId
            return "firebase-token-$walletAddress-$sessionId"
        }
    }
    private val authService = DefaultAuthService(config, jwtTokenService, firebaseTokenService)

    @BeforeTest
    fun setupDb() {
        recordedFirebaseClaims.clear()
        TransactionManager.defaultDatabase = testDb
        transaction(testDb) {
            SchemaUtils.create(Nonces, Sessions, Transactions, DeviceTokens, StakingPositions)
            DeviceTokens.deleteAll()
            Transactions.deleteAll()
            StakingPositions.deleteAll()
            Sessions.deleteAll()
            Nonces.deleteAll()
        }
    }

    @Test
    fun `wallet address validation accepts valid hex variants and rejects malformed inputs`() {
        val lower = "0x742d35cc6634c0532925a3b844bc454e4438f44e"
        val upper = "0x742D35CC6634C0532925A3B844BC454E4438F44E"
        val mixed = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"

        assertEquals(lower, WalletAddress.normalize(lower))
        assertEquals(lower, WalletAddress.normalize(upper))
        assertEquals(lower, WalletAddress.normalize(mixed))

        val invalidInputs = listOf(
            "",
            "0x",
            "742d35cc6634c0532925a3b844bc454e4438f44e",
            "0x742d35cc",
            "0x742d35cc6634c0532925a3b844bc454e4438f44e00",
            "0x742d35cc6634c0532925a3b844bc454e4438f44g",
            " 0x742d35cc6634c0532925a3b844bc454e4438f44e",
        )
        invalidInputs.forEach { bad ->
            assertNull(WalletAddress.normalizeOrNull(bad), "Expected null for $bad")
        }
    }

    @Test
    fun `nonce requested in lowercase verifies with checksummed SIWE message and propagates canonical identity`() =
        kotlinx.coroutines.runBlocking {
            val lowerAddress = WALLET_A.address.lowercase()
            val checksumAddress = Keys.toChecksumAddress(WALLET_A.address)
            val generated = authService.generateNonce(lowerAddress)
            val message = buildSiweMessage(checksumAddress, generated.nonce)

            val tokens = authService.verify(
                VerifyRequest(
                    walletAddress = checksumAddress,
                    message = message,
                    signature = sign(message, WALLET_A),
                ),
            )

            val decoded = jwtTokenService.verifier.verify(tokens.sessionToken)
            assertEquals(lowerAddress, decoded.subject)
            assertEquals(lowerAddress, recordedFirebaseClaims.single().first)

            val storedWallet = transaction {
                Sessions.selectAll().single()[Sessions.walletAddress]
            }
            assertEquals(lowerAddress, storedWallet)
        }

    @Test
    fun `nonce requested in checksummed case verifies with lowercase SIWE message`() = kotlinx.coroutines.runBlocking {
        val lowerAddress = WALLET_A.address.lowercase()
        val checksumAddress = Keys.toChecksumAddress(WALLET_A.address)
        val generated = authService.generateNonce(checksumAddress)
        val message = buildSiweMessage(lowerAddress, generated.nonce)

        val tokens = authService.verify(
            VerifyRequest(
                walletAddress = lowerAddress,
                message = message,
                signature = sign(message, WALLET_A),
            ),
        )

        assertEquals(lowerAddress, jwtTokenService.verifier.verify(tokens.sessionToken).subject)
    }

    @Test
    fun `verify rejects mismatched request walletAddress different wallet signature and replay`() =
        kotlinx.coroutines.runBlocking {
            val lowerA = WALLET_A.address.lowercase()
            val lowerB = WALLET_B.address.lowercase()
            val nonce = authService.generateNonce(lowerA).nonce

            val messageA = buildSiweMessage(Keys.toChecksumAddress(WALLET_A.address), nonce)
            assertFailsWith<InvalidRequestError> {
                authService.verify(
                    VerifyRequest(
                        walletAddress = lowerB,
                        message = messageA,
                        signature = sign(messageA, WALLET_A),
                    ),
                )
            }

            val messageB = buildSiweMessage(lowerB, nonce)
            assertFailsWith<NonceAlreadyUsedError> {
                authService.verify(
                    VerifyRequest(
                        walletAddress = lowerB,
                        message = messageB,
                        signature = sign(messageB, WALLET_B),
                    ),
                )
            }

            assertFailsWith<InvalidWalletSignatureError> {
                authService.verify(
                    VerifyRequest(
                        walletAddress = lowerA,
                        message = messageA,
                        signature = sign(messageA, WALLET_B),
                    ),
                )
            }

            authService.verify(
                VerifyRequest(
                    walletAddress = lowerA,
                    message = messageA,
                    signature = sign(messageA, WALLET_A),
                ),
            )

            assertFailsWith<NonceAlreadyUsedError> {
                authService.verify(
                    VerifyRequest(
                        walletAddress = lowerA,
                        message = messageA,
                        signature = sign(messageA, WALLET_A),
                    ),
                )
            }
            Unit
        }

    @Test
    fun `wallet-scoped services normalize case variants and isolate different wallets`() =
        kotlinx.coroutines.runBlocking {
            val lowerA = WALLET_A.address.lowercase()
            val upperA = "0x" + WALLET_A.address.removePrefix("0x").uppercase()
            val lowerB = WALLET_B.address.lowercase()

            val deviceTokenService = DatabaseDeviceTokenService()
            deviceTokenService.upsert(upperA, "fcm-token-a", "ANDROID")
            assertEquals(1, deviceTokenService.activeTokens(lowerA).size)
            assertEquals(0, deviceTokenService.activeTokens(lowerB).size)

            transaction {
                Transactions.insert {
                    it[txHash] = "0x" + "1".repeat(64)
                    it[walletAddress] = lowerA
                    it[toAddress] = lowerB
                    it[status] = "confirmed"
                    it[signedTx] = "0x1234"
                    it[createdAt] = System.currentTimeMillis()
                }
            }
            val txService = DatabaseTransactionService()
            assertEquals(1, txService.history(upperA, PaginatedRequest(20, 0)).total)
            assertEquals(0, txService.history(lowerB, PaginatedRequest(20, 0)).total)
        }

    @Test
    fun `pre-auth rate limiter derives wallet bucket from SIWE message and ignores spoofed request walletAddress`() =
        testApplication {
            val observedKeys = mutableListOf<String>()
            val recordingLimiter = RateLimiterService(
                rateLimiter = object : RateLimiter {
                    override suspend fun isAllowed(key: String, maxRequests: Int, windowSeconds: Long): Boolean {
                        observedKeys += key
                        return true
                    }

                    override suspend fun reset(key: String) = Unit
                },
            )

            application {
                install(Koin) {
                    modules(
                        module {
                            single<AuthService> { authService }
                            single<RateLimiterService> { recordingLimiter }
                            single { jwtTokenService }
                        },
                    )
                }
                install(Authentication) {
                    jwt("session-auth") {
                        verifier(jwtTokenService.verifier)
                        validate { null }
                    }
                }
                configureSerialization()
                configureStatusPages()
                intercept(ApplicationCallPipeline.Plugins) {
                    call.attributes.put(RequestStartedKey, System.currentTimeMillis())
                }
                routing {
                    configureAuthRoutes()
                }
            }

            val lowerA = WALLET_A.address.lowercase()
            val checksumA = Keys.toChecksumAddress(WALLET_A.address)
            val victimB = WALLET_B.address.lowercase()

            val nonceResp = client.post("/auth/request-nonce") {
                contentType(ContentType.Application.Json)
                setBody("""{"walletAddress":"$checksumA"}""")
            }
            assertEquals(HttpStatusCode.OK, nonceResp.status)
            val nonce = Regex(""""nonce":"([^"]+)"""").find(nonceResp.bodyAsText())!!.groupValues[1]

            val siweA = buildSiweMessage(checksumA, nonce)
            val mismatchedResp = client.post("/auth/verify-signature") {
                contentType(ContentType.Application.Json)
                val payload = """{"walletAddress":"$victimB","message":${siweA.asJsonString()},""" +
                    """"signature":"${sign(siweA, WALLET_A)}"}"""
                setBody(payload)
            }
            assertEquals(HttpStatusCode.BadRequest, mismatchedResp.status)

            val malformedResp = client.post("/auth/verify-signature") {
                contentType(ContentType.Application.Json)
                setBody("""{"walletAddress":"$victimB","message":"not a siwe message","signature":"0x1234"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, malformedResp.status)

            assertTrue(observedKeys.contains("preauth:wallet:$lowerA"))
            assertTrue(observedKeys.contains("preauth:wallet:unknown-wallet"))
            assertTrue(observedKeys.none { it == "preauth:wallet:$victimB" })
            assertTrue(observedKeys.any { it.startsWith("preauth:ip:") })
        }

    private fun sign(message: String, credentials: Credentials): String {
        val signature = Sign.signPrefixedMessage(
            message.toByteArray(StandardCharsets.UTF_8),
            credentials.ecKeyPair,
        )
        return buildString {
            append("0x")
            append(signature.r.joinToString("") { "%02x".format(it.toInt() and 0xff) })
            append(signature.s.joinToString("") { "%02x".format(it.toInt() and 0xff) })
            append("%02x".format(signature.v.first().toInt() and 0xff))
        }
    }

    private fun String.asJsonString(): String =
        "\"" + replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun buildSiweMessage(walletAddress: String, nonce: String): String {
        val issuedAt = Instant.now()
        val expirationTime = issuedAt.plusSeconds(5 * 60)
        return """
            letapay.app wants you to sign in with your Ethereum account:
            $walletAddress

            Sign in to Leta Pay

            URI: https://letapay.app
            Version: 1
            Chain ID: 1
            Nonce: $nonce
            Issued At: $issuedAt
            Expiration Time: $expirationTime
        """.trimIndent()
    }

    companion object {
        private val testDb: Database by lazy {
            Database.connect(
                url = "jdbc:h2:mem:siwe-canon-shared;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                driver = "org.h2.Driver",
                user = "sa",
                password = "",
            )
        }
        private val WALLET_A =
            Credentials.create("0x4c0883a69102937d6231471b5dbb6204fe512961708279da7af81c33a9ad2e16")
        private val WALLET_B =
            Credentials.create("0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d")
    }
}
