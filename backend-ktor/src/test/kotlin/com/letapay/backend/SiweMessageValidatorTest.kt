/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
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

    private fun message(chainId: Int = 1): String =
        """letapay.app wants you to sign in with your Ethereum account:
            |0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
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
