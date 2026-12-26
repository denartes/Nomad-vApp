// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuestNetworkConfigurationTest {
    @Test
    fun keepsSlirpVirtualDnsAndUsesAndroidDnsOnlyAsUpstream() {
        val configuration = GuestNetworkConfiguration.fromAndroidDns("192.168.0.1")

        assertEquals("user,id=net0", configuration.netdevArgument)
        assertEquals("10.0.2.3", configuration.guestDnsAddress)
        assertEquals("192.168.0.1", configuration.upstreamDns)
    }

    @Test
    fun rejectsInvalidAndroidDnsAndUsesSlirpDefault() {
        assertNull(GuestNetworkConfiguration.fromAndroidDns("999.1.1.1").upstreamDns)
        assertNull(GuestNetworkConfiguration.fromAndroidDns("dns.example").upstreamDns)
        assertNull(GuestNetworkConfiguration.fromAndroidDns(null).upstreamDns)
    }
}
