/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.middleware

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class TrustedProxyAddressTest {
    @Test
    fun `distinct direct peers keep distinct rate limit identities`() {
        val trusted = setOf(ip("127.0.0.1"))
        val first = resolveClientIpAddress(ip("198.51.100.10"), null, trusted)
        val second = resolveClientIpAddress(ip("198.51.100.11"), null, trusted)

        assertEquals("198.51.100.10", first)
        assertEquals("198.51.100.11", second)
    }

    @Test
    fun `untrusted peer cannot spoof forwarded address`() {
        assertEquals(
            "203.0.113.10",
            resolveClientIpAddress(ip("203.0.113.10"), "198.51.100.8", setOf(ip("127.0.0.1"))),
        )
    }

    @Test
    fun `trusted proxy address is used only from configured peer`() {
        assertEquals(
            "198.51.100.8",
            resolveClientIpAddress(ip("127.0.0.1"), "198.51.100.8", setOf(ip("127.0.0.1"))),
        )
    }

    @Test
    fun `invalid forwarded address falls back to trusted proxy peer`() {
        assertEquals(
            "127.0.0.1",
            resolveClientIpAddress(ip("127.0.0.1"), "not-an-ip", setOf(ip("127.0.0.1"))),
        )
        assertEquals(
            "127.0.0.1",
            resolveClientIpAddress(ip("127.0.0.1"), "198.51.100.999", setOf(ip("127.0.0.1"))),
        )
        assertEquals(
            "127.0.0.1",
            resolveClientIpAddress(ip("127.0.0.1"), "not:an:ip", setOf(ip("127.0.0.1"))),
        )
    }

    @Test
    fun `ipv6 trusted proxy canonicalizes equivalent addresses and resolves ipv6 client`() {
        val trusted = setOf(ip("0:0:0:0:0:0:0:1"))
        assertEquals(
            "2001:db8:0:0:0:0:0:1",
            resolveClientIpAddress(ip("::1"), "2001:db8::1", trusted),
        )
        assertEquals(
            "2001:db8:0:0:0:0:0:2",
            resolveClientIpAddress(ip("2001:db8::2"), "198.51.100.8", trusted),
        )
    }

    private fun ip(value: String): InetAddress = InetAddress.getByName(value)
}
