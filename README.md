<div align="center">

# WayOut

**Seamless connection, one tap.**

[![Version](https://img.shields.io/badge/version-v0.9.1--beta-0ea472?style=flat-square)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.1-beta)
[![Download](https://img.shields.io/badge/download-APK-2563eb?style=flat-square)](https://github.com/justVisiting992/WayOut/releases)
[![Android](https://img.shields.io/badge/Android-arm64--v8a-3ddc84?style=flat-square&logo=android&logoColor=white)](https://github.com/justVisiting992/WayOut/releases)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=flat-square)](LICENSE)

English · [<img src="docs/lion-and-sun-flag.svg" width="22" alt="Lion and sun flag"> پارسی](README.fa.md)

</div>

WayOut is a small Android app that gets the phone online through a chained
route. First a WARP entry over MASQUE, then one of your proxy configs as
the exit. The exit is never dialed directly. Everything passes through
the entry first.

Press connect. WayOut brings the entry up, loads the config list through
the tunnel, checks configs in random order, and the first one that
answers serves. If you picked a country, the exit country is proven
before it serves. No config browsing, no picking by hand unless you want
to.

## Screenshots

| Dark | Light | AMOLED | پارسی |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/01-main-dark.png" width="200"> | <img src="docs/screenshots/02-main-light.png" width="200"> | <img src="docs/screenshots/03-main-amoled.png" width="200"> | <img src="docs/screenshots/04-main-persian.png" width="200"> |

| Exit country | IP cleanness | Speed test | Session steps |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/05-exit-country.png" width="200"> | <img src="docs/screenshots/06-ip-cleanness.png" width="200"> | <img src="docs/screenshots/07-speed-test.png" width="200"> | <img src="docs/screenshots/08-session-steps.png" width="200"> |

## Features

- **One tap connect.** Checked first, then served. Four spare exits stay
  ready, so a stall or the Next exit button switches at once.
- **Exit choice.** Automatic, any country found in the list, your saved
  exits, or your own subscriptions and single configs. Star a config to
  save it, pin one to keep it.
- **Subscriptions.** Add a subscription link or a single config by paste
  or QR scan. They join the Automatic pool, or rotate inside themselves
  when selected.
- **VPN or proxy only.** Whole-phone VPN, or just a local SOCKS proxy
  with no VPN permission.
- **Share on your network.** Other phones on the same Wi-Fi or hotspot
  can use the connection through a QR code. Port and username/password
  are yours to set. Blank means open, so set a password on networks you
  do not trust.
- **Routing and split tunneling.** Iranian and local sites can go
  direct, ads are blocked, and you choose which apps use the tunnel.
  Bypass LAN lives inside the routing settings.
- **IP cleanness.** Every exit is scored, with the full check list one
  tap away: safety score, risk, country, city, organization and ASN.
- **Speed test.** Delay, jitter, download and upload through the chain,
  with small data caps so a test does not eat your traffic.
- **Live traffic.** Speed and total counters with a graph, right on the
  main screen.
- **Session steps and log.** Every stage of the connection is shown in
  plain words, and a full log can be shared when something goes wrong.
- **English and پارسی.** Full Persian translation with Vazirmatn, proper
  RTL layout, and the lion and sun flag in the language picker.
- **Themes.** Dark, light, AMOLED true black, and system.
- **Updates.** The app checks GitHub releases, prereleases included, and
  offers the new APK when one is out. A Quick Settings tile connects and
  disconnects without opening the app.

## How it works

1. **Entry.** Aether opens a WARP tunnel over MASQUE (HTTP/2), with SNI
   and fingerprint choices that adapt to the network. The saved WARP
   identity is kept between sessions, so reconnects are fast.
2. **Exit.** Configs from the built-in list, your subscriptions, or your
   saved exits are checked through the entry. The first that answers,
   and proves the chosen country when one is set, becomes the exit.
3. **Tunnel.** Zeptun carries the phone traffic into the Xray core,
   which routes it through the exit chained behind the entry. If the
   exit stalls, a ready spare takes over. A pinned exit is never
   switched.

The config list is fetched through the tunnel and cached on the phone,
so a stale list still connects and refreshes in the background.

## Good to know

- While connected, two SOCKS ports listen on the phone itself: 11079
  for the full connection and 10819 for the WARP entry alone, both with
  no password. They stay on the device, but another app that knows a
  port can dial it and skip your routing and split tunneling choices.
- Local network sharing is on by default while connected, port 11080,
  no password until you set one. Anyone on the same Wi-Fi or hotspot
  who knows the address can use the connection. Turn it off or set
  credentials in Settings.
- With routing on, Iranian and local sites and addresses go direct,
  BitTorrent goes direct, ads and UDP to port 443 are blocked, and
  names for direct sites are resolved by the phone's own DNS. Everything
  else is resolved and carried through the chain.
- This is a public beta, in daily testing on a real network in Iran.
  Reports with a shared log help the most.

## Install

Download the APK from the
[releases page](https://github.com/justVisiting992/WayOut/releases) and
install it. arm64 phones only. Updates install over the old version and
keep your settings and saved WARP identity. Do not clear the app data:
that deletes the saved identity, and a fresh registration can be cut by
the network.

## Built on

WayOut stands on proven work by others, copied and adapted with credit:

- [PattNG](https://github.com/patterniha/PattNG) by patterniha: the
  tunnel methods, config checking, routing and DNS system.
- [Aether](https://github.com/CluvexStudio/Aether) by CluvexStudio, in
  patterniha's fork: the WARP MASQUE entry.
- [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite)
  with the Xray core: the proxy engine.
- [Zeptun](https://github.com/Noisemux/Zeptun) by Noisemux: the TUN
  layer, with hev-socks5-tunnel as fallback.
- [Bettbox](https://github.com/appshubcc/Bettbox): IP cleanness and the
  speed test design.
- Mullvad's TunnelMonitor: the stall watcher.
- Windscribe: the haptics.

Bundled components are fetched at build time at pinned versions:
AndroidLibXrayLite v26.12.6, Aether v2.4.0, Zeptun v1.1.3 and
hev-socks5-tunnel (hev-r4). Their license texts are in the
[`licenses/`](licenses/) folder.

## License

WayOut is free software under the GNU Affero General Public License
version 3. The full text is in the [`LICENSE`](LICENSE) file.
