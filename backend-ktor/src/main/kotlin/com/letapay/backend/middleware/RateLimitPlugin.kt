/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.middleware

import com.letapay.app.core.model.blockchain.WalletAddress
import com.letapay.backend.service.RateLimiterService
import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private val preAuthWalletAddressKey = AttributeKey<String>("preAuthWalletAddress")

fun ApplicationCall.attachPreAuthWallet(walletAddress: String) {
    attributes.put(
        preAuthWalletAddressKey,
        WalletAddress.normalizeOrNull(walletAddress) ?: walletAddress.lowercase(),
    )
}

suspend fun ApplicationCall.enforcePreAuthRateLimit(rateLimiter: RateLimiterService) {
    val ip = request.local.remoteHost
        .trim()
        .ifBlank { "unknown-ip" }
    val wallet = attributes.getOrNull(preAuthWalletAddressKey) ?: "unknown-wallet"
    rateLimiter.enforce("preauth:ip:$ip", limit = 30, windowMs = 60_000)
    rateLimiter.enforce("preauth:wallet:$wallet", limit = 10, windowMs = 60_000)
}

/**
 * Fail-closed rate limit for refresh-token rotation (20/min per IP, 10/min per hashed selector).
 * Hashes the token selector so raw token material never appears in Redis keys or logs.
 */
suspend fun ApplicationCall.enforceRefreshRateLimit(
    rateLimiter: RateLimiterService,
    rawRefreshToken: String,
) {
    val ip = request.local.remoteHost
        .trim()
        .ifBlank { "unknown-ip" }
    val selectorPart = rawRefreshToken.substringBefore(":", missingDelimiterValue = "")
        .trim()
        .ifBlank { "malformed" }
    val selectorDigest = sha256HexPrefix(selectorPart)

    rateLimiter.enforceFailClosed("preauth:refresh:ip:$ip", limit = 20, windowMs = 60_000)
    rateLimiter.enforceFailClosed("preauth:refresh:token:$selectorDigest", limit = 10, windowMs = 60_000)
}

suspend fun ApplicationCall.enforceGlobalAndWalletRateLimit(
    rateLimiter: RateLimiterService,
    walletAddress: String,
) {
    val canonicalWallet = WalletAddress.normalizeOrNull(walletAddress) ?: walletAddress.lowercase()
    rateLimiter.enforce("global:all", limit = 10, windowMs = 1_000)
    rateLimiter.enforce("wallet:$canonicalWallet", limit = 100, windowMs = 60_000)
}

private fun sha256HexPrefix(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
    return bytes.take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
