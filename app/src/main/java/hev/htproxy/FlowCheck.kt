// SPDX-License-Identifier: MIT
// Copyright (c) 2022 hev (hev-socks5-tunnel), ZedSecure interface, copied whole
package hev.htproxy

// ZedSecure's FlowCheck interface, copied whole. The hev-r6 binary's
// flow-guard patch asks this check about every new TCP and UDP flow
// when one is installed. WayOut installs an observe-only check
// (user order 2026-12-24): HevBridge assigns it before every start,
// it enqueues the tuple for Connections app attribution and always
// allows. Contract: allow is called from native code per new flow,
// serialized in the accept path, so it must be fast, must not
// block, and must not throw across the JNI seam; the byte arrays
// are the flow addresses as the binary hands them over, not
// validated IP literals. Encoding is undocumented here; the
// consumer accepts only raw 4 or 16 byte literals and protocol
// 6 or 17, everything else lands in Unknown until device proof.
fun interface FlowCheck {
    fun allow(protocol: Int, source: ByteArray, sourcePort: Int, destination: ByteArray, destinationPort: Int): Boolean
}
