<div align="center">

[English 🇬🇧](README.md) · [<img src="docs/lion-and-sun-flag.svg" width="22" alt="Lion and sun flag"> پارسی](README.fa.md) · [简体中文 🇨🇳](README.zh-CN.md) · [Русский 🇷🇺](README.ru.md)

<img src="docs/icon.png" width="128" alt="WayOut 图标">

# WayOut

**点一下，连上开放的互联网。**

WayOut 是为网络过滤严重的地区开发的 Android 应用，尤其适用于伊朗，点一下即可连接，无需自己寻找和逐个测试配置。

默认采用「自动」模式，流量依次经过 WARP 入口和检测通过的出口配置，手机不会直连出口。

也可选择「仅 WARP」，直接经 Cloudflare WARP 上网，但不能自选出口国家，网站看到的是 Cloudflare IP 对应的大致位置。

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

点「连接」后，WayOut 先建立 WARP 入口，再经入口取得配置列表，并按随机顺序逐个实测；第一个真正能传数据的配置成为出口，选了国家时还会确认出口所在国家。你也可以自选国家、订阅或单个配置。

> [!IMPORTANT]
> 这是公开测试版，每天都在伊朗的真实网络上测试。
> 如果遇到问题，请附上从应用里分享的日志，这样最容易定位原因。

## <a id="download"></a>⬇️ 下载

<div align="center">

<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-arm64-v8a.apk"><img alt="Download WayOut v0.9.21-beta arm64-v8a APK" src="https://img.shields.io/badge/DOWNLOAD-arm64--v8a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>
<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-armeabi-v7a.apk"><img alt="Download WayOut v0.9.21-beta armeabi-v7a APK" src="https://img.shields.io/badge/DOWNLOAD-armeabi--v7a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

WayOut 支持 Android 10（API 29）及更高版本，适用于 arm64 和 armv7 手机与平板；内置核心为 Android 10 构建，更低版本无法安装。`arm64-v8a` 适用于 2015 年以来几乎所有手机，`armeabi-v7a` 适用于更老的 32 位 ARM 手机。不确定时先试 arm64 版，不支持时系统会拒绝安装，再换 armv7 版。旧版本见 **[发布页面](https://github.com/justVisiting992/WayOut/releases)**。新版本可直接覆盖安装，设置和保存的 WARP 身份都会保留。目前只有 Android 版，Windows 版尚未发布；armv7 版也未在真正的 armv7 设备上验证。

下载后可核对签名：各版本 APK 使用同一证书，SHA-256 指纹为 `b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6`。用 Android SDK build-tools 的 `apksigner verify --print-certs WayOut-*.apk` 查看；指纹不同，就不是 WayOut 发布的版本。

> [!CAUTION]
> 不要清除应用数据。这样会删掉保存的 WARP 身份，
> 而重新注册可能会被网络阻断。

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
| 🚪 | **入口线路** | MASQUE HTTP/2 与带 STUN 和 QUIC v2 自动 opener 的 HTTP/3 同等测试，不预设优先。普通线路失败后，依次尝试强制 IPv4、强制 IPv6、WireGuard。若 WireGuard 是该网络上次真正传回数据的线路，下次优先尝试它。记住的网关优先；失效或只握手不传数据时，重新扫描寻找新网关。 |
| 👆 | **一键连接** | 实测能传数据后才使用，入口和出口以真实流量自动检查并由心跳保持；仅握手或 ping 通不算可用。链式模式备有四个备用出口，当前出口卡住或点「下一个出口」时可立即切换。 |
| 🌍 | **出口选择** | 默认「自动」链式连接，也可选「仅 WARP」、指定国家、已保存出口、订阅或单个配置。「已保存」中明确选定的配置会在重开应用和下次连接时继续使用；连不上时直接说明，不悄悄更换。 |
| 🎮 | **仅 WARP 与游戏模式** | 不用出口配置，网站看到 Cloudflare IP 对应的大致位置。偏好协议可选自动、MASQUE h2、MASQUE h3 或 WireGuard；失败后尝试其他协议，状态写明实际协议。游戏模式先以 UDP 测线路，结果差或测不出时才换协议；分应用代理设置不变。 |
| 📚 | **订阅** | 粘贴链接或扫二维码即可添加订阅或单个配置，加入「自动」模式；选中某订阅时只在其内部轮换。 |
| 🛡️ | **VPN 或纯代理** | 整台手机走 VPN，或只开启本地 SOCKS 代理（无需 VPN 权限）。 |
| 🔒 | **Kill switch 与常开 VPN** | VPN 模式下，搜索、切换出口或连接失败时流量被拦住，不绕过隧道直连。常开 VPN 引导打开 Android VPN 设置；分应用代理中放行的应用仍按你的选择直连。 |
| 📶 | **局域网共享** | 同一 Wi-Fi 或热点下的其他手机扫二维码即可使用你的连接；端口、用户名和密码可自设。 |
| 🧭 | **路由与分应用代理** | 伊朗和本地网站可直连，广告被拦截，哪些应用走隧道由你决定；局域网直连在路由设置中。还可手动添加绕过条目（每行一个 IP、CIDR、域名或 SNI），这些地址直连，不进隧道。 |
| 💧 | **IP 纯净度** | 每个出口有评分；点开可见完整结果，包括安全分、风险、国家、城市、组织和 ASN。 |
| 🚀 | **速度测试** | 经完整链路测延迟、抖动、下载和上传。默认约用 18 MB；可选 20、50、100 或 500 MB 下载量，上传量为其一半，开始前显示预计流量。切换出口或断开后结果重置。 |
| 📈 | **实时流量** | 主屏幕直接显示当前速度、累计流量和图表。 |
| 🔌 | **连接列表** | 「连接」页按应用列出当前连接及各自连接的对象。 |
| 📍 | **GPS 模拟** | 连接期间将 GPS 模拟到出口国家，需把 WayOut 设为模拟位置应用；分应用代理或纯代理模式下自动停用，断开后恢复真实位置。 |
| 🪜 | **连接步骤与日志** | 各阶段以通俗语言说明，出问题可分享完整日志。连接成功后，入口每次变化新增一条协议、IP 和端口记录；Ping 只在点按时测量。 |
| 🦁 | **English、پارسی、简体中文、Русский** | 波斯语完整翻译，使用 Vazirmatn 字体与正确 RTL 布局；另有简体中文和俄语。首次启动跟随手机语言。 |
| 🎨 | **主题** | 深色、浅色、AMOLED 纯黑、跟随系统，七种强调色，以及 Material You。 |
| 📐 | **自适应布局** | 手机单列；横屏和平板上电源键在左，状态、流量和国家在右侧列滚动。窗口太矮时页面滚动，不裁内容。 |
| 📣 | **公告** | 维护者可通过本仓库的公开文件向已安装应用发送一次性消息，连接成功后以你的语言显示一次，无需发布新版本。 |
| 🔄 | **更新与快捷磁贴** | 检查 GitHub 发布（含预发布版），有新 APK 时提示。快捷设置磁贴可直接连接，无需打开应用；长按打开主窗口。 |

## <a id="how-it-works"></a>🔗 工作原理

```mermaid
flowchart LR
    A["📱 你的手机"] --> B["🚪 WARP 入口<br/>MASQUE h2/h3 · WireGuard 兜底"]
    B --> C["🌍 出口配置<br/>检测通过，国家已确认"]
    C --> D["🌐 互联网"]
```

1. **入口。** Aether 以 MASQUE 建立 WARP 隧道。首次连接某网络时，HTTP/2 与 HTTP/3 同等测试、轮流尝试，不预设优先。

   HTTP/3 使用自动 opener：QUIC 握手前先发 ICE 风格的 STUN binding 请求和一个 QUIC v2 包打开 UDP 通道，让某些会在十几个数据包后切断陌生 UDP 流量的防火墙放行整条流量。

   线路能握手却不传数据时（无论下载配置列表还是检测配置），WayOut 换线重试，次数有上限。真正传回数据的线路下次优先；经入口完整下载配置列表也算传回数据。

   SNI、指纹及已验证的 IPv4/IPv6 网关按网络自动调整，保存的 WARP 身份保留以加快重连。普通 MASQUE 线路全失败时，依次试强制 IPv4、强制 IPv6、WireGuard。记住的网关优先；失效或只握手不传数据时，扫描寻找新网关。

2. **出口。** WayOut 经入口逐个检测内置列表、订阅和已保存出口中的配置，第一个能传数据的成为出口；选了国家时还须确认所在国家。「仅 WARP」无此步。「已保存」中明确选定的配置按原选择使用，连不上时直接说明。

3. **隧道。** Zeptun 将手机流量送入 Xray 核心，再经串在入口后的出口送出。出口卡住时备用出口接替；你固定的出口不会被自动换掉。

配置列表经隧道取得并缓存；缓存过期也可先用它连接，再后台刷新。

## <a id="good-to-know"></a>⚠️ 注意事项

> [!WARNING]
> 局域网共享默认关闭，需要时在设置中打开。打开后连接期间在 11080 端口监听；未设密码时，同一 Wi-Fi 或热点下知道地址的人都能使用。用户名和密码留空即完全开放，不信任的网络上务必设密码。

<details>
<summary><b>端口与路由细节</b></summary>

<br>

- 连接期间本机两个 SOCKS 端口监听：11079 为完整连接，10819 只有 WARP 入口，均无密码。它们不离开设备，但知道端口的其他应用可直接连接，绕过路由和分应用代理设置。
- 开启路由后，伊朗和本地网站与地址直连，BitTorrent 也直连；广告和发往 443 端口的 UDP 被拦截。应用内无可自选 DNS。直连和手动绕过的域名留在 FakeDNS 与本机解析范围内由手机解析；其他域名在出口端解析（「仅 WARP」时经 WARP），远程解析使用 Google DoH。

</details>

## <a id="support"></a>❤️ 支持我

WayOut 完全免费，由我一人开发维护。帮到了你，欢迎捐赠支持。

| 币种 | 网络 | 地址 |
|---|---|---|
| USDT | TRC20 | `TM1af8sE86r61wqwpuicD46EK622FWDnut` |
| USDT | BEP20 | `0xfbd156D521455C7438BB13112dDaEF7dD172a3e2` |
| TON (GRAM) | TON | `UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5` |

> [!CAUTION]
> 转账前请核对网络。选错网络发出的加密货币，可能无法找回。

## <a id="built-on"></a>🙏 致谢

WayOut 借鉴了其他项目已验证的方法，复制和改编均注明出处：

| 项目 | WayOut 从中借鉴了什么 |
|---|---|
| [PattNG](https://github.com/patterniha/PattNG)，作者 patterniha | 隧道方法、配置检测、路由和 DNS 系统 |
| [Aether](https://github.com/CluvexStudio/Aether)，作者 CluvexStudio，使用 patterniha 的 fork | WARP 入口，包括 MASQUE 和 WireGuard |
| [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite) 与 Xray 核心 | 代理引擎 |
| [Zeptun](https://github.com/Noisemux/Zeptun)，作者 Noisemux | TUN 层，hev-socks5-tunnel 作为备选 |
| [Bettbox](https://github.com/appshubcc/Bettbox) | IP 纯净度、速度测试和连接列表的设计 |
| Mullvad 的 TunnelMonitor | 卡顿监测 |
| Windscribe | 触觉反馈、kill switch、常开 VPN 和 GPS 模拟的做法 |

内置组件构建时按固定版本下载：AndroidLibXrayLite v26.12.20、Aether v2.5.4、Zeptun v1.1.3、hev-socks5-tunnel 2.20.0（hev-r6）。二维码扫描用 AndroidX CameraX 1.5.3 与 ZXing core 3.5.4，字体为 Vazirmatn 与 Rajdhani。许可证文本见 [`licenses/`](licenses/)。

## 🔨 从源码构建

需要 JDK 17 与 Android SDK（platform 35、build-tools 35.0.0）；仓库含 Gradle wrapper，无需另装 Gradle。

```sh
git clone https://github.com/justVisiting992/WayOut.git
cd WayOut
./scripts/fetch-cores.sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

`scripts/fetch-cores.sh` 下载 [`scripts/pins.env`](scripts/pins.env) 中固定版本的原生核心，逐个核对 sha256 后放到构建位置：AndroidLibXrayLite 到 `app/libs/libv2ray.aar`；`libaether.so`、`libzeptun.so`、`libzeptun-jni.so`、`libhev-socks5-tunnel.so` 到 `app/src/main/jniLibs/arm64-v8a/` 与 `app/src/main/jniLibs/armeabi-v7a/`。

脚本还把当前 Collector 出口列表下载到 `app/src/main/assets/mixed_seed.txt` 作为内置种子：全新安装且首次下载列表失败时用它兜底。这些文件都在 gitignore 中、永不提交；CI 运行同一脚本，本地与 GitHub Actions 构建使用相同核心。Debug APK 在 `app/build/outputs/apk/debug/`，每个 ABI 一个。正式版只在 GitHub Actions 签名；本地无 keystore 时构建出的正式版故意保持未签名。

## 📄 许可证

WayOut 是自由软件，采用 GNU Affero General Public License 第 3 版，全文见 [`LICENSE`](LICENSE)。

<div align="center">

**WayOut** · 点一下，连上开放的互联网 · [⬆️ 回到顶部](#wayout)

ساخته شده با عشق ♥️ در ایران

在伊朗用爱制作

</div>
