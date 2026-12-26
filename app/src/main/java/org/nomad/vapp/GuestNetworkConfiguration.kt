// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

internal data class GuestNetworkConfiguration(val upstreamDns: String?) {
    val netdevArgument: String = STANDARD_NETDEV_ARGUMENT
    val guestDnsAddress: String = "10.0.2.3"

    companion object {
        const val STANDARD_NETDEV_ARGUMENT = "user,id=net0"

        fun fromAndroidDns(address: String?): GuestNetworkConfiguration =
            GuestNetworkConfiguration(address?.takeIf(::isIpv4Address))

        private fun isIpv4Address(value: String): Boolean {
            val octets = value.split('.')
            return octets.size == 4 && octets.all { part ->
                part.isNotEmpty() && part.length <= 3 &&
                    part.all(Char::isDigit) &&
                    part.toIntOrNull()?.let { it in 0..255 } == true
            }
        }
    }
}
