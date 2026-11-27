/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.client

import com.letapay.backend.error.CoinbaseApiError
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.ContentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val CDP_BASE_URL = "https://api.coinbase.com"

class CoinbaseCdpClient(
    private val httpClient: HttpClient,
    private val baseUrl: String = CDP_BASE_URL,
) {
    private val apiKey: String = System.getenv("COINBASE_API_KEY").orEmpty()

    suspend fun fetchOnchainTransactionHistory(walletAddress: String, chainId: Long): List<OnchainTxDto> {
        requireApiKey("onchain history")
        val response = httpClient.get("$baseUrl/api/v2/accounts/$walletAddress/transactions") {
            header("Authorization", "Bearer $apiKey")
            header("X-Chain-Id", chainId.toString())
            accept(ContentType.Application.Json)
        }
        return response.body<CdpHistoryResponse>().data
    }

    suspend fun fetchOnchainTxStatus(txHash: String, chainId: Long): CdpTxStatusDto {
        requireApiKey("transaction status")
        val response = httpClient.get("$baseUrl/api/v1/onchain/transactions/$txHash") {
            header("Authorization", "Bearer $apiKey")
            header("X-Chain-Id", chainId.toString())
            accept(ContentType.Application.Json)
        }
        return response.body<CdpTxStatusDto>()
    }

    private fun requireApiKey(operation: String) {
        if (apiKey.isBlank()) {
            throw CoinbaseApiError(message = "COINBASE_API_KEY is required for $operation.")
        }
    }
}

@Serializable
data class OnchainTxDto(
    val hash: String,
    val status: String,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
data class CdpHistoryResponse(
    val data: List<OnchainTxDto> = emptyList(),
)

@Serializable
data class CdpTxStatusDto(
    val hash: String,
    val status: String,
)
