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
import com.letapay.app.core.model.PaginatedResponse
import com.letapay.app.core.model.blockchain.WalletAddress
import com.letapay.backend.db.Transactions
import com.letapay.backend.model.transaction.TransactionRecord
import com.letapay.backend.model.transaction.TransactionStatusResponse
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

interface TransactionService {
    suspend fun history(
        walletAddress: String,
        request: PaginatedRequest = PaginatedRequest(),
    ): PaginatedResponse<TransactionRecord>

    suspend fun status(walletAddress: String, txHash: String): TransactionStatusResponse
}

class DatabaseTransactionService : TransactionService {
    override suspend fun history(
        walletAddress: String,
        request: PaginatedRequest,
    ): PaginatedResponse<TransactionRecord> =
        newSuspendedTransaction(Dispatchers.IO) {
            val canonicalWallet = WalletAddress.normalizeOrNull(walletAddress) ?: walletAddress.lowercase()
            val query = Transactions.selectAll()
                .where { Transactions.walletAddress eq canonicalWallet }

            val total = query.count().toInt()
            val items = query
                .orderBy(Transactions.createdAt to org.jetbrains.exposed.sql.SortOrder.DESC)
                .limit(request.clampedLimit, offset = request.clampedOffset.toLong())
                .map { row ->
                    TransactionRecord(
                        txHash = row[Transactions.txHash],
                        walletAddress = row[Transactions.walletAddress],
                        toAddress = row[Transactions.toAddress],
                        status = if (row[Transactions.txHash].isLegacySyntheticTransactionHash()) {
                            "legacy_unverified"
                        } else {
                            row[Transactions.status]
                        },
                        createdAt = row[Transactions.createdAt],
                    )
                }

            PaginatedResponse(
                items = items,
                total = total,
                offset = request.clampedOffset,
                limit = request.clampedLimit,
            )
        }

    override suspend fun status(walletAddress: String, txHash: String): TransactionStatusResponse =
        newSuspendedTransaction(Dispatchers.IO) {
            val canonicalWallet = WalletAddress.normalizeOrNull(walletAddress) ?: walletAddress.lowercase()
            val row = Transactions.selectAll()
                .where {
                    (Transactions.walletAddress eq canonicalWallet) and
                        (Transactions.txHash eq txHash)
                }
                .singleOrNull()

            val storedStatus = row?.get(Transactions.status)
            TransactionStatusResponse(
                txHash = txHash,
                status = if (row != null && txHash.isLegacySyntheticTransactionHash()) {
                    "legacy_unverified"
                } else {
                    storedStatus ?: "unknown"
                },
            )
        }
}

internal fun String.isLegacySyntheticTransactionHash(): Boolean =
    LEGACY_SYNTHETIC_TRANSACTION_HASH.matches(this)

private val LEGACY_SYNTHETIC_TRANSACTION_HASH = Regex("^0x[0-9a-fA-F]{32}0{32}$")
