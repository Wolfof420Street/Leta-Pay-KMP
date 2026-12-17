/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend

import com.letapay.app.core.domain.JwtKeyProvider
import com.letapay.backend.config.AppConfig
import com.letapay.backend.config.DotenvConfig
import com.letapay.backend.model.price.PriceQuote
import com.letapay.backend.model.swap.SpotPrice
import com.letapay.backend.model.swap.SwapQuote
import com.letapay.backend.model.swap.SwapQuoteRequest
import com.letapay.backend.model.swap.UnsignedSwapTx
import com.letapay.backend.security.DevJwtKeyProvider
import com.letapay.backend.service.CoinbaseService
import com.letapay.backend.service.FirebaseTokenService
import com.letapay.backend.service.HealthService
import com.letapay.backend.service.HealthSnapshot
import com.letapay.backend.service.PricingService
import com.letapay.backend.service.RedisClient
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

private val ISOLATED_TEST_ENV: Map<String, String> = mapOf(
    "ENV" to "test",
    "REDIS_URL" to "",
)

fun testApplication(block: suspend ApplicationTestBuilder.() -> Unit) {
    io.ktor.server.testing.testApplication {
        environment {
            config = MapApplicationConfig(
                "ktor.development" to "true",
                "letapay.testEnvironment" to "true",
            )
        }
        block()
    }
}

fun testBackendApplication(block: suspend ApplicationTestBuilder.() -> Unit) {
    testApplication(block)
}

fun backendTestOverrides(
    healthSnapshot: HealthSnapshot = HealthSnapshot(
        status = "ok",
        db = "ok",
        redis = "ok",
        sidecar = "ok",
        firebase = "ok",
    ),
    redisUrl: String = "",
    envOverrides: Map<String, String> = emptyMap(),
): Module = module {
    val testEnv = ISOLATED_TEST_ENV + envOverrides
    single {
        AppConfig.from(
            config = MapApplicationConfig("ktor.development" to "true"),
            allowMissingJwtKeys = true,
            envProvider = DotenvConfig(envLookup = testEnv::get),
        )
    }
    single<JwtKeyProvider> { DevJwtKeyProvider() }
    single { RedisClient(redisUrl) }
    single<HealthService> {
        object : HealthService {
            override suspend fun status(): HealthSnapshot = healthSnapshot
        }
    }
    single<FirebaseTokenService> {
        object : FirebaseTokenService {
            override fun createCustomToken(walletAddress: String, sessionId: String): String =
                "firebase-token-$sessionId"
        }
    }
    single<CoinbaseService> {
        object : CoinbaseService {
            override suspend fun getSpotPrice(fromAsset: String, toAsset: String, chain: Long): SpotPrice =
                SpotPrice(fromAsset = fromAsset, toAsset = toAsset, chain = chain, price = "2500.00")

            override suspend fun getSwapQuote(request: SwapQuoteRequest): SwapQuote =
                error("Swap quote provider is unavailable in tests.")

            override suspend fun getSwapUnsignedTx(quoteId: String): UnsignedSwapTx =
                error("Swap construction provider is unavailable in tests.")

            override suspend fun getTxStatus(txHash: String, chain: Long) =
                com.letapay.backend.service.TxStatus(
                    confirmed = false,
                    failed = false,
                    networkName = when (chain) {
                        137L -> "Polygon"
                        8453L -> "Base"
                        1L -> "Ethereum"
                        else -> "Unknown"
                    },
                )
        }
    }
    single<PricingService> {
        object : PricingService {
            override suspend fun quote(chain: String, asset: String): PriceQuote =
                PriceQuote(
                    asset = asset.uppercase(),
                    chain = chain,
                    fiatCurrency = "USD",
                    price = "2500.00",
                    stale = false,
                )
        }
    }
    single<CoroutineScope>(named("applicationScope")) {
        TestScope(UnconfinedTestDispatcher())
    }
}
