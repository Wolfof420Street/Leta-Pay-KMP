/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.blockchain

import com.letapay.backend.error.UnsupportedChainError
import kotlinx.serialization.Serializable

@Serializable
enum class ChainNetworkEnvironment { MAINNET, TESTNET, LOCAL }

@Serializable
enum class TransactionOperation { TRANSFER, SWAP_QUOTE, SWAP_CONSTRUCTION, STAKE, UNSTAKE }

@Serializable
data class ChainCapability(
    val chainId: Long,
    val environment: ChainNetworkEnvironment,
    val canonicalName: String,
    val configured: Boolean,
    val implemented: Boolean,
    val tested: Boolean,
    val productionApproved: Boolean,
    val enabledOperations: Set<TransactionOperation>,
) {
    fun allows(operation: TransactionOperation): Boolean =
        configured && implemented && tested && productionApproved && operation in enabledOperations
}

/** Backend-owned source of truth. Listing a chain is not authorization to use it. */
class SupportedChainRegistry(
    private val capabilities: Map<Long, ChainCapability> = defaultCandidates(),
) {
    fun find(chainId: Long): ChainCapability? = capabilities[chainId]

    fun isKnown(chainId: Long): Boolean = chainId in capabilities

    fun requireCapability(chainId: Long, operation: TransactionOperation): ChainCapability {
        val capability = capabilities[chainId] ?: throw UnsupportedChainError()
        if (!capability.allows(operation)) throw UnsupportedChainError()
        return capability
    }

    fun all(): List<ChainCapability> = capabilities.values.sortedBy(ChainCapability::chainId)

    companion object {
        private fun defaultCandidates(): Map<Long, ChainCapability> = listOf(
            ChainCapability(1L, ChainNetworkEnvironment.MAINNET, "Ethereum", false, false, false, false, emptySet()),
            ChainCapability(137L, ChainNetworkEnvironment.MAINNET, "Polygon", false, false, false, false, emptySet()),
            ChainCapability(8453L, ChainNetworkEnvironment.MAINNET, "Base", false, false, false, false, emptySet()),
        ).associateBy(ChainCapability::chainId)
    }
}
