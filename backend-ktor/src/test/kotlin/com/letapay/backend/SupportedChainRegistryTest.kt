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

import com.letapay.backend.blockchain.ChainCapability
import com.letapay.backend.blockchain.ChainNetworkEnvironment
import com.letapay.backend.blockchain.SupportedChainRegistry
import com.letapay.backend.blockchain.TransactionOperation
import com.letapay.backend.error.UnsupportedChainError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SupportedChainRegistryTest {
    @Test
    fun `known mainnets are explicit candidates but no operation is enabled`() {
        val registry = SupportedChainRegistry()
        val expected = mapOf(1L to "Ethereum", 137L to "Polygon", 8453L to "Base")

        expected.forEach { (chainId, name) ->
            val capability = assertNotNull(registry.find(chainId))
            assertEquals(name, capability.canonicalName)
            assertEquals(ChainNetworkEnvironment.MAINNET, capability.environment)
            assertFalse(capability.configured)
            assertFalse(capability.implemented)
            assertFalse(capability.tested)
            assertFalse(capability.productionApproved)
            assertEquals(emptySet(), capability.enabledOperations)
            TransactionOperation.values().forEach { operation ->
                assertFailsWith<UnsupportedChainError> { registry.requireCapability(chainId, operation) }
            }
        }
    }

    @Test
    fun `unknown chain cannot fall through to ethereum`() {
        val registry = SupportedChainRegistry()
        assertEquals(null, registry.find(10L))
        assertEquals(null, registry.find(11_155_111L))
        assertFailsWith<UnsupportedChainError> {
            registry.requireCapability(10L, TransactionOperation.TRANSFER)
        }
    }

    @Test
    fun `capability requires each approval gate and operation allowlist`() {
        val incomplete = ChainCapability(
            chainId = 8453L,
            environment = ChainNetworkEnvironment.MAINNET,
            canonicalName = "Base",
            configured = true,
            implemented = true,
            tested = true,
            productionApproved = false,
            enabledOperations = setOf(TransactionOperation.TRANSFER),
        )
        val notTested = incomplete.copy(tested = false, productionApproved = true)
        val notImplemented = incomplete.copy(implemented = false, tested = true, productionApproved = true)
        val noOperation = incomplete.copy(productionApproved = true, enabledOperations = emptySet())

        listOf(incomplete, notTested, notImplemented, noOperation).forEach {
            assertFalse(it.allows(TransactionOperation.TRANSFER))
        }
        val approvedTransferOnly = incomplete.copy(productionApproved = true)
        assertTrue(approvedTransferOnly.allows(TransactionOperation.TRANSFER))
        assertFalse(approvedTransferOnly.allows(TransactionOperation.SWAP_CONSTRUCTION))
        val testnetCandidate = incomplete.copy(
            chainId = 11_155_111L,
            environment = ChainNetworkEnvironment.TESTNET,
        )
        assertEquals(ChainNetworkEnvironment.TESTNET, testnetCandidate.environment)
        assertFalse(testnetCandidate.allows(TransactionOperation.TRANSFER))
    }
}
