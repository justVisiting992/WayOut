package app.wayout.proxy

/**
 * Orders candidates for testing. The subscription list's own order carries no weight:
 * region first (North America, then Europe), then protocol, then architecture (direct
 * servers ahead of domain-fronted, Workers-native last), then the sharing signal
 * (fewer distinct identities on the same endpoint first). The sort is stable, so
 * equal candidates keep their input order as the final tiebreak.
 */
object PriorityRanker {
    fun rank(candidates: List<ProxyCandidate>): List<ProxyCandidate> =
        candidates.sortedWith(
            compareBy(
                { regionTier(it.region) },
                { protocolTier(it.protocol) },
                { architectureTier(it) },
                { it.shares },
            ),
        )

    private fun regionTier(region: Region): Int =
        when (region) {
            Region.NORTH_AMERICA -> 0
            Region.EUROPE -> 1
            Region.OTHER -> 2
            Region.UNKNOWN -> 3
        }

    private fun protocolTier(protocol: ProxyProtocol): Int =
        when (protocol) {
            ProxyProtocol.VLESS -> 0
            ProxyProtocol.TROJAN -> 1
            ProxyProtocol.SHADOWSOCKS -> 2
            ProxyProtocol.VMESS -> 3
            ProxyProtocol.HYSTERIA2 -> 4
        }

    private fun architectureTier(candidate: ProxyCandidate): Int =
        when {
            candidate.workersNative -> 2
            !candidate.serverIsIp -> 1
            else -> 0
        }
}
