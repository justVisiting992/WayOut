# WayOut

A small Android app that gets the phone online through a chained route: a
WARP entry over MASQUE (HTTP/2), then one of your own proxy configs as the
exit. Whole-phone VPN plus a local SOCKS endpoint, with exit country
selection. Exits are tried in random order from the chosen pool
(Automatic, one country, or your saved exits); the first that answers
serves.

Status: early, in daily testing. It brings the entry up, fetches the
config list through the tunnel, checks configs through the chain, and
proves the exit before raising the tunnel. Routing, split tunneling, a
Quick Settings tile and IP cleanness scoring are in.

Two limits, plainly. The app listens on two local SOCKS ports on this
phone, 11080 for the full connection and 10819 for the WARP entry
alone, both with no password. Another app that knows a port can dial
it directly and skip the split tunneling and routing choices, and the
entry port also skips your exit config, leaving from the entry alone.
Neither port leaves the device.

Routing, when it is on, is not everything through the tunnel: Iranian
and local sites and addresses go direct, BitTorrent goes direct, ads
and UDP to port 443 are blocked, and names for the direct sites are
resolved by the phone's own DNS directly. Other names are resolved
through the connection, and the rest of the traffic takes the chain.
Routing data comes from the chosen source repo's mutable latest
release, downloaded through the tunnel at connect.

Built on proven work by others:

- The Xray core is patterniha's fork, through AndroidLibXrayLite.
- The WARP entry is Aether by CluvexStudio (patterniha's fork).
- The TUN layer is Zeptun by Noisemux, with hev-socks5-tunnel as fallback.

Bundled components in this tree: `app/libs/libv2ray.aar`, and in
`app/src/main/jniLibs/arm64-v8a/` the native libraries `libaether.so`,
`libzeptun.so`, `libzeptun-jni.so` and `libhev-socks5-tunnel.so`, plus
the Kotlin serialization and AndroidX core libraries from the build
file. Their license texts are not included in this repo or in the app
yet. That is a gap to close, not a claim that they are covered here.
