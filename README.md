<div align="center">

[English 🇬🇧](README.md) · [<img src="docs/lion-and-sun-flag.svg" width="22" alt="Lion and sun flag"> پارسی](README.fa.md) · [简体中文 🇨🇳](README.zh-CN.md) · [Русский 🇷🇺](README.ru.md)

<img src="docs/icon.png" width="128" alt="WayOut icon">

# WayOut

**Seamless connection, one tap.**

WayOut is an Android app for reaching the open internet on filtered
networks, especially in Iran, with one tap. By default (Automatic),
traffic goes through a WARP entry, then a checked exit config that
is reached only through WARP, never dialed directly. Or choose
WARP-only, where traffic exits through WARP alone, with an
approximate Cloudflare location and no country choice.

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

No config hunting: in Automatic, connect opens the WARP entry, loads
the config list through the tunnel, and checks configs in random
order. The first that answers becomes your exit, after proving its
country if you chose one. You can still pick a config by hand.

> [!IMPORTANT]
> This is a public beta, in daily testing on a real network in Iran.
> Reports with a shared log help the most.

## <a id="download"></a>⬇️ Download

<div align="center">

<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-arm64-v8a.apk"><img alt="Download WayOut v0.9.21-beta arm64-v8a APK" src="https://img.shields.io/badge/DOWNLOAD-arm64--v8a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>
<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-armeabi-v7a.apk"><img alt="Download WayOut v0.9.21-beta armeabi-v7a APK" src="https://img.shields.io/badge/DOWNLOAD-armeabi--v7a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

WayOut needs Android 10 (API 29) or newer, on arm64 or armv7 phones
and tablets; the bundled cores set that floor for both APKs, so it
cannot install on older Android at all. Each release has two APKs: choose `arm64-v8a` for almost
every phone since 2015, `armeabi-v7a` for older 32-bit ARM phones.
Unsure? Try arm64 first: it refuses to install where it cannot run,
and then armv7 is right. Older versions are on the
**[releases page](https://github.com/justVisiting992/WayOut/releases)**.
Updates install over the old version, keeping settings and your
saved WARP identity.

Android only for now: Windows comes later and is not published yet,
and the armv7 build is not yet proven on a real armv7 device.

Every release APK uses the same signing certificate, SHA-256
fingerprint
`b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6`.
Verify with `apksigner verify --print-certs WayOut-*.apk` (Android
SDK build-tools); a different fingerprint is not a WayOut release.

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
| 🚪 | **WARP entry roads** | MASQUE HTTP/2 and HTTP/3 are tested equally, no preference; HTTP/3 uses an automatic STUN and QUIC v2 opener for strict firewalls. If normal roads fail: forced IPv4 and IPv6, then a WireGuard escape. A WireGuard road that last carried real traffic on this network goes first next time. A remembered gateway goes first; if it is dead or carries no data, WayOut scans and finds a new WARP gateway. |
| 👆 | **One tap connect** | Entries and exits are checked before use: WayOut scans for healthy ones, probes with real traffic, and a heartbeat keeps flow going. A handshake or ping alone is never proof. Four spare chained exits stay ready for a stall or your next-exit request. |
| 🌍 | **Exit choice** | Automatic (default), WARP-only, a country, a saved exit, a subscription, or a single config. A Saved pick stays picked across reopen and reconnect; if dead, WayOut says so plainly instead of quietly switching. Iran always shows the lion and sun flag. |
| 🎮 | **WARP only and gaming** | No exit config behind WARP, so location comes from the Cloudflare IP and is only approximate. Prefer Automatic, MASQUE h2, MASQUE h3, or WireGuard: preference first, others on failure, status naming what connected. Gaming mode measures UDP and tries another protocol only if poor or unknown. Saved split tunneling stays exactly as set. |
| 📚 | **Subscriptions** | Paste or QR-scan a subscription link or single config. Added configs join the Automatic pool; selecting one subscription rotates through its configs. |
| 🛡️ | **VPN or proxy only** | Whole-phone VPN, or local SOCKS proxy only, no VPN permission needed. |
| 🔒 | **Kill switch and always-on** | In VPN mode, traffic is held while searching, switching exits, or failed, never leaking directly. Always-on guidance opens Android VPN settings. Split-tunneling bypass apps stay direct, as chosen. |
| 📶 | **Share on your network** | Other phones on the same Wi-Fi or hotspot join by QR code; you choose port, username, and password. |
| 🧭 | **Routing and split tunneling** | Iranian and local sites can go direct; ads are blocked. Choose which apps use the tunnel. Includes Bypass LAN; manual bypass names and addresses also go direct. |
| 💧 | **IP cleanness** | Every exit IP is scored; one tap shows the full check: safety score, risk, country, city, organization, ASN. |
| 🚀 | **Speed test** | Delay, jitter, download, and upload through your connection. Light default: about 18 MB total. Bigger tests: 20, 50, 100, or 500 MB down, half as much up. Data cost shows before Start; changing exit or disconnecting clears the result. |
| 📈 | **Live traffic** | Current speed, total traffic, and a graph on the main screen. |
| 🔌 | **Connections** | Every live connection, with its owning app. |
| 📍 | **GPS spoofing** | While connected, reported GPS sits in the exit country; pick WayOut as mock location app in Developer options. Proxy mode and split tunneling turn it off completely; disconnecting restores real location. |
| 🪜 | **Session steps and log** | Each connection stage in plain words, plus a shareable full log. Once proven, entry protocol, IP, and port are recorded per carrying entry. Ping runs only when tapped. |
| 🦁 | **English, پارسی, 简体中文, Русский** | Full Persian with Vazirmatn font and proper right-to-left layout; natural Simplified Chinese and Russian, not word-swapped. First launch follows your phone language. |
| 🎨 | **Themes** | Dark, light, AMOLED true black, or system; seven color accents plus Material You. |
| 📐 | **Responsive layout** | Phones: one column. Landscape and tablets: connect button left, status, traffic, and country scrolling right. Short windows scroll instead of cutting content. |
| 📣 | **Announcements** | A one-time maintainer message to installed apps, from a public file in this repository, shown once in your language after connecting, no new release needed. |
| 🔄 | **Updates and tile** | Checks GitHub releases, prereleases included, and offers new APKs. Quick Settings tile connects without opening the app; long-press opens the main window. |

## <a id="how-it-works"></a>🔗 How it works

```mermaid
flowchart LR
    A["📱 Your phone"] --> B["🚪 WARP entry<br/>MASQUE h2 + h3, WireGuard escape"]
    B --> C["🌍 Exit config<br/>checked, country proven"]
    C --> D["🌐 Internet"]
```

1. **Entry.** Aether opens the WARP tunnel over MASQUE. On a fresh
   network, HTTP/2 and HTTP/3 are tested equally, no preference, and
   the carriers take turns. HTTP/3 starts with an automatic opener:
   STUN binding requests and a QUIC v2 bait packet before the QUIC
   handshake open the UDP flow, so firewalls that drop an
   unrecognised flow after about a dozen packets let the opened flow
   through whole. If a road answers
   then goes silent during list download or config checks, WayOut
   switches carrier and retries, for bounded rounds. The carrier that
   last carried real received traffic goes first next time; a config
   list downloaded whole through the entry counts as that proof. SNI,
   fingerprint, and proven IPv4 or IPv6 gateways adapt per network,
   and your saved WARP identity keeps reconnects fast. If normal
   MASQUE roads fail: forced IPv4 and IPv6, then a WireGuard escape.
   A remembered gateway goes first; dead or data-less, WayOut scans
   and finds a new WARP gateway.
2. **Exit.** Configs from the built-in list, subscriptions, or saved
   exits are checked through the WARP entry; the first that answers
   becomes the exit, proving its country first if you chose one.
   WARP-only has no exit step. An exact Saved pick is used as picked
   and fails plainly if dead.
3. **Tunnel.** Zeptun carries phone traffic into the Xray core, which
   routes it through the exit config chained behind WARP. A stalled
   exit hands over to a ready spare; a pinned exit is never switched.

The config list is fetched through the tunnel and cached, so even an
old list can connect you while it refreshes in the background.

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

- While connected, two passwordless SOCKS ports listen on the phone:
  11079 (full connection) and 10819 (WARP entry alone). They stay on
  device, but an app that knows a port can use it and skip your
  routing and split tunneling choices.
- With routing on, Iranian and local sites and addresses go direct,
  as does BitTorrent. Ads and UDP to port 443 are blocked. Direct and
  manual bypass names stay in the FakeDNS and domestic localhost
  scope and resolve on the phone; everything else resolves through
  the exit, or WARP in WARP-only mode, via Google DoH. There is no
  selected DNS setting to pick.

</details>

## <a id="support"></a>❤️ Support Me

WayOut is free, independent, and made by one developer. Keeping it
alive takes much time and effort, so if it helped you, please
consider a donation.

| Coin | Network | Address |
|---|---|---|
| USDT | TRC20 | `TM1af8sE86r61wqwpuicD46EK622FWDnut` |
| USDT | BEP20 | `0xfbd156D521455C7438BB13112dDaEF7dD172a3e2` |
| TON (GRAM) | TON | `UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5` |

Check the network before sending: crypto on the wrong network can be
lost for good.

## <a id="built-on"></a>🙏 Built on

Built on proven work by others, copied and adapted with credit:

| Project | What WayOut uses from it |
|---|---|
| [PattNG](https://github.com/patterniha/PattNG) by patterniha | Tunnel methods, config checking, routing and DNS system |
| [Aether](https://github.com/CluvexStudio/Aether) by CluvexStudio, in patterniha's fork | The WARP entry, MASQUE and WireGuard |
| [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite) with the Xray core | The proxy engine |
| [Zeptun](https://github.com/Noisemux/Zeptun) by Noisemux | The TUN layer, hev-socks5-tunnel as fallback |
| [Bettbox](https://github.com/appshubcc/Bettbox) | IP cleanness, the speed test design and the Connections view |
| Mullvad's TunnelMonitor | The stall watcher |
| Windscribe | The haptics, kill switch, always-on and GPS spoofing model |

Bundled components are fetched at build time, pinned:
AndroidLibXrayLite v26.12.20, Aether v2.5.4, Zeptun v1.1.3,
hev-socks5-tunnel 2.20.0 (hev-r6). QR scanning uses AndroidX CameraX
1.5.3 and ZXing core 3.5.4; fonts are Vazirmatn and Rajdhani.
Licenses are in [`licenses/`](licenses/).

## 🔨 Build from source

Needs JDK 17 and the Android SDK (platform 35, build-tools 35.0.0).
The Gradle wrapper is included; no Gradle install needed.

```sh
git clone https://github.com/justVisiting992/WayOut.git
cd WayOut
./scripts/fetch-cores.sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

`scripts/fetch-cores.sh` downloads the pinned native cores in
[`scripts/pins.env`](scripts/pins.env), checks each against its
sha256 pin, and places them for the build: AndroidLibXrayLite to
`app/libs/libv2ray.aar`; `libaether.so`, `libzeptun.so`,
`libzeptun-jni.so`, and `libhev-socks5-tunnel.so` under
`app/src/main/jniLibs/arm64-v8a/` and
`app/src/main/jniLibs/armeabi-v7a/`. It also downloads the current
Collector exit list to `app/src/main/assets/mixed_seed.txt`, the
built-in seed a fresh install falls back to if its first list
download fails. All downloads are gitignored, never committed.

CI runs the same script, so local and GitHub Actions builds bundle
exactly the same cores. Debug APKs land in
`app/build/outputs/apk/debug/`, one per ABI. Releases are signed in
GitHub Actions only; a local release build without the keystore
stays unsigned on purpose.

## 📄 License

Free software under the GNU Affero General Public License version 3;
full text in [`LICENSE`](LICENSE).

<div align="center">

**WayOut** · seamless connection, one tap · [⬆️ Back to top](#wayout)

ساخته شده با عشق ♥️ در ایران

Made with love in Iran

</div>
