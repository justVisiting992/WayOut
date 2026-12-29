<div align="center">

[English 🇬🇧](README.md) · [<img src="docs/lion-and-sun-flag.svg" width="22" alt="Lion and sun flag"> پارسی](README.fa.md) · [简体中文 🇨🇳](README.zh-CN.md) · [Русский 🇷🇺](README.ru.md)

<img src="docs/icon.png" width="128" alt="WayOut icon">

# WayOut

**Seamless connection, one tap.**

WARP only sits first in the exit country menu, but Automatic
chained stays the default: a WARP entry with your exit config
chained behind it, never dialed directly. In WARP only nothing is
chained, and the Cloudflare IP announces your approximate location,
so the exit country is not yours to choose.

[![Version](https://img.shields.io/badge/version-v0.9.21--beta-0ea472?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.21-beta)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=for-the-badge&labelColor=404040)](LICENSE)

![Entry](https://img.shields.io/badge/ENTRY-WARP-00838F?style=for-the-badge&labelColor=404040)
![Exit](https://img.shields.io/badge/EXIT-CHAINED_OR_WARP--ONLY-00C853?style=for-the-badge&labelColor=404040)
![Checked first](https://img.shields.io/badge/CHECKED--FIRST-THEN_SERVED-7B1FA2?style=for-the-badge&labelColor=404040)

![Android](https://img.shields.io/badge/Android-arm64--v8a_%2B_armeabi--v7a-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=404040)
![Languages](https://img.shields.io/badge/LANGUAGES-ENGLISH_%C2%B7_PARSI_%C2%B7_ZH_%C2%B7_RU-1E88E5?style=for-the-badge&labelColor=404040)
![Updates](https://img.shields.io/badge/UPDATES-VIA_GITHUB-FF9800?style=for-the-badge&labelColor=404040)

**[⬇️ Download](#download) · [📸 Screenshots](#screenshots) · [✨ Features](#features) · [🔗 How it works](#how-it-works) · [⚠️ Good to know](#good-to-know) · [❤️ Support](#support) · [🙏 Built on](#built-on)**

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

<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-arm64-v8a.apk"><img alt="Download WayOut v0.9.21-beta arm64-v8a APK" src="https://img.shields.io/badge/DOWNLOAD-arm64--v8a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>
<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-armeabi-v7a.apk"><img alt="Download WayOut v0.9.21-beta armeabi-v7a APK" src="https://img.shields.io/badge/DOWNLOAD-armeabi--v7a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

Android 10 (API 29) and up, arm64 and armv7 phones and tablets.
Each release carries two APKs: `arm64-v8a` for almost every phone
since 2015, and `armeabi-v7a` for older 32-bit ARM phones. If you
are not sure, try arm64 first; it refuses to install on a phone
that cannot run it, and then the armv7 one is yours. Android 10 is
the floor for both: the bundled cores are built for it, so an older
Android cannot install WayOut at all, armv7 or not. Older versions
live on the
**[releases page](https://github.com/justVisiting992/WayOut/releases)**.
Updates install over the old version and keep your settings and saved
WARP identity. Android only for now. Windows comes later and is
not published yet. The armv7 build is still unproven on a real
armv7 device.

Verify your download: every release APK is signed with the same
certificate, SHA-256 fingerprint
`b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6`.
Check it with `apksigner verify --print-certs WayOut-*.apk` from the
Android SDK build-tools. A different fingerprint is not a WayOut
release.

> [!CAUTION]
> Do not clear the app data. That deletes the saved WARP identity,
> and a fresh registration can be cut by the network.

## <a id="screenshots"></a>📸 Screenshots

| Dark | Light | AMOLED | پارسی |
|:---:|:---:|:---:|:---|
| <img src="docs/screenshots/01-main-dark.png" width="200"> | <img src="docs/screenshots/02-main-light.png" width="200"> | <img src="docs/screenshots/03-main-amoled.png" width="200"> | <img src="docs/screenshots/04-main-persian.png" width="200"> |

| Exit country | IP cleanness | Speed test | Session steps |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/05-exit-country.png" width="200"> | <img src="docs/screenshots/06-ip-cleanness.png" width="200"> | <img src="docs/screenshots/07-speed-test.png" width="200"> | <img src="docs/screenshots/08-session-steps.png" width="200"> |

## <a id="features"></a>✨ Features

| | Feature | What it does |
|:---:|---|---|
| 🚪 | **WARP entry roads** | MASQUE HTTP/2 and HTTP/3 with the STUN opener are tested equally, neither first by right. If the normal roads fail, WayOut tries forced IPv4 and IPv6, then a WireGuard escape. A remembered gateway goes first; if it is dead or handshakes but carries no data, WayOut scans and finds a new WARP gateway. |
| 👆 | **One tap connect** | Checked first, then served. Healthy entries and exits are auto-scanned and probed with real traffic; a heartbeat maintains the flow. Handshake or ping alone proves nothing. Four chained spares stay ready for a stall or Next exit. |
| 🌍 | **Exit choice** | WARP only first, Automatic chained by default, then countries, saved exits, subscriptions and single configs. A Saved pick stays picked across reopen and reconnect; if dead, it fails plainly. Iran always carries the lion and sun flag. |
| 🎮 | **WARP only and gaming** | No exit config chained; the Cloudflare IP announces your approximate location. Preferred protocol first, Automatic, MASQUE h2, MASQUE h3 or WireGuard, others follow and status names the one connected. Gaming measures UDP and tries another protocol only when poor or unknown. Saved split tunneling stays exact. |
| 📚 | **Subscriptions** | Add a subscription link or a single config by paste or QR scan. They join Automatic, or rotate inside themselves when selected. |
| 🛡️ | **VPN or proxy only** | Whole-phone VPN, or just a local SOCKS proxy with no VPN permission. |
| 🔒 | **Kill switch and always-on** | In VPN mode, traffic is held while searching, rotating or failed, instead of leaking direct. Always-on guidance opens Android VPN settings. Split-tunnel bypass apps stay direct by your choice. |
| 📶 | **Share on your network** | Other phones on the same Wi-Fi or hotspot join through a QR code. Port and username/password are yours to set. |
| 🧭 | **Routing and split tunneling** | Iranian and local sites can go direct, ads are blocked, you choose which apps use the tunnel. Bypass LAN lives inside routing. Names and addresses you write in manual bypass go direct. |
| 💧 | **IP cleanness** | Every exit is scored. The full check list is one tap away: safety score, risk, country, city, organization and ASN. |
| 🚀 | **Speed test** | Delay, jitter, download and upload through the chain. Light by default, about 18 MB total, or 20, 50, 100 or 500 MB download with half upload. Cost is stated before Start; changing exit or disconnecting resets the result. |
| 📈 | **Live traffic** | Speed and total counters with a graph, right on the main screen. |
| 🔌 | **Connections** | Every live connection shown with the app that owns it. |
| 📍 | **GPS spoofing** | Reports your GPS in the exit country while connected. Pick WayOut as the mock location app in Developer options. Proxy mode or split tunneling stands it down completely; disconnect restores your real location. |
| 🪜 | **Session steps and log** | Each connection stage in plain words, plus a full log to share. After proof, each established entry adds a protocol, IP and port rectangle. The ping chip measures only when tapped. |
| 🦁 | **English, پارسی, 简体中文, Русский** | Full Persian translation with Vazirmatn and proper RTL layout, plus Simplified Chinese and Russian written naturally, not word-swapped. First launch follows the phone language. |
| 🎨 | **Themes** | Dark, light, AMOLED true black, system, seven color accents and Material You. |
| 📐 | **Responsive layout** | One column on phones; landscape and tablets put the power key left and status, traffic and country in a scrollable right column. Short windows scroll instead of clipping. |
| 📣 | **Announcements** | The maintainer can push a one-time message to installed apps from a public file in this repository. It appears once, in your language, after connecting. No new release needed to announce. |
| 🔄 | **Updates and tile** | Checks GitHub releases, prereleases included, and offers the new APK. A Quick Settings tile connects without opening the app, and long-press opens the main window. |

## <a id="how-it-works"></a>🔗 How it works

```mermaid
flowchart LR
    A["📱 Your phone"] --> B["🚪 WARP entry<br/>MASQUE h2 + h3, WireGuard escape"]
    B --> C["🌍 Exit config<br/>checked, country proven"]
    C --> D["🌐 Internet"]
```

1. **Entry.** Aether opens a WARP tunnel over MASQUE. HTTP/2 and
   HTTP/3 are tested equally on a fresh network, neither first by
   right, and the carriers alternate. The HTTP/3 road carries the
   STUN opener: before the QUIC handshake, two ICE-style STUN
   binding requests open the UDP flow, so a firewall that drops an
   unrecognised UDP flow after a dozen packets lets the whole flow
   through. If a road greets fine and then blackholes, while the
   config list downloads or while configs are checked, WayOut
   flips to the other carrier by itself and retries, a bounded
   number of rounds. The carrier that carried real received
   traffic leads next time, and a list that downloads whole
   through the entry counts as that proof. SNI, fingerprint and
   proven IPv4 or IPv6 gateways adapt per network. The saved WARP
   identity is kept, so reconnects are fast. If the normal MASQUE
   roads fail, forced IPv4 and IPv6 are tried, then a WireGuard
   escape. A remembered gateway goes first; when it dies or ghosts,
   WayOut scans and finds a new WARP gateway.
2. **Exit.** Configs from the built-in list, your subscriptions, or
   your saved exits are checked through the entry. The first that
   answers, and proves the chosen country when one is set, becomes
   the exit. In WARP only there is no exit step at all. A config
   picked exactly inside Saved exits is used as picked, and fails
   plainly if dead.
3. **Tunnel.** Zeptun carries the phone traffic into the Xray core,
   which routes it through the exit chained behind the entry. If the
   exit stalls, a ready spare takes over. A pinned exit is never
   switched.

The config list is fetched through the tunnel and cached on the
phone, so a stale list still connects and refreshes in the
background.

## <a id="good-to-know"></a>⚠️ Good to know

> [!WARNING]
> Local network sharing is off by default. Turn it on in Settings
> when other devices should use the connection; it then listens on
> port 11080 while connected, with no password until you set one.
> Anyone on the same Wi-Fi or hotspot who knows the address can use
> it. Blank username and password means open, so set a password on
> networks you do not trust.

<details>
<summary><b>Ports and routing, the fine print</b></summary>

<br>

- While connected, two SOCKS ports listen on the phone itself: 11079
  for the full connection and 10819 for the WARP entry alone, both
  with no password. They stay on the device, but another app that
  knows a port can dial it and skip your routing and split tunneling
  choices.
- With routing on, Iranian and local sites and addresses go direct,
  BitTorrent goes direct, and ads and UDP to port 443 are blocked.
  Direct and manual bypass names stay inside the FakeDNS and
  domestic localhost scope and resolve on the phone. Everything
  else resolves through the exit, or through WARP in WARP only,
  with Google DoH as the remote road. There is no selected DNS
  setting to pick.

</details>

## <a id="support"></a>❤️ Support Me

WayOut is free and independent, made by one developer. Keeping it
alive takes a lot of time and effort. If it helped you, please
consider a donation.

| Coin | Network | Address |
|---|---|---|
| USDT | TRC20 | `TM1af8sE86r61wqwpuicD46EK622FWDnut` |
| USDT | BEP20 | `0xfbd156D521455C7438BB13112dDaEF7dD172a3e2` |
| TON (GRAM) | TON | `UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5` |

Check the network before sending. Crypto sent on the wrong network
can be lost for good.

## <a id="built-on"></a>🙏 Built on

WayOut stands on proven work by others, copied and adapted with
credit:

| Project | What WayOut takes from it |
|---|---|
| [PattNG](https://github.com/patterniha/PattNG) by patterniha | Tunnel methods, config checking, routing and DNS system |
| [Aether](https://github.com/CluvexStudio/Aether) by CluvexStudio, in patterniha's fork | The WARP entry, MASQUE and WireGuard |
| [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite) with the Xray core | The proxy engine |
| [Zeptun](https://github.com/Noisemux/Zeptun) by Noisemux | The TUN layer, hev-socks5-tunnel as fallback |
| [Bettbox](https://github.com/appshubcc/Bettbox) | IP cleanness, the speed test design and the Connections view |
| Mullvad's TunnelMonitor | The stall watcher |
| Windscribe | The haptics, kill switch, always-on and GPS spoofing model |

Bundled components are fetched at build time at pinned versions:
AndroidLibXrayLite v26.12.20, Aether v2.5.4, Zeptun v1.1.3 and
hev-socks5-tunnel 2.20.0 (hev-r6). The QR scanner uses AndroidX
CameraX 1.5.3 and ZXing core 3.5.4, and the fonts are Vazirmatn
and Rajdhani. Their license texts are in the
[`licenses/`](licenses/) folder.

## 🔨 Build from source

You need JDK 17 and the Android SDK (platform 35, build-tools
35.0.0). The Gradle wrapper is committed, so no Gradle install is
needed.

```sh
git clone https://github.com/justVisiting992/WayOut.git
cd WayOut
./scripts/fetch-cores.sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

`scripts/fetch-cores.sh` downloads the pinned native cores listed
in [`scripts/pins.env`](scripts/pins.env), checks each one against
its sha256 pin, and places them where the build expects them:
`app/libs/libv2ray.aar` for AndroidLibXrayLite, and
`libaether.so`, `libzeptun.so`, `libzeptun-jni.so` and
`libhev-socks5-tunnel.so` under
`app/src/main/jniLibs/arm64-v8a/` and
`app/src/main/jniLibs/armeabi-v7a/`. It also downloads the current
Collector exit list into `app/src/main/assets/mixed_seed.txt`, the
built-in seed list a fresh install falls back to when its first
list download fails. Those files are gitignored and
never committed. The same script runs in CI, so a local build and
the GitHub Actions build bundle the exact same cores. The debug
APKs land at `app/build/outputs/apk/debug/`, one per ABI. Release
builds are signed in GitHub Actions only; a local release build
without the keystore stays unsigned on purpose.

## 📄 License

WayOut is free software under the GNU Affero General Public License
version 3. The full text is in the [`LICENSE`](LICENSE) file.

<div align="center">

**WayOut** · seamless connection, one tap · [⬆️ Back to top](#wayout)

ساخته شده با عشق ♥️ در ایران

Made with love in Iran

</div>
