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
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.kCFBooleanTrue
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSData
import platform.Foundation.NSDictionary
import platform.Foundation.dataWithBytes
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecDuplicateItem
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleWhenUnlockedThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

actual fun createSessionSecretStorage(): SessionSecretStorage = AppleKeychainSessionStorage()

@OptIn(ExperimentalForeignApi::class)
private class AppleKeychainSessionStorage : SessionSecretStorage {
    private val legacySettings = Settings()

    init {
        // The previous native actual stored these exact entries in generic Settings.
        // Remove only Leta Pay session keys; require SIWE reauthentication after upgrade.
        LEGACY_KEYS.forEach { key ->
            try {
                legacySettings.remove(key)
            } catch (_: Exception) {
                throw SecureStorageException("legacy cleanup")
            }
        }
    }

    override suspend fun putString(key: String, value: String) {
        val baseQuery = baseQuery(key)
        val data = value.toNSData()
        val update = mapOf(kSecValueData to data) as NSDictionary
        try {
            val updateStatus = SecItemUpdate(baseQuery as CFDictionaryRef, update as CFDictionaryRef)
            if (updateStatus == errSecSuccess) return
            if (updateStatus != errSecItemNotFound) throw SecureStorageException("write")

            val add = baseQuery.toMutableMap().apply {
                put(kSecValueData, data)
                put(kSecAttrAccessible, kSecAttrAccessibleWhenUnlockedThisDeviceOnly)
            } as NSDictionary
            val addStatus = SecItemAdd(add as CFDictionaryRef, null)
            if (addStatus != errSecSuccess && addStatus != errSecDuplicateItem) {
                throw SecureStorageException("write")
            }
            if (addStatus == errSecDuplicateItem) {
                val retryStatus = SecItemUpdate(baseQuery as CFDictionaryRef, update as CFDictionaryRef)
                if (retryStatus != errSecSuccess) throw SecureStorageException("write")
            }
        } catch (error: SecureStorageException) {
            throw error
        } catch (_: Exception) {
            throw SecureStorageException("write")
        }
    }

    override suspend fun getString(key: String): String? {
        val query = baseQuery(key).toMutableMap().apply {
            put(kSecReturnData, kCFBooleanTrue)
            put(kSecMatchLimit, kSecMatchLimitOne)
        } as NSDictionary
        try {
            return memScoped {
                val result = alloc<COpaquePointerVar>()
                val status = SecItemCopyMatching(query as CFDictionaryRef, result.ptr)
                if (status == errSecItemNotFound) return null
                if (status != errSecSuccess) throw SecureStorageException("read")
                val data = CFBridgingRelease(result.value) as? NSData ?: throw SecureStorageException("read")
                data.toByteArray().decodeToString(throwOnInvalidSequence = true)
            }
        } catch (error: SecureStorageException) {
            throw error
        } catch (_: Exception) {
            throw SecureStorageException("read")
        }
    }

    override suspend fun remove(key: String) {
        try {
            val status = SecItemDelete(baseQuery(key) as CFDictionaryRef)
            if (status != errSecSuccess && status != errSecItemNotFound) {
                throw SecureStorageException("delete")
            }
        } catch (error: SecureStorageException) {
            throw error
        } catch (_: Exception) {
            throw SecureStorageException("delete")
        }
    }

    private fun baseQuery(key: String): Map<Any?, Any?> = mapOf(
        kSecClass to kSecClassGenericPassword,
        kSecAttrService to SERVICE,
        kSecAttrAccount to key,
    )

    private fun String.toNSData(): NSData = encodeToByteArray().toNSData()

    private fun ByteArray.toNSData(): NSData {
        if (isEmpty()) return NSData()
        return usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), size.toULong())
        }
    }

    private fun NSData.toByteArray(): ByteArray {
        val len = length.toInt()
        if (len == 0) return ByteArray(0)
        val bytesPtr = bytes?.reinterpret<ByteVar>() ?: return ByteArray(0)
        return bytesPtr.readBytes(len)
    }

    private companion object {
        const val SERVICE = "com.letapay.app.session"
        val LEGACY_KEYS = listOf(
            "session_token", "refresh_token", "wallet_address", "wallet_user_id",
            "wallet_firebase_token", "wallet_display_name", "wallet_avatar_url",
            "wallet_created_at", "wallet_last_active_at",
        )
    }
}
