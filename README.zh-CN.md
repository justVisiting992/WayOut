<div align="center">

[English 🇬🇧](README.md) · [<img src="docs/lion-and-sun-flag.svg" width="22" alt="Lion and sun flag"> پارسی](README.fa.md) · [简体中文 🇨🇳](README.zh-CN.md) · [Русский 🇷🇺](README.ru.md)

<img src="docs/icon.png" width="128" alt="WayOut 图标">

# WayOut

**点一下，就连上。**

入口是 WARP 隧道，代理配置串在它后面做出口，也可以只走 WARP。
出口永远不会被直连，所有流量都先经过入口。

[![Version](https://img.shields.io/badge/version-v0.9.21--beta-0ea472?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.21-beta)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=for-the-badge&labelColor=404040)](LICENSE)

![Entry](https://img.shields.io/badge/ENTRY-WARP-00838F?style=for-the-badge&labelColor=404040)
![Exit](https://img.shields.io/badge/EXIT-CHAINED_OR_WARP--ONLY-00C853?style=for-the-badge&labelColor=404040)
![Checked first](https://img.shields.io/badge/CHECKED--FIRST-THEN_SERVED-7B1FA2?style=for-the-badge&labelColor=404040)

![Android](https://img.shields.io/badge/Android-arm64--v8a_%2B_armeabi--v7a-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=404040)
![Languages](https://img.shields.io/badge/LANGUAGES-ENGLISH_%C2%B7_PARSI_%C2%B7_ZH_%C2%B7_RU-1E88E5?style=for-the-badge&labelColor=404040)
![Updates](https://img.shields.io/badge/UPDATES-VIA_GITHUB-FF9800?style=for-the-badge&labelColor=404040)

**[⬇️ 下载](#download) · [📸 截图](#screenshots) · [✨ 功能](#features) · [🔗 工作原理](#how-it-works) · [⚠️ 注意事项](#good-to-know) · [❤️ 支持我](#support) · [🙏 致谢](#built-on)**

</div>

---

点一下连接就行。WayOut 会先把入口拉起来，通过隧道加载配置列表，
按随机顺序逐个检测配置，第一个能通的就直接上岗服务。如果你选了
某个国家，还会先验证出口确实在那个国家，才让它接流量。不用自己
翻配置、挑配置，除非你就想自己挑。

> [!IMPORTANT]
> 这是公开测试版，每天都在伊朗的真实网络上实测。如果你遇到问题，
> 附上分享出来的日志，帮我定位问题最有用。

## <a id="download"></a>⬇️ 下载

<div align="center">

<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-arm64-v8a.apk"><img alt="Download WayOut v0.9.21-beta arm64-v8a APK" src="https://img.shields.io/badge/DOWNLOAD-arm64--v8a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>
<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-armeabi-v7a.apk"><img alt="Download WayOut v0.9.21-beta armeabi-v7a APK" src="https://img.shields.io/badge/DOWNLOAD-armeabi--v7a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

支持 Android 10（API 29）及以上，arm64 和 armv7 的手机和平板都行。
每个版本有两个 APK：`arm64-v8a` 适用于 2015 年以来几乎所有手机，
`armeabi-v7a` 适用于更老的 32 位 ARM 手机。不确定选哪个，就先试
arm64；装不上的手机会直接拒绝安装，那时再换 armv7 版。两个版本
的门槛都是 Android 10，因为内置核心就是为它构建的；系统比这更老
的话，不管是不是 armv7，都装不了 WayOut。旧版本在
**[发布页面](https://github.com/justVisiting992/WayOut/releases)**。
新版本可以直接覆盖安装旧版本，设置和保存的 WARP 身份都会保留。
目前只有 Android 版，Windows 版以后再来，还没有发布。armv7 版
也还没有在真正的 armv7 设备上验证过。

下载后可以验一下真伪：每个版本的 APK 都用同一张证书签名，
SHA-256 指纹是
`b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6`。
用 Android SDK build-tools 里的
`apksigner verify --print-certs WayOut-*.apk` 就能查。指纹对不上，
就不是 WayOut 的正式发布。

> [!CAUTION]
> 不要清除应用数据。那样会删掉保存的 WARP 身份，而重新注册很可能
> 被网络掐断。

## <a id="screenshots"></a>📸 截图

| 深色 | 浅色 | AMOLED | پارسی |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/01-main-dark.png" width="200"> | <img src="docs/screenshots/02-main-light.png" width="200"> | <img src="docs/screenshots/03-main-amoled.png" width="200"> | <img src="docs/screenshots/04-main-persian.png" width="200"> |

| 出口国家 | IP 纯净度 | 速度测试 | 连接步骤 |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/05-exit-country.png" width="200"> | <img src="docs/screenshots/06-ip-cleanness.png" width="200"> | <img src="docs/screenshots/07-speed-test.png" width="200"> | <img src="docs/screenshots/08-session-steps.png" width="200"> |

## <a id="features"></a>✨ 功能

| | 功能 | 说明 |
|:---:|---|---|
| 🚪 | **入口线路** | MASQUE 的 HTTP/2 和带 STUN opener 的 HTTP/3 会同等测试，谁也不优先。普通线路走不通时，依次强制 IPv4、强制 IPv6，最后用 WireGuard 脱困。先试记住的网关；记住的死了，或者只握手不传数据，才重新扫描找新的 WARP 网关。 |
| 👆 | **一键连接** | 先检测，通过了才上岗。健康的入口和出口会自动扫描并用真实流量探活，心跳维持通路；只握手或 ping 通不算证明。链式模式备好四个出口，卡住或点「下一个出口」立刻换上。 |
| 🌍 | **出口任选** | 国家菜单第一项是仅 WARP，默认自动链式连接；之后是各国、已保存出口、订阅和单个配置。「已保存」里选定的配置重开应用和下次连接都保持，连不上就直接说明。伊朗国旗用狮子与太阳图案。 |
| 🎮 | **仅 WARP 与游戏模式** | 不链式连接出口配置，Cloudflare IP 显示大致位置。偏好协议先试，自动、MASQUE h2、MASQUE h3 或 WireGuard；失败后其他协议跟上，状态写明实际用的哪一个。游戏模式用 UDP 测线路，差或测不出来才换协议，分应用代理设置原样保留。 |
| 📚 | **订阅** | 粘贴或扫码就能添加订阅链接或单个配置。它们会加入自动模式；选中某个订阅时，就只在它内部轮换。 |
| 🛡️ | **VPN 或纯代理** | 要么全手机走 VPN，要么只开本地 SOCKS 代理，连 VPN 权限都不用给。 |
| 🔒 | **Kill switch 与常开 VPN** | VPN 模式下，搜索、轮换或连接失败时流量会被拦住，不会裸奔直连。常开 VPN 的引导会直接打开 Android 的 VPN 设置。你在分应用代理里放行的应用，按你的选择继续直连。 |
| 📶 | **局域网共享** | 同一个 Wi-Fi 或热点下的其他手机，扫个二维码就能借你的连接上网。端口和用户名、密码都可以自己设。 |
| 🧭 | **路由与分应用代理** | 伊朗和本地网站可以直连，广告会被拦截，哪些应用走隧道由你决定。局域网直连就在路由设置里面。还能手动添加绕过条目，一行一个 IP、CIDR、域名或 SNI，这些地址直连，不进隧道。 |
| 💧 | **IP 纯净度** | 每个出口都有评分。点一下就能看完整检测清单：安全分、风险、国家、城市、组织和 ASN。 |
| 🚀 | **速度测试** | 通过整条链路测延迟、抖动、下载和上传。默认约 18 MB，也可以选 20、50、100 或 500 MB 下载配一半上传，开始前说清流量成本。换出口或断开会重置结果。 |
| 📈 | **实时流量** | 速度和总量计数带图表，就在主屏幕上。 |
| 🔌 | **连接列表** | 「连接」页按应用列出当前正在走的连接，哪个应用在连什么，一眼能看到。 |
| 📍 | **GPS 模拟** | 连接时把 GPS 位置模拟到出口所在国家，需要把 WayOut 设为模拟位置应用。分应用代理或纯代理模式下自动停用，断开后恢复真实位置。 |
| 🪜 | **连接步骤与日志** | 每个阶段都用大白话写清楚，出问题时可分享完整日志。连接建立后，每次入口变化都会追加协议、IP 和端口状态框。Ping 标签点一下才测。 |
| 🦁 | **English、پارسی、简体中文、Русский** | 波斯语完整翻译，用 Vazirmatn 字体和正确的 RTL 布局；简体中文和俄语也都是自然的人话，不是逐词硬译。首次启动会跟随手机语言。 |
| 🎨 | **主题** | 深色、浅色、AMOLED 纯黑、跟随系统，七种强调色，还有 Material You。 |
| 📐 | **自适应布局** | 手机单列；横屏和平板上电源键在左，状态、流量和国家在右列滚动。窗口太矮就滚动，不裁切。 |
| 📣 | **公告** | 维护者可以通过本仓库里的一个公开文件，给已安装的应用推送一次性消息。连接成功后，它会以你的语言出现一次。发公告不用发新版本。 |
| 🔄 | **更新与快捷磁贴** | 检查 GitHub 发布（包括预发布版），有新 APK 就提示你。快捷设置磁贴不用打开应用就能连接，长按则打开主窗口。 |

## <a id="how-it-works"></a>🔗 工作原理

```mermaid
flowchart LR
    A["📱 你的手机"] --> B["🚪 WARP 入口<br/>MASQUE h2/h3 · WireGuard 脱困"]
    B --> C["🌍 出口配置<br/>已检测，国家已验证"]
    C --> D["🌐 互联网"]
```

1. **入口。** Aether 通过 MASQUE 打开一条 WARP 隧道。在新网络上，
   HTTP/2 和 HTTP/3 同等测试，谁也不优先，两种载体轮流上。
   HTTP/3 这条路带 STUN opener：在 QUIC 握手之前，先发两个
   ICE 风格的 STUN binding 请求把 UDP 流打开，这样那种「不认识
   的 UDP 流发十几个包就掐掉」的防火墙，就会放整条流过去。如果
   某条路打招呼没问题、随后却变黑洞，不管是在下载配置列表时还
   是检测配置时，WayOut 都会自己切到另一条载体重试，轮数有上限。
   真正承载过下行流量的载体，下次会优先；配置列表完整地通过入口
   下载下来，也算这种证明。SNI、指纹以及已验证的 IPv4 或 IPv6
   网关，都会按每个网络自适应。保存的 WARP 身份会一直留着，
   所以重连很快。普通 MASQUE 线路走不通时，依次强制 IPv4、
   强制 IPv6，最后用 WireGuard 脱困。先试记住的网关；它死了
   或只握手不传数据时，WayOut 会扫描并找到新的 WARP 网关。
2. **出口。** 内置列表、你的订阅或收藏出口里的配置，都会通过入口
   逐个检测。第一个能通的（如果设了国家，还要证明自己在那个
   国家）就成为出口。仅 WARP 时没有出口这一步。在「已保存」
   里选定的配置就按选定的用，连不上时直接说明。
3. **隧道。** Zeptun 把手机流量送进 Xray 核心，核心再让它通过
   串在入口后面的出口出去。出口卡住时，现成的备用出口立刻顶上。
   被图钉固定的出口永远不会被换掉。

配置列表是通过隧道拉取并缓存在手机上的，所以哪怕列表旧了也能
先连上，再在后台刷新。

## <a id="good-to-know"></a>⚠️ 注意事项

> [!WARNING]
> 局域网共享默认关闭。需要让其他设备用这个连接时，去设置里打开；
> 打开后，连接期间它会在 11080 端口监听，你没设密码之前就是无
> 密码的。同一个 Wi-Fi 或热点下，任何知道地址的人都能用它。
> 用户名和密码留空就是完全开放，所以在不信任的网络上一定要设
> 密码。

<details>
<summary><b>端口与路由，细节说明</b></summary>

<br>

- 连接期间，手机本机有两个 SOCKS 端口在监听：11079 是完整连接，
  10819 只有 WARP 入口，两个都没有密码。它们不会离开这台设备，
  但知道端口的其他应用可以直接拨号连上，绕过你的路由和分应用
  代理选择。
- 开启路由后，伊朗和本地的网站与地址直连，BitTorrent 直连，
  广告和发往 443 端口的 UDP 会被拦截。没有自选 DNS：直连和
  手动绕过的域名留在 FakeDNS 与本机解析范围内，由手机解析；
  其余域名在出口一端解析，仅 WARP 时走 WARP，远程解析用
  Google DoH。

</details>

## <a id="support"></a>❤️ 支持我

WayOut 完全免费、独立开发，背后只有我一个开发者。把它维护下去
要花很多时间和精力。如果它帮到了你，不妨考虑捐赠支持一下。

| 币种 | 网络 | 地址 |
|---|---|---|
| USDT | TRC20 | `TM1af8sE86r61wqwpuicD46EK622FWDnut` |
| USDT | BEP20 | `0xfbd156D521455C7438BB13112dDaEF7dD172a3e2` |
| TON (GRAM) | TON | `UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5` |

> [!CAUTION]
> 转账前请核对网络。选错网络发出的加密货币，可能就永远找不回来了。

## <a id="built-on"></a>🙏 致谢

WayOut 站在别人已经验证过的工作之上，复制和改编时都注明了出处：

| 项目 | WayOut 从中借鉴了什么 |
|---|---|
| [PattNG](https://github.com/patterniha/PattNG)，作者 patterniha | 隧道方法、配置检测、路由与 DNS 系统 |
| [Aether](https://github.com/CluvexStudio/Aether)，作者 CluvexStudio，使用 patterniha 的 fork | WARP 入口，MASQUE 与 WireGuard |
| [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite) 与 Xray 核心 | 代理引擎 |
| [Zeptun](https://github.com/Noisemux/Zeptun)，作者 Noisemux | TUN 层，hev-socks5-tunnel 作为备选 |
| [Bettbox](https://github.com/appshubcc/Bettbox) | IP 纯净度、速度测试与连接列表的设计 |
| Mullvad 的 TunnelMonitor | 卡顿监测 |
| Windscribe | 触觉反馈、kill switch、常开 VPN 与 GPS 模拟的模式 |

内置组件在构建时按固定版本拉取：AndroidLibXrayLite v26.12.20、
Aether v2.5.4、Zeptun v1.1.3 和 hev-socks5-tunnel 2.20.0
（hev-r6）。二维码扫描使用 AndroidX CameraX 1.5.3 和 ZXing
core 3.5.4，字体是 Vazirmatn 和 Rajdhani。它们的许可证文本在
[`licenses/`](licenses/) 文件夹里。

## 🔨 从源码构建

你需要 JDK 17 和 Android SDK（platform 35、build-tools
35.0.0）。Gradle wrapper 已经提交在仓库里，不用另外安装 Gradle。

```sh
git clone https://github.com/justVisiting992/WayOut.git
cd WayOut
./scripts/fetch-cores.sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

`scripts/fetch-cores.sh` 会下载 [`scripts/pins.env`](scripts/pins.env)
里固定的原生核心，逐个核对 sha256，然后放到构建期望的位置：
AndroidLibXrayLite 放到 `app/libs/libv2ray.aar`，`libaether.so`、
`libzeptun.so`、`libzeptun-jni.so` 和 `libhev-socks5-tunnel.so`
放到 `app/src/main/jniLibs/arm64-v8a/` 和
`app/src/main/jniLibs/armeabi-v7a/`。它还会把当前的 Collector
出口列表下载到 `app/src/main/assets/mixed_seed.txt`，这是内置的
种子列表：全新安装时如果第一次下载列表失败，就靠它兜底。这些
文件都在 gitignore 里，永远不会提交。同一个脚本也在 CI 里运行，
所以本地构建和 GitHub Actions 构建打包的是完全相同的核心。
Debug APK 在 `app/build/outputs/apk/debug/`，每个 ABI 一个。
正式版只在 GitHub Actions 里签名；本地没有 keystore 时构建出的
正式版故意保持未签名。

## 📄 许可证

WayOut 是自由软件，采用 GNU Affero General Public License
第 3 版。全文见 [`LICENSE`](LICENSE) 文件。

<div align="center">

**WayOut** · 点一下，就连上 · [⬆️ 回到顶部](#wayout)

ساخته شده با عشق ♥️ در ایران

在伊朗用爱制作

</div>
