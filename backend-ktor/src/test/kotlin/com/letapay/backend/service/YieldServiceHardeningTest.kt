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

import com.letapay.app.core.model.PaginatedRequest
import com.letapay.backend.db.StakingPositions
import com.letapay.backend.error.PositionNotActiveError
import com.letapay.backend.model.price.PriceQuote
import com.letapay.backend.model.yield.StakingStatus
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class YieldServiceHardeningTest {
    private lateinit var database: Database
    private lateinit var service: DefaultYieldService

    @BeforeTest
    fun setUp() {
        database = Database.connect(
            url = listOf(
                "jdbc:h2:mem:yield-hardening-${UUID.randomUUID()}",
                "MODE=PostgreSQL",
                "DB_CLOSE_DELAY=-1",
                "DATABASE_TO_LOWER=TRUE",
            ).joinToString(";"),
            driver = "org.h2.Driver",
            user = "sa",
            password = "",
        )
        TransactionManager.defaultDatabase = database
        transaction(database) { SchemaUtils.create(StakingPositions) }
        service = DefaultYieldService(
            pricingService = object : PricingService {
                override suspend fun quote(chain: String, asset: String) = PriceQuote(
                    asset = asset,
                    chain = chain,
                    fiatCurrency = "USD",
                    price = "2000.00",
                    stale = false,
                )
            },
            readBaseStakingEnvironment = false,
        )
    }

    @Test
    fun `stake without blockchain evidence stays pending and reads do not change balances`() = runBlocking {
        val wallet = "0x742d35Cc6634C0532925a3b844Bc454e4438f44e"
        val response = service.createStakePosition("lido-eth-1", "0.5", wallet)
        assertFailsWith<PositionNotActiveError> {
            service.buildUnstakeTx(response.positionId, "0.5", wallet)
        }

        val firstRead = service.getPositions(wallet, PaginatedRequest())
        val secondRead = service.getPositions(wallet, PaginatedRequest())

        assertEquals(1, firstRead.items.size)
        val firstPosition = firstRead.items.single()
        val secondPosition = secondRead.items.single()
        assertEquals(response.positionId, firstPosition.positionId)
        assertEquals(StakingStatus.PendingStake, firstPosition.status)
        assertEquals(StakingStatus.PendingStake, secondPosition.status)
        assertEquals("0.5", firstPosition.stakedAmount)
        assertEquals("0.5", firstPosition.currentValue)
        assertEquals(firstPosition.currentValueUsd, secondPosition.currentValueUsd)
        assertEquals("0.00", firstPosition.accruedRewards)
        assertEquals(firstPosition.stakedAmount, secondPosition.stakedAmount)
        assertEquals(firstPosition.currentValue, secondPosition.currentValue)
        assertEquals(firstPosition.accruedRewards, secondPosition.accruedRewards)
    }
}
