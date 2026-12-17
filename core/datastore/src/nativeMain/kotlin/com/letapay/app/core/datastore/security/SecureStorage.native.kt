/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.app.core.datastore.security

import com.russhwolf.settings.Settings

/**
 * Generic Native intentionally fails closed until a platform-protected provider
 * is implemented for non-Apple native targets.
 * Apple platforms use AppleKeychainSessionStorage in appleMain.
 */
actual fun createSessionSecretStorage(): SessionSecretStorage {
    try {
        val legacySettings = Settings()
        LEGACY_KEYS.forEach(legacySettings::remove)
    } catch (_: Exception) {
        throw SecureStorageException("legacy cleanup")
    }
    return NativeFailClosedSessionSecretStorage
}

private object NativeFailClosedSessionSecretStorage : SessionSecretStorage {
    override suspend fun putString(key: String, value: String): Nothing = unavailable("write")

    override suspend fun getString(key: String): String? = unavailable("read")

    override suspend fun remove(key: String): Nothing = unavailable("delete")

    private fun unavailable(operation: String): Nothing =
        throw SecureStorageException("Native credential store unavailable during $operation")
}

private val LEGACY_KEYS = listOf(
    "session_token", "refresh_token", "wallet_address", "wallet_user_id",
    "wallet_firebase_token", "wallet_display_name", "wallet_avatar_url",
    "wallet_created_at", "wallet_last_active_at",
)
