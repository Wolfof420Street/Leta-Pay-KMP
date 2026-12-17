/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.letapay.backend

import com.letapay.app.core.domain.SiweConfig
import com.letapay.app.core.domain.SiweMessageValidator
import com.letapay.app.core.domain.SiweValidationError
import com.letapay.app.core.domain.SiweValidationException
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SiweMessageValidatorTest {
    private val validator = SiweMessageValidator()
    private val config = SiweConfig(appDomain = "letapay.app", appOrigin = "https://letapay.app")

    @Test
    fun `parses required SIWE fields and integer chain id without applying a chain allowlist`() {
        val parsed = validator.parse(message(chainId = 8453)).getOrThrow()

        assertEquals("letapay.app", parsed.domain)
        assertEquals("1", parsed.version)
        assertEquals(8453, parsed.chainId)
        assertEquals("syntheticNonce123", parsed.nonce)
    }

    @Test
    fun `malformed or incomplete SIWE message fails parsing`() {
        val failure = validator.parse("letapay.app wants you to sign in").exceptionOrNull()

        assertIs<SiweValidationException>(failure)
        assertIs<SiweValidationError.ParsingError>(failure.error)
    }

    @Test
    fun `validation enforces nonce domain origin and issued-at freshness`() {
        val valid = validator.parse(message()).getOrThrow()
        assertTrue(validator.validate(valid, "syntheticNonce123", config).isSuccess)

        assertValidationError(valid, "differentNonce", config, SiweValidationError.InvalidNonce)
        assertValidationError(
            valid.copy(domain = "attacker.example"),
            "syntheticNonce123",
            config,
            SiweValidationError.DomainMismatch,
        )
        assertValidationError(
            valid.copy(uri = "https://attacker.example/path"),
            "syntheticNonce123",
            config,
            SiweValidationError.UriMismatch,
        )
        assertValidationError(
            valid.copy(issuedAt = Instant.fromEpochMilliseconds(System.currentTimeMillis() - 6 * 60 * 1000L)),
            "syntheticNonce123",
            config,
            SiweValidationError.MessageExpired,
        )
        assertValidationError(
            valid.copy(issuedAt = Instant.fromEpochMilliseconds(System.currentTimeMillis() + 60_000L)),
            "syntheticNonce123",
            config,
            SiweValidationError.MessageExpired,
        )
    }

    @Test
    fun `parses valid lowercase uppercase and mixed-case addresses to canonical lowercase`() {
        val mixedCase = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
        val upperCase = "0x742D35CC6634C0532925A3B844BC454E4438F44E"
        val lowerCase = "0x742d35cc6634c0532925a3b844bc454e4438f44e"

        val parsedMixed = validator.parse(message(address = mixedCase)).getOrThrow()
        val parsedUpper = validator.parse(message(address = upperCase)).getOrThrow()
        val parsedLower = validator.parse(message(address = lowerCase)).getOrThrow()

        assertEquals(mixedCase, parsedMixed.address)
        assertEquals(lowerCase, parsedMixed.canonicalAddress)
        assertEquals(lowerCase, parsedUpper.canonicalAddress)
        assertEquals(lowerCase, parsedLower.canonicalAddress)
    }

    @Test
    fun `rejects invalid length non-hex missing prefix and empty SIWE addresses`() {
        val invalidAddresses = listOf(
            "",
            "742d35Cc6634C0532925a3b844Bc454e4438f44e",
            "0x742d35Cc",
            "0x742d35Cc6634C0532925a3b844Bc454e4438f44e00",
            "0x742d35Cc6634C0532925a3b844Bc454e4438f44z",
            " 0x742d35Cc6634C0532925a3b844Bc454e4438f44e",
        )
        invalidAddresses.forEach { badAddress ->
            val failure = validator.parse(message(address = badAddress)).exceptionOrNull()
            assertIs<SiweValidationException>(failure, "Expected failure for $badAddress")
            assertIs<SiweValidationError.ParsingError>(failure.error)
        }
    }

    private fun assertValidationError(
        message: com.letapay.app.core.domain.SiweMessage,
        nonce: String,
        config: SiweConfig,
        expected: SiweValidationError,
    ) {
        val failure = validator.validate(message, nonce, config).exceptionOrNull()
        assertIs<SiweValidationException>(failure)
        assertEquals(expected, failure.error)
    }

    private fun message(
        chainId: Int = 1,
        address: String = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    ): String =
        """letapay.app wants you to sign in with your Ethereum account:
            |$address
            |
            |Sign in to Leta Pay
            |
            |URI: https://letapay.app/session
            |Version: 1
            |Chain ID: $chainId
            |Nonce: syntheticNonce123
            |Issued At: ${Instant.fromEpochMilliseconds(System.currentTimeMillis())}
        """.trimMargin()
}
