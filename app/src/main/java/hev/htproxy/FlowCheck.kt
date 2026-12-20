// SPDX-License-Identifier: MIT
// Copyright (c) 2022 hev (hev-socks5-tunnel), ZedSecure interface, copied whole
package hev.htproxy

// ZedSecure's FlowCheck interface, copied whole. The hev-r6 binary's
// flow-guard patch asks this check about every new TCP and UDP flow
// when one is installed. WayOut installs none: HevBridge sets
// TProxyService.flowCheck to null before every start, so the guard
// thread never starts and every flow is allowed, exactly ZedSecure's
// default when no check is passed. Enabling a real check would put a
// serialized Kotlin callback in the accept path of every new flow and
// needs its own order and measurement. Contract if one is ever
// installed: allow is called from native code per new flow, so
// it must be fast, must not block, and must not throw across
// the JNI seam; the byte arrays are the flow addresses as the
// binary hands them over, not validated IP literals.
fun interface FlowCheck {
    fun allow(protocol: Int, source: ByteArray, sourcePort: Int, destination: ByteArray, destinationPort: Int): Boolean
}
