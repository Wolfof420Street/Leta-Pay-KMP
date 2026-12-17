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

import com.letapay.backend.client.CoinbaseCdpClient
import com.letapay.backend.error.CircuitOpenError
import com.letapay.backend.error.CoinbaseApiError
import com.letapay.backend.error.UpstreamTimeoutError
import com.letapay.backend.model.swap.SpotPrice
import com.letapay.backend.model.swap.SwapQuote
import com.letapay.backend.model.swap.SwapQuoteRequest
import com.letapay.backend.model.swap.UnsignedSwapTx
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.math.BigDecimal

data class TxStatus(
    val confirmed: Boolean,
    val failed: Boolean,
    val networkName: String,
)

interface CoinbaseService {
    suspend fun getSpotPrice(fromAsset: String, toAsset: String, chain: Long): SpotPrice

    suspend fun getSwapQuote(request: SwapQuoteRequest): SwapQuote

    suspend fun getSwapUnsignedTx(quoteId: String): UnsignedSwapTx

    suspend fun getTxStatus(txHash: String, chain: Long): TxStatus
}

class DefaultCoinbaseService(
    private val httpClient: HttpClient,
    private val circuitBreaker: CircuitBreaker,
    private val priceCache: PriceCache? = null,
    private val baseUrl: String = "https://api.coinbase.com",
) : CoinbaseService {
    constructor(
        httpClient: HttpClient,
        priceCache: PriceCache,
        circuitBreaker: CircuitBreaker,
    ) : this(httpClient, circuitBreaker, priceCache)

    private val cdpClient = CoinbaseCdpClient(httpClient)
    private val json = Json { ignoreUnknownKeys = true }
    var spotPriceFetchCount = 0
    var failSpotPrice = false

    override suspend fun getSpotPrice(fromAsset: String, toAsset: String, chain: Long): SpotPrice {
        val cacheKey = "$chain:${fromAsset.uppercase()}:${toAsset.uppercase()}"
        return try {
            circuitBreaker.execute {
                fetchSpotPriceFromUpstream(fromAsset, toAsset, chain, cacheKey)
            }
        } catch (cancellation: CancellationException) {
            // Decision P-5: Cancellation preservation. Do not swallow or convert to fallback.
            throw cancellation
        } catch (coinbaseError: CoinbaseApiError) {
            throw coinbaseError
        } catch (circuitOpen: CircuitOpenError) {
            throw circuitOpen
        } catch (_: SocketTimeoutException) {
            throw UpstreamTimeoutError()
        } catch (_: ConnectTimeoutException) {
            throw UpstreamTimeoutError()
        } catch (_: HttpRequestTimeoutException) {
            throw UpstreamTimeoutError()
        } catch (_: Exception) {
            throw CoinbaseApiError(message = "Spot price request failed.")
        }
    }

    private suspend fun fetchSpotPriceFromUpstream(
        fromAsset: String,
        toAsset: String,
        chain: Long,
        cacheKey: String,
    ): SpotPrice {
        if (failSpotPrice) {
            throw CoinbaseApiError(message = "Spot price unavailable.")
        }
        spotPriceFetchCount += 1
        val product = "${fromAsset.uppercase()}-${toAsset.uppercase()}"
        val response = httpClient.get("$baseUrl/v2/prices/$product/spot") {
            timeout {
                connectTimeoutMillis = 1_500L
                socketTimeoutMillis = 2_000L
            }
            retry {
                noRetry()
            }
            accept(ContentType.Application.Json)
        }

        if (response.status.value !in 200..299) {
            throw CoinbaseApiError(
                message = "Coinbase spot price request failed with status ${response.status.value}.",
            )
        }

        val payload = response.bodyAsText()
        val amount = decodeAndValidateSpotPriceAmount(payload)

        val spotPrice = SpotPrice(
            fromAsset = fromAsset,
            toAsset = toAsset,
            chain = chain,
            price = amount,
        )
        // Cache policy C-A: Cache contents must not satisfy the active PRICE endpoint,
        // but cache writes, if retained, must follow validated successful provider responses.
        priceCache?.put(cacheKey, spotPrice.price)
        return spotPrice
    }

    private fun decodeAndValidateSpotPriceAmount(payload: String): String {
        val spotPriceResponse = decodeSpotPricePayload(payload)
        val amount = spotPriceResponse.data.amount
        val isValidAmount = amount.isNotBlank() &&
            (amount.toBigDecimalOrNull()?.let { it > BigDecimal.ZERO } == true)
        if (!isValidAmount) {
            throw CoinbaseApiError(message = "Invalid spot price amount in provider response.")
        }
        return amount
    }

    private fun decodeSpotPricePayload(payload: String): CoinbaseSpotPriceResponse = try {
        json.decodeFromString<CoinbaseSpotPriceResponse>(payload)
    } catch (_: SerializationException) {
        throw CoinbaseApiError(message = "Malformed Coinbase spot price response.")
    } catch (_: IllegalArgumentException) {
        throw CoinbaseApiError(message = "Malformed Coinbase spot price response.")
    }

    override suspend fun getSwapQuote(request: SwapQuoteRequest): SwapQuote =
        throw CoinbaseApiError(message = "Swap quotes are unavailable until a verified provider is approved.")

    override suspend fun getSwapUnsignedTx(quoteId: String): UnsignedSwapTx {
        if (quoteId.isBlank()) {
            throw CoinbaseApiError(message = "Quote id is required.")
        }
        throw CoinbaseApiError(message = "Direct Coinbase unsigned swap fetch is not supported by this backend path.")
    }

    override suspend fun getTxStatus(txHash: String, chain: Long): TxStatus =
        circuitBreaker.execute {
            val response = cdpClient.fetchOnchainTxStatus(txHash, chain)
            val normalizedStatus = response.status.lowercase()
            TxStatus(
                confirmed = normalizedStatus in setOf("confirmed", "complete", "succeeded", "success"),
                failed = normalizedStatus in setOf("failed", "reverted", "error"),
                networkName = when (chain) {
                    137L -> "Polygon"
                    8453L -> "Base"
                    1L -> "Ethereum"
                    else -> "Unknown"
                },
            )
        }
}

@Serializable
private data class CoinbaseSpotPriceResponse(
    val data: CoinbaseSpotPricePayload,
)

@Serializable
private data class CoinbaseSpotPricePayload(
    @SerialName("amount") val amount: String,
)
