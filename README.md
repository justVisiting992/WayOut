# WayOut

A small Android app that gets the phone online through a chained route: a
WARP entry over MASQUE (HTTP/2), then one of your own proxy configs as the
exit. Whole-phone VPN plus a local SOCKS endpoint, with exit country
selection. Exits are tried in random order from the chosen pool
(Automatic, one country, or your saved exits); the first that answers
serves.

Status: public beta (v0.9.0-beta), in daily testing. It brings the entry up, fetches the
config list through the tunnel, checks configs through the chain, and
proves the exit before raising the tunnel. Routing, split tunneling, a
Quick Settings tile and IP cleanness scoring are in.

Two limits, plainly. While connected, the app listens on local SOCKS
ports on this phone: 11079 for the full connection and 10819 for the
WARP entry alone, both with no password. Another app that knows a port
can dial it directly and skip the split tunneling and routing choices,
and the entry port also skips your exit config, leaving from the entry
alone. Those two stay on the device. Separately, local network sharing
is on by default while connected: it listens on all interfaces, port
11080 unless you change it, with no password unless you set one, so
anyone on the same Wi-Fi or hotspot who knows the address can use the
connection. Turn it off or set a username and password in Settings.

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

Bundled components are fetched at build time at pinned versions:
AndroidLibXrayLite v26.12.6 (with the Xray core), Aether v2.4.0,
Zeptun v1.1.3 and hev-socks5-tunnel (hev-r4), plus the Kotlin
serialization, AndroidX and CameraX libraries from the build file.
Their license texts are in the `licenses/` folder, taken from the
pinned upstream tags; Aether's own LICENSES folder, with its
third-party notices, is under `licenses/aether/`.

## License

WayOut is free software under the GNU Affero General Public License
version 3. The full text is in the `LICENSE` file in this repo.
