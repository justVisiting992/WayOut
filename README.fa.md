<div align="center">

| [English](README.md) | [<img src="docs/lion-and-sun-flag.svg" width="22" alt="پرچم شیر و خورشید"> پارسی](README.fa.md) |
| :---: | :---: |

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="128" alt="آیکون WayOut">

# WayOut

**اتصال بی‌وقفه، با یک ضربه.**

یک ورودی WARP روی MASQUE و کانفیگ شما زنجیره‌شده پشت آن به‌عنوان
خروجی. خروجی هیچ‌وقت مستقیم گرفته نمی‌شود و همهٔ داده‌ها اول از
ورودی رد می‌شوند.

[![Version](https://img.shields.io/badge/version-v0.9.1--beta-0ea472?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.1-beta)
[![Downloads](https://img.shields.io/github/downloads/justVisiting992/WayOut/total?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases)
[![Stars](https://img.shields.io/github/stars/justVisiting992/WayOut?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=for-the-badge&labelColor=404040)](LICENSE)

![Entry](https://img.shields.io/badge/ENTRY-WARP_MASQUE-00838F?style=for-the-badge&labelColor=404040)
![Exit](https://img.shields.io/badge/EXIT-CHAINED_CONFIGS-00C853?style=for-the-badge&labelColor=404040)
![Checked first](https://img.shields.io/badge/CHECKED--FIRST-THEN_SERVED-7B1FA2?style=for-the-badge&labelColor=404040)

![Android](https://img.shields.io/badge/Android-10%2B_arm64--v8a-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=404040)
![Languages](https://img.shields.io/badge/LANGUAGES-ENGLISH_%C2%B7_PARSI-1E88E5?style=for-the-badge&labelColor=404040)
![Updates](https://img.shields.io/badge/UPDATES-VIA_GITHUB-FF9800?style=for-the-badge&labelColor=404040)

</div>

<div dir="rtl" align="center">

**[⬇️ دانلود](#download) · [📸 عکس‌ها](#screenshots) · [✨ امکانات](#features) · [🔗 چطور کار می‌کند](#how-it-works) · [⚠️ دانستنی‌ها](#good-to-know) · [🙏 ساخته‌شده بر پایهٔ](#built-on)**

</div>

---

<div dir="rtl">

دکمهٔ اتصال را بزنید. WayOut ورودی را بالا می‌آورد، لیست کانفیگ‌ها را
از داخل تونل می‌گیرد، کانفیگ‌ها را با ترتیب تصادفی بررسی می‌کند و
اولین کانفیگی که جواب بدهد وصل می‌شود. اگر کشوری انتخاب کرده باشید،
کشور خروجی قبل از اتصال ثابت می‌شود. لازم نیست دستی کانفیگ انتخاب
کنید، مگر اینکه خودتان بخواهید.

> [!IMPORTANT]
> این یک نسخهٔ آزمایشی عمومی است و هر روز روی شبکهٔ واقعی در ایران
> آزمایش می‌شود. گزارش همراه لاگ بیشترین کمک را می‌کند.

## <a id="download"></a>⬇️ دانلود

</div>

<div align="center">

<a href="https://github.com/justVisiting992/WayOut/releases/tag/v0.9.1-beta"><img alt="Download WayOut v0.9.1-beta APK" src="https://img.shields.io/badge/DOWNLOAD-v0.9.1--beta_APK-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

<div dir="rtl">

فقط گوشی‌های arm64 با اندروید ۱۰ یا تازه‌تر. نسخه‌های قبلی در
**[صفحهٔ نسخه‌ها](https://github.com/justVisiting992/WayOut/releases)**
هستند. نسخهٔ جدید روی نسخهٔ قبلی نصب می‌شود و تنظیمات و هویت
ذخیره‌شدهٔ WARP می‌ماند.

> [!CAUTION]
> داده‌های برنامه را پاک نکنید: هویت ذخیره‌شدهٔ WARP پاک می‌شود و
> ثبت‌نام تازه ممکن است زیر تیغ شبکه بیفتد.

## <a id="screenshots"></a>📸 عکس‌ها

</div>

| Dark | Light | AMOLED | پارسی |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/01-main-dark.png" width="200"> | <img src="docs/screenshots/02-main-light.png" width="200"> | <img src="docs/screenshots/03-main-amoled.png" width="200"> | <img src="docs/screenshots/04-main-persian.png" width="200"> |

| Exit country | IP cleanness | Speed test | Session steps |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/05-exit-country.png" width="200"> | <img src="docs/screenshots/06-ip-cleanness.png" width="200"> | <img src="docs/screenshots/07-speed-test.png" width="200"> | <img src="docs/screenshots/08-session-steps.png" width="200"> |

<div dir="rtl">

## <a id="features"></a>✨ امکانات

| | امکان | چه کار می‌کند |
|:---:|---|---|
| 👆 | **اتصال با یک ضربه** | اول بررسی، بعد اتصال. چهار خروجی آماده نگه داشته می‌شود تا هنگام گیر کردن اتصال، یا با دکمهٔ خروجی بعدی، جابه‌جایی فوری انجام شود. |
| 🌍 | **انتخاب خروجی** | خودکار، هر کشوری که در لیست باشد، خروجی‌های ذخیره‌شده، یا اشتراک‌ها و کانفیگ‌های خودتان. ستاره یعنی ذخیره، سنجاق یعنی ثابت ماندن. |
| 📚 | **اشتراک‌ها** | لینک اشتراک یا یک کانفیگ را با چسباندن متن یا اسکن QR اضافه کنید. به مجموعهٔ خودکار اضافه می‌شوند، یا وقتی انتخابشان کنید فقط داخل خودشان می‌چرخند. |
| 🛡️ | **VPN یا فقط پروکسی** | یا VPN برای کل گوشی، یا فقط یک پروکسی SOCKS محلی بدون اجازهٔ VPN. |
| 📶 | **اشتراک‌گذاری در شبکه** | گوشی‌های دیگر روی همان Wi-Fi یا هات‌اسپات با QR از اتصال استفاده می‌کنند. پورت و نام کاربری و رمز دلخواه شماست. |
| 🧭 | **مسیریابی و پروکسی به تفکیک برنامه** | سایت‌های ایرانی و محلی می‌توانند مستقیم بروند، تبلیغات بسته می‌شوند و خودتان انتخاب می‌کنید کدام برنامه‌ها از تونل رد شوند. شبکهٔ محلی مستقیم داخل تنظیمات مسیریابی است. |
| 💧 | **تمیزی IP** | هر خروجی امتیاز می‌گیرد و فهرست کامل بررسی‌ها با یک ضربه باز می‌شود: امتیاز ایمنی، ریسک، کشور، شهر، سازمان و ASN. |
| 🚀 | **تست سرعت** | تأخیر، جیتر، دانلود و آپلود از داخل زنجیره، با سقف دادهٔ کم تا تست، ترافیک شما را نخورد. |
| 📈 | **ترافیک زنده** | شمارندهٔ سرعت و مجموع همراه نمودار، روی صفحهٔ اصلی. |
| 🪜 | **مراحل اتصال و لاگ** | هر مرحلهٔ اتصال با زبان ساده نشان داده می‌شود و اگر مشکلی پیش بیاید می‌توانید لاگ کامل را به اشتراک بگذارید. |
| 🦁 | **پارسی و English** | ترجمهٔ کامل پارسی با فونت Vazirmatn، چیدمان درست راست‌به‌چپ و پرچم شیر و خورشید در انتخاب زبان. |
| 🎨 | **تم‌ها** | تیره، روشن، مشکی خالص AMOLED و سیستمی. |
| 🔄 | **به‌روزرسانی و کاشی** | برنامه نسخه‌های GitHub را بررسی می‌کند، نسخه‌های آزمایشی هم حساب‌اند، و APK جدید را پیشنهاد می‌دهد. کاشی تنظیمات سریع بدون باز کردن برنامه وصل و قطع می‌کند. |

## <a id="how-it-works"></a>🔗 چطور کار می‌کند

</div>

```mermaid
flowchart LR
    A["📱 Your phone"] --> B["🚪 WARP entry<br/>MASQUE HTTP/2"]
    B --> C["🌍 Exit config<br/>checked, country proven"]
    C --> D["🌐 Internet"]
```

<div dir="rtl">

۱. **ورودی.** Aether یک تونل WARP روی MASQUE با HTTP/2 باز می‌کند و
SNI و اثر انگشت را با شبکه وفق می‌دهد. هویت ذخیره‌شدهٔ WARP بین
اتصال‌ها می‌ماند، برای همین اتصال دوباره سریع است.

۲. **خروجی.** کانفیگ‌های لیست داخلی، اشتراک‌های شما یا خروجی‌های
ذخیره‌شده از داخل ورودی بررسی می‌شوند. اولین کانفیگی که جواب بدهد و
کشور انتخاب‌شده را ثابت کند، خروجی می‌شود.

۳. **تونل.** Zeptun ترافیک گوشی را به هستهٔ Xray می‌رساند و هسته آن
را از خروجیِ زنجیره‌شده پشت ورودی رد می‌کند. اگر خروجی گیر کند، یک
خروجی آماده جایش را می‌گیرد. خروجی سنجاق‌شده هیچ‌وقت عوض نمی‌شود.

لیست کانفیگ‌ها از داخل تونل گرفته و روی گوشی ذخیره می‌شود، پس لیست
قدیمی هم وصل می‌شود و در پس‌زمینه تازه می‌شود.

## <a id="good-to-know"></a>⚠️ دانستنی‌ها

> [!WARNING]
> اشتراک‌گذاری در شبکهٔ محلی هنگام اتصال به‌صورت پیش‌فرض روشن است،
> پورت 11080 و بدون رمز تا وقتی خودتان رمز بگذارید. هر کسی روی همان
> Wi-Fi یا هات‌اسپات که نشانی را بداند می‌تواند از اتصال استفاده
> کند. در تنظیمات خاموشش کنید یا نام کاربری و رمز بگذارید. خالی یعنی
> بدون رمز، پس در شبکه‌هایی که به آن‌ها اعتماد ندارید رمز بگذارید.

<details>
<summary><b>پورت‌ها و مسیریابی، جزئیات ریز</b></summary>

<br>

- هنگام اتصال، دو پورت SOCKS روی خود گوشی گوش می‌دهند: 11079 برای
  اتصال کامل و 10819 فقط برای ورودی WARP، هر دو بدون رمز. از گوشی
  بیرون نمی‌روند، ولی برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم
  به آن وصل شود و از مسیریابی و تفکیک برنامه رد شود.
- با مسیریابی روشن، سایت‌ها و نشانی‌های ایرانی و محلی مستقیم
  می‌روند، BitTorrent مستقیم می‌رود، تبلیغات و UDP روی پورت 443
  بسته می‌شوند و نام سایت‌های مستقیم با DNS خود گوشی حل می‌شود.
  بقیه از داخل زنجیره حل و حمل می‌شوند.

</details>

## <a id="built-on"></a>🙏 ساخته‌شده بر پایهٔ

WayOut روی کار ثابت‌شدهٔ دیگران ایستاده است، با ذکر نام و اعتبار:

| پروژه | WayOut چه چیزی از آن گرفته است |
|---|---|
| [PattNG](https://github.com/patterniha/PattNG) از patterniha | روش‌های تونل، بررسی کانفیگ، مسیریابی و DNS |
| [Aether](https://github.com/CluvexStudio/Aether) از CluvexStudio، در فورک patterniha | ورودی WARP روی MASQUE |
| [AndroidLibXrayLite](https://github.com/patterniha/AndroidLibXrayLite) همراه هستهٔ Xray | موتور پروکسی |
| [Zeptun](https://github.com/Noisemux/Zeptun) از Noisemux | لایهٔ TUN، با hev-socks5-tunnel به‌عنوان جایگزین |
| [Bettbox](https://github.com/appshubcc/Bettbox) | تمیزی IP و طراحی تست سرعت |
| TunnelMonitor از Mullvad | نگهبان گیر کردن اتصال |
| Windscribe | لرزش‌ها |

اجزای همراه هنگام ساخت با نسخه‌های ثابت گرفته می‌شوند:
AndroidLibXrayLite v26.12.6 و Aether v2.4.0 و Zeptun v1.1.3 و
hev-socks5-tunnel (hev-r4). متن مجوزهایشان در پوشهٔ
[`licenses/`](licenses/) است.

## 📄 مجوز

WayOut نرم‌افزار آزاد با مجوز GNU Affero General Public License نسخهٔ
۳ است. متن کامل در فایل [`LICENSE`](LICENSE) است.

</div>

<div align="center">

**WayOut** · اتصال بی‌وقفه، با یک ضربه · [⬆️ برگشت به بالا](#wayout)

</div>
