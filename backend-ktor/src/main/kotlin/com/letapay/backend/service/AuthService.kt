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

import com.letapay.app.core.domain.SiweConfig
import com.letapay.app.core.domain.SiweMessageValidator
import com.letapay.app.core.model.blockchain.WalletAddress
import com.letapay.backend.config.AppConfig
import com.letapay.backend.db.Nonces
import com.letapay.backend.db.Sessions
import com.letapay.backend.error.InvalidRefreshTokenError
import com.letapay.backend.error.InvalidRequestError
import com.letapay.backend.error.InvalidWalletSignatureError
import com.letapay.backend.error.NonceAlreadyUsedError
import com.letapay.backend.error.NonceExpiredError
import com.letapay.backend.error.NonceMissingError
import com.letapay.backend.error.RefreshTokenExpiredError
import com.letapay.backend.error.TokenFamilyRevokedError
import com.letapay.backend.error.UpstreamTimeoutError
import com.letapay.backend.model.auth.AuthTokens
import com.letapay.backend.model.auth.GeneratedNonce
import com.letapay.backend.model.auth.VerifyRequest
import com.letapay.backend.security.JwtTokenService
import de.mkammerer.argon2.Argon2Factory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update
import org.web3j.crypto.Hash
import org.web3j.crypto.Keys
import org.web3j.crypto.Sign
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

interface AuthService {
    suspend fun generateNonce(walletAddress: String): GeneratedNonce

    suspend fun verify(request: VerifyRequest): AuthTokens

    suspend fun rotateRefreshToken(rawToken: String, deviceFingerprint: String?): AuthTokens

    suspend fun mintFirebaseToken(walletAddress: String, sessionId: String): String

    suspend fun revokeSession(sessionId: String)
}

class DefaultAuthService(
    private val config: AppConfig,
    private val jwtTokenService: JwtTokenService,
    private val firebaseTokenService: FirebaseTokenService,
) : AuthService {
    private val siweValidator = SiweMessageValidator()
    private val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)
    private suspend fun <T> db(block: suspend () -> T): T = newSuspendedTransaction(Dispatchers.IO) { block() }

    override suspend fun generateNonce(walletAddress: String): GeneratedNonce {
        val canonicalWallet = WalletAddress.normalizeOrNull(walletAddress)
            ?: throw InvalidRequestError("Invalid wallet address.")
        val nonce = UUID.randomUUID().toString()
        val expiresAt = System.currentTimeMillis() + FIVE_MINUTES_MS

        db {
            // Fix: persist nonce expiry with a nullable usedAt flag so replay checks have durable state.
            Nonces.insert {
                it[Nonces.nonce] = nonce
                it[Nonces.walletAddress] = canonicalWallet
                it[Nonces.expiresAt] = expiresAt
                it[usedAt] = null
            }
        }

        return GeneratedNonce(nonce = nonce, expiresAt = expiresAt)
    }

    override suspend fun verify(request: VerifyRequest): AuthTokens {
        val canonicalRequestWallet = WalletAddress.normalizeOrNull(request.walletAddress)
            ?: throw InvalidRequestError("Invalid wallet address.")
        val parsedMessage = siweValidator.parse(request.message).getOrNull()
            ?: throw InvalidRequestError("Invalid SIWE message format")
        val canonicalSiweWallet = parsedMessage.canonicalAddress
        if (canonicalRequestWallet != canonicalSiweWallet) {
            throw InvalidRequestError("Wallet address does not match signed SIWE message.")
        }
        val nonce = parsedMessage.nonce
        val now = System.currentTimeMillis()

        db {
            val nonceRow = Nonces.selectAll().where { Nonces.nonce eq nonce }.singleOrNull()
                ?: throw NonceMissingError()

            if (nonceRow[Nonces.expiresAt] <= now) {
                throw NonceExpiredError()
            }

            siweValidator.validate(
                message = parsedMessage,
                expectedNonce = nonceRow[Nonces.nonce],
                config = SiweConfig(
                    appDomain = config.appDomain,
                    appOrigin = config.appOrigin,
                ),
            ).getOrElse { throw InvalidRequestError(it.message ?: "invalid_siwe") }

            // Fix: atomically consume the nonce inside the transaction before token issuance so replays lose the race.
            val updatedRows = Nonces.update({
                (Nonces.nonce eq nonce) and
                    (Nonces.walletAddress eq canonicalSiweWallet) and
                    (Nonces.usedAt.isNull())
            }) {
                it[usedAt] = now
            }
            if (updatedRows != 1) {
                throw NonceAlreadyUsedError()
            }

            if (!verifySignature(canonicalSiweWallet, request.message, request.signature)) {
                throw InvalidWalletSignatureError()
            }
        }

        return issueTokens(
            walletAddress = canonicalSiweWallet,
            familyId = UUID.randomUUID().toString(),
            deviceFingerprint = null,
        )
    }

    override suspend fun rotateRefreshToken(rawToken: String, deviceFingerprint: String?): AuthTokens {
        val (selector, rawSecret) = parseRefreshToken(rawToken)

        // Step 1: Short read transaction to load candidate metadata without holding a DB connection during Argon2id.
        val candidate = db {
            Sessions.selectAll()
                .where { Sessions.refreshTokenSelector eq selector }
                .singleOrNull()
                ?.let { row ->
                    CandidateRefreshSession(
                        sessionId = row[Sessions.id],
                        walletAddress = row[Sessions.walletAddress],
                        familyId = row[Sessions.familyId],
                        refreshTokenHash = row[Sessions.refreshTokenHash],
                        deviceFingerprint = row[Sessions.deviceFingerprint],
                        expiresAt = row[Sessions.expiresAt],
                        revokedAt = row[Sessions.revokedAt],
                    )
                }
        } ?: throw InvalidRefreshTokenError()

        // Step 2: Run CPU/memory-heavy Argon2id verification and new token hashing outside any DB transaction.
        val verifiedAndPrepared = withContext(Dispatchers.Default) {
            if (!verifyRefreshToken(rawSecret, candidate.refreshTokenHash)) {
                throw InvalidRefreshTokenError()
            }

            val newSessionId = UUID.randomUUID().toString()
            val newRefreshSelector = UUID.randomUUID().toString()
            val newRefreshSecret = UUID.randomUUID().toString()
            val newRefreshToken = "$newRefreshSelector:$newRefreshSecret"
            val sessionExpiresAt = Instant.now().plus(30, ChronoUnit.MINUTES)
            val refreshExpiresAt = System.currentTimeMillis() + SEVEN_DAYS_MS
            val newSessionToken = jwtTokenService.mintSessionToken(
                candidate.walletAddress,
                newSessionId,
                sessionExpiresAt,
            )
            val newRefreshHash = hashRefreshToken(newRefreshSecret)

            PreparedRotation(
                sessionId = newSessionId,
                refreshSelector = newRefreshSelector,
                refreshToken = newRefreshToken,
                refreshHash = newRefreshHash,
                sessionToken = newSessionToken,
                sessionExpiresAt = sessionExpiresAt.toEpochMilli(),
                refreshExpiresAt = refreshExpiresAt,
                resolvedDeviceFingerprint = deviceFingerprint ?: candidate.deviceFingerprint,
            )
        }

        // Step 3: Short atomic CAS write transaction; concurrent reuse triggers family-wide revocation.
        val provisionalTokens = db {
            val now = System.currentTimeMillis()
            val familyHasRevokedRow = Sessions.selectAll()
                .where { (Sessions.familyId eq candidate.familyId) and Sessions.revokedAt.isNotNull() }
                .any()
            if (familyHasRevokedRow) {
                revokeFamily(candidate.familyId, now)
                return@db null
            }

            if (candidate.expiresAt <= now) {
                throw RefreshTokenExpiredError()
            }

            val revokedCount = Sessions.update({
                (Sessions.id eq candidate.sessionId) and Sessions.revokedAt.isNull()
            }) {
                it[revokedAt] = now
            }
            if (revokedCount != 1) {
                revokeFamily(candidate.familyId, now)
                return@db null
            }

            Sessions.insert {
                it[id] = verifiedAndPrepared.sessionId
                it[walletAddress] = candidate.walletAddress
                it[refreshTokenSelector] = verifiedAndPrepared.refreshSelector
                it[refreshTokenHash] = verifiedAndPrepared.refreshHash
                it[familyId] = candidate.familyId
                it[Sessions.deviceFingerprint] = verifiedAndPrepared.resolvedDeviceFingerprint
                it[expiresAt] = verifiedAndPrepared.refreshExpiresAt
                it[revokedAt] = null
            }

            ProvisionalTokens(
                walletAddress = candidate.walletAddress,
                sessionId = verifiedAndPrepared.sessionId,
                sessionToken = verifiedAndPrepared.sessionToken,
                refreshToken = verifiedAndPrepared.refreshToken,
                expiresAt = verifiedAndPrepared.sessionExpiresAt,
            )
        } ?: throw TokenFamilyRevokedError()

        val firebaseToken = mintFirebaseToken(
            walletAddress = provisionalTokens.walletAddress,
            sessionId = provisionalTokens.sessionId,
        )
        return AuthTokens(
            sessionToken = provisionalTokens.sessionToken,
            refreshToken = provisionalTokens.refreshToken,
            firebaseToken = firebaseToken,
            expiresAt = provisionalTokens.expiresAt,
        )
    }

    override suspend fun mintFirebaseToken(walletAddress: String, sessionId: String): String =
        try {
            firebaseTokenService.createCustomToken(walletAddress, sessionId)
        } catch (_: TimeoutCancellationException) {
            throw UpstreamTimeoutError()
        }

    override suspend fun revokeSession(sessionId: String) {
        val now = System.currentTimeMillis()
        db {
            Sessions.update({ Sessions.id eq sessionId }) {
                it[revokedAt] = now
            }
        }
    }

    private suspend fun issueTokens(
        walletAddress: String,
        familyId: String,
        deviceFingerprint: String?,
    ): AuthTokens {
        val sessionId = UUID.randomUUID().toString()
        val refreshSelector = UUID.randomUUID().toString()
        val refreshSecret = UUID.randomUUID().toString()
        val refreshToken = "$refreshSelector:$refreshSecret"
        val sessionExpiresAt = Instant.now().plus(30, ChronoUnit.MINUTES)
        val refreshExpiresAt = System.currentTimeMillis() + SEVEN_DAYS_MS
        val sessionToken = jwtTokenService.mintSessionToken(walletAddress, sessionId, sessionExpiresAt)
        val firebaseToken = mintFirebaseToken(walletAddress, sessionId)
        val refreshHash = hashRefreshToken(refreshSecret)

        db {
            Sessions.insert {
                it[id] = sessionId
                it[Sessions.walletAddress] = walletAddress
                it[refreshTokenSelector] = refreshSelector
                it[refreshTokenHash] = refreshHash
                it[Sessions.familyId] = familyId
                it[Sessions.deviceFingerprint] = deviceFingerprint
                it[expiresAt] = refreshExpiresAt
                it[revokedAt] = null
            }
        }

        return AuthTokens(
            sessionToken = sessionToken,
            refreshToken = refreshToken,
            firebaseToken = firebaseToken,
            expiresAt = sessionExpiresAt.toEpochMilli(),
        )
    }

    private fun revokeFamily(familyId: String, revokedAt: Long) {
        // Fix: revoke the full family in one guarded statement so only still-live rows are touched on reuse detection.
        Sessions.update({ (Sessions.familyId eq familyId) and Sessions.revokedAt.isNull() }) {
            it[Sessions.revokedAt] = revokedAt
        }
    }

    private fun hashRefreshToken(rawToken: String): String =
        // Fix: hash refresh tokens as Argon2id PHC strings using the configured pepper and phase-spec work factors.
        argon2.hash(3, 65536, 4, "$rawToken${config.refreshTokenPepper}")

    private fun verifyRefreshToken(rawToken: String, hash: String): Boolean =
        argon2.verify(hash, "$rawToken${config.refreshTokenPepper}")

    private fun verifySignature(walletAddress: String, message: String, signature: String): Boolean {
        val hex = signature.removePrefix("0x")
        if (hex.length != 130) {
            return false
        }

        return try {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }
            val prefixed = "\u0019Ethereum Signed Message:\n${message.length}$message"
            val msgHash = Hash.sha3(prefixed.toByteArray(StandardCharsets.UTF_8))
            val signatureData = Sign.SignatureData(
                bytes[64],
                bytes.subList(0, 32).toByteArray(),
                bytes.subList(32, 64).toByteArray(),
            )
            val recoveredKey = Sign.signedMessageHashToKey(msgHash, signatureData)
            val recoveredAddress = Keys.toChecksumAddress(Keys.getAddress(recoveredKey)).lowercase()
            val expectedCanonical = WalletAddress.normalizeOrNull(walletAddress) ?: return false

            recoveredAddress == expectedCanonical
        } catch (_: Exception) {
            false
        }
    }

    private fun parseRefreshToken(token: String): Pair<String, String> {
        val parts = token.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw InvalidRefreshTokenError()
        }
        return parts[0] to parts[1]
    }

    companion object {
        private const val FIVE_MINUTES_MS = 5 * 60 * 1000L
        private const val SEVEN_DAYS_MS = 7 * 24 * 60 * 60 * 1000L
    }
}

private data class CandidateRefreshSession(
    val sessionId: String,
    val walletAddress: String,
    val familyId: String,
    val refreshTokenHash: String,
    val deviceFingerprint: String?,
    val expiresAt: Long,
    val revokedAt: Long?,
)

private data class PreparedRotation(
    val sessionId: String,
    val refreshSelector: String,
    val refreshToken: String,
    val refreshHash: String,
    val sessionToken: String,
    val sessionExpiresAt: Long,
    val refreshExpiresAt: Long,
    val resolvedDeviceFingerprint: String?,
)

private data class ProvisionalTokens(
    val walletAddress: String,
    val sessionId: String,
    val sessionToken: String,
    val refreshToken: String,
    val expiresAt: Long,
)
