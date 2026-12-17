<div align="center">

| [English](README.md) | [<img src="docs/lion-and-sun-flag.svg" width="22" alt="Lion and sun flag"> پارسی](README.fa.md) |
| :---: | :---: |

<img src="docs/icon.png" width="128" alt="WayOut icon">

# WayOut

**Seamless connection, one tap.**

A WARP entry over MASQUE, your proxy config chained behind it as the
exit. The exit is never dialed directly. Everything passes through
the entry first.

[![Version](https://img.shields.io/badge/version-v0.9.15--beta-0ea472?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.15-beta)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=for-the-badge&labelColor=404040)](LICENSE)

![Entry](https://img.shields.io/badge/ENTRY-WARP_MASQUE-00838F?style=for-the-badge&labelColor=404040)
![Exit](https://img.shields.io/badge/EXIT-CHAINED_CONFIGS-00C853?style=for-the-badge&labelColor=404040)
![Checked first](https://img.shields.io/badge/CHECKED--FIRST-THEN_SERVED-7B1FA2?style=for-the-badge&labelColor=404040)

![Android](https://img.shields.io/badge/Android-arm64--v8a-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=404040)
![Languages](https://img.shields.io/badge/LANGUAGES-ENGLISH_%C2%B7_PARSI-1E88E5?style=for-the-badge&labelColor=404040)
![Updates](https://img.shields.io/badge/UPDATES-VIA_GITHUB-FF9800?style=for-the-badge&labelColor=404040)

**[⬇️ Download](#download) · [📸 Screenshots](#screenshots) · [✨ Features](#features) · [🔗 How it works](#how-it-works) · [⚠️ Good to know](#good-to-know) · [🙏 Built on](#built-on)**

</div>

---

Press connect. WayOut brings the entry up, loads the config list
through the tunnel, checks configs in random order, and the first one
that answers serves. If you picked a country, the exit country is
proven before it serves. No config browsing, no picking by hand
unless you want to.

> [!IMPORTANT]
> This is a public beta, in daily testing on a real network in Iran.
> Reports with a shared log help the most.

## <a id="download"></a>⬇️ Download

<div align="center">

<a href="https://github.com/justVisiting992/WayOut/releases/tag/v0.9.15-beta"><img alt="Download WayOut v0.9.15-beta APK" src="https://img.shields.io/badge/DOWNLOAD-v0.9.15--beta_APK-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

Android 10 (API 29) and up, arm64 phones only. Older versions live on the
**[releases page](https://github.com/justVisiting992/WayOut/releases)**.
Updates install over the old version and keep your settings and saved
WARP identity.

> [!CAUTION]
> Do not clear the app data. That deletes the saved WARP identity,
> and a fresh registration can be cut by the network.

## <a id="screenshots"></a>📸 Screenshots

| Dark | Light | AMOLED | پارسی |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/01-main-dark.png" width="200"> | <img src="docs/screenshots/02-main-light.png" width="200"> | <img src="docs/screenshots/03-main-amoled.png" width="200"> | <img src="docs/screenshots/04-main-persian.png" width="200"> |

| Exit country | IP cleanness | Speed test | Session steps |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/05-exit-country.png" width="200"> | <img src="docs/screenshots/06-ip-cleanness.png" width="200"> | <img src="docs/screenshots/07-speed-test.png" width="200"> | <img src="docs/screenshots/08-session-steps.png" width="200"> |

## <a id="features"></a>✨ Features

| | Feature | What it does |
|:---:|---|---|
| 🚪 | **Two entry roads** | MASQUE HTTP/2 and HTTP/3 with the STUN opener are tested equally, neither first by right. A road that greets then blackholes flips to the other carrier by itself: list download, config checking, network handover and exit switching included. |
| 👆 | **One tap connect** | Checked first, then served. Four spare exits stay ready, so a stall or the Next exit button switches at once. The power key answers in the press itself: disconnect reads off at once while teardown runs behind it, and repeated pushes always land on the last one. |
| 🌍 | **Exit choice** | Automatic, any country found in the list, your saved exits, or your own subscriptions and single configs. Star to save, pin to keep. |
| 📚 | **Subscriptions** | Add a subscription link or a single config by paste or QR scan. They join Automatic, or rotate inside themselves when selected. |
| 🛡️ | **VPN or proxy only** | Whole-phone VPN, or just a local SOCKS proxy with no VPN permission. |
| 🔒 | **Kill switch and always-on** | In VPN mode, traffic is held while searching, rotating or failed, instead of leaking direct. Always-on guidance opens Android VPN settings. Split-tunnel bypass apps stay direct by your choice. |
| 📶 | **Share on your network** | Other phones on the same Wi-Fi or hotspot join through a QR code. Port and username/password are yours to set. |
| 🧭 | **Routing and split tunneling** | Iranian and local sites can go direct, ads are blocked, you choose which apps use the tunnel. Bypass LAN lives inside routing. |
| 💧 | **IP cleanness** | Every exit is scored. The full check list is one tap away: safety score, risk, country, city, organization and ASN. |
| 🚀 | **Speed test** | Delay, jitter, download and upload through the chain. Light by default, about 18 MB in total, or pick 20, 50, 100 or 500 MB download with half that upload, exact caps, cost stated before Start. The animated gauge draws download and upload as two glowing curves in their legend colors and finishes on DONE with both results on the scale. Closing and reopening the menu keeps a running or finished test. Changing the exit or disconnecting resets it, so old numbers never stand under a new exit. |
| 📈 | **Live traffic** | Speed and total counters with a graph, right on the main screen. |
| 🪜 | **Session steps and log** | Every stage of the connection in plain words, and a full log to share when something goes wrong. |
| 🦁 | **English and پارسی** | Full Persian translation with Vazirmatn, proper RTL layout, lion and sun flag in the language picker. |
| 🎨 | **Themes** | Dark, light, AMOLED true black, system, seven color accents and Material You. |
| 📐 | **Responsive layout** | One column on phones. On landscape and tablets the power key sits left, with status, traffic and country in a scrollable right column. Logical heights never shrink to fit; short windows scroll instead of clipping. Rotating keeps open menus, unsaved settings, pasted links, scroll and expansion where they were. |
| 🔄 | **Updates and tile** | Checks GitHub releases, prereleases included, and offers the new APK. A Quick Settings tile connects without opening the app, and long-press opens the main window. |

## <a id="how-it-works"></a>🔗 How it works

```mermaid
flowchart LR
    A["📱 Your phone"] --> B["🚪 WARP entry<br/>MASQUE HTTP/2 + HTTP/3 STUN"]
    B --> C["🌍 Exit config<br/>checked, country proven"]
    C --> D["🌐 Internet"]
```

1. **Entry.** Aether opens a WARP tunnel over MASQUE. HTTP/2 leads
   on a fresh network. The fallback is the newer HTTP/3 road with
   the STUN opener: before the QUIC handshake, two ICE-style STUN
   binding requests open the UDP flow, so a firewall that drops an
   unrecognised UDP flow after a dozen packets lets the whole flow
   through. If a road greets fine and then blackholes, while the
   config list downloads or while configs are checked, WayOut
   flips to the other carrier by itself and retries, a bounded
   number of rounds. The carrier that carried real received
   traffic leads next time, and a list that downloads whole
   through the entry counts as that proof. SNI, fingerprint and
   proven IPv4 or IPv6 gateways adapt per network. The saved WARP
   identity is kept, so reconnects are fast.
2. **Exit.** Configs from the built-in list, your subscriptions, or
   your saved exits are checked through the entry. The first that
   answers, and proves the chosen country when one is set, becomes
   the exit.
3. **Tunnel.** Zeptun carries the phone traffic into the Xray core,
   which routes it through the exit chained behind the entry. If the
   exit stalls, a ready spare takes over. A pinned exit is never
   switched.

The config list is fetched through the tunnel and cached on the
phone, so a stale list still connects and refreshes in the
background.

## <a id="good-to-know"></a>⚠️ Good to know

> [!WARNING]
> Local network sharing is on by default while connected, port
> 11080, no password until you set one. Anyone on the same Wi-Fi or
> hotspot who knows the address can use the connection. Turn it off
> or set credentials in Settings. Blank username and password means
> open, so set a password on networks you do not trust.

<details>
<summary><b>Ports and routing, the fine print</b></summary>

<br>

- While connected, two SOCKS ports listen on the phone itself: 11079
  for the full connection and 10819 for the WARP entry alone, both
  with no password. They stay on the device, but another app that
  knows a port can dial it and skip your routing and split tunneling
  choices.
- With routing on, Iranian and local sites and addresses go direct,
  BitTorrent goes direct, ads and UDP to port 443 are blocked, and
  names for direct sites are resolved by the phone's own DNS.
  Everything else is resolved and carried through the chain.

</details>

## <a id="built-on"></a>🙏 Built on

WayOut stands on proven work by others, copied and adapted with
credit:

| Project | What WayOut takes from it |
|---|---|
| [PattNG](https://github.com/patterniha/PattNG) by patterniha | Tunnel methods, config checking, routing and DNS system |
| [Aether](https://github.com/CluvexStudio/Aether) by CluvexStudio, in patterniha's fork | The WARP MASQUE entry |
| [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite) with the Xray core | The proxy engine |
| [Zeptun](https://github.com/Noisemux/Zeptun) by Noisemux | The TUN layer, hev-socks5-tunnel as fallback |
| [Bettbox](https://github.com/appshubcc/Bettbox) | IP cleanness and the speed test design |
| Mullvad's TunnelMonitor | The stall watcher |
| Windscribe | The haptics, kill switch and always-on model |

Bundled components are fetched at build time at pinned versions:
AndroidLibXrayLite v26.12.15, Aether v2.5.2, Zeptun v1.1.3 and
hev-socks5-tunnel 2.20.0 (hev-r6). Their license texts are in the
[`licenses/`](licenses/) folder.

## 📄 License

WayOut is free software under the GNU Affero General Public License
version 3. The full text is in the [`LICENSE`](LICENSE) file.

<div align="center">

**WayOut** · seamless connection, one tap · [⬆️ Back to top](#wayout)

</div>
