# WayOut

A small Android app that gets the phone online through a chained route: a
WARP entry over MASQUE (HTTP/2), then one of your own proxy configs as the
exit. Whole-phone VPN plus a local SOCKS endpoint, with exit country
selection.

Status: early. The current build is the first spike: it brings the entry
up, fetches the config list through the tunnel, tests configs through the
chain, and proves the exit before raising the tunnel.

Built on proven work by others:

- The Xray core is patterniha's fork, through AndroidLibXrayLite.
- The WARP entry is Aether by CluvexStudio (patterniha's fork).
- The TUN layer is Zeptun by Noisemux, with hev-socks5-tunnel as fallback.

Licenses for the bundled engines ship inside the app and in this repo.
