<div dir="rtl">

<div align="center">

[<img src="docs/lion-and-sun-flag.svg" width="22" alt="پرچم شیر و خورشید"> پارسی](README.fa.md) · [English 🇬🇧](README.md) · [简体中文 🇨🇳](README.zh-CN.md) · [Русский 🇷🇺](README.ru.md)

<img src="docs/icon.png" width="128" alt="آیکون WayOut">

# WayOut

**اتصال بی‌وقفه، با یک ضربه.**

گزینهٔ فقط WARP اولین گزینهٔ منوی کشور خروجی است، اما پیش‌فرض
همان حالت خودکار زنجیره‌ای می‌ماند: ورودی WARP و کانفیگ خروجی
پشت آن، بی‌آنکه خروجی مستقیم گرفته شود. در فقط WARP هیچ
کانفیگی زنجیر نمی‌شود و آی‌پی Cloudflare موقعیت تقریبی شما را
اعلام می‌کند، پس کشور خروجی را خودتان انتخاب نمی‌کنید.

[![Version](https://img.shields.io/badge/version-v0.9.21--beta-0ea472?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.21-beta)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=for-the-badge&labelColor=404040)](LICENSE)

![Entry](https://img.shields.io/badge/ENTRY-WARP-00838F?style=for-the-badge&labelColor=404040)
![Exit](https://img.shields.io/badge/EXIT-CHAINED_OR_WARP--ONLY-00C853?style=for-the-badge&labelColor=404040)
![Checked first](https://img.shields.io/badge/CHECKED--FIRST-THEN_SERVED-7B1FA2?style=for-the-badge&labelColor=404040)

![Android](https://img.shields.io/badge/Android-arm64--v8a_%2B_armeabi--v7a-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=404040)
![Languages](https://img.shields.io/badge/LANGUAGES-ENGLISH_%C2%B7_PARSI_%C2%B7_ZH_%C2%B7_RU-1E88E5?style=for-the-badge&labelColor=404040)
![Updates](https://img.shields.io/badge/UPDATES-VIA_GITHUB-FF9800?style=for-the-badge&labelColor=404040)

</div>

<div align="center">

**[⬇️ دانلود](#download) · [📸 عکس‌ها](#screenshots) · [✨ امکانات](#features) · [🔗 چطور کار می‌کند](#how-it-works) · [⚠️ دانستنی‌ها](#good-to-know) · [❤️ حمایت](#support) · [🙏 ساخته‌شده بر پایهٔ](#built-on)**

</div>

---

دکمهٔ اتصال را بزنید. WayOut ورودی را بالا می‌آورد، لیست کانفیگ‌ها را
از داخل تونل می‌گیرد، کانفیگ‌ها را با ترتیب تصادفی بررسی می‌کند و
اولین کانفیگی که جواب بدهد وصل می‌شود. اگر کشوری انتخاب کرده باشید،
کشور خروجی قبل از اتصال ثابت می‌شود. لازم نیست دستی کانفیگ انتخاب
کنید، مگر اینکه خودتان بخواهید.

> [!IMPORTANT]
> این یک نسخهٔ آزمایشی عمومی است و هر روز روی شبکهٔ واقعی در ایران
> آزمایش می‌شود. گزارش همراه لاگ بیشترین کمک را می‌کند.

## <a id="download"></a>⬇️ دانلود

<div align="center">

<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-arm64-v8a.apk"><img alt="Download WayOut v0.9.21-beta arm64-v8a APK" src="https://img.shields.io/badge/DOWNLOAD-arm64--v8a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>
<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-armeabi-v7a.apk"><img alt="Download WayOut v0.9.21-beta armeabi-v7a APK" src="https://img.shields.io/badge/DOWNLOAD-armeabi--v7a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>

</div>

برای Android 10 (API 29) و بالاتر، گوشی‌ها و تبلت‌های arm64 و armv7.
هر نسخه دو APK دارد: `arm64-v8a` برای تقریباً همهٔ گوشی‌های بعد از
۲۰۱۵ و `armeabi-v7a` برای گوشی‌های قدیمی‌تر ۳۲ بیتی. اگر مطمئن
نیستید، اول arm64 را امتحان کنید؛ روی گوشی‌ای که نتواند اجراش کند
اصلاً نصب نمی‌شود و آن وقت نوبت نسخهٔ armv7 است. حداقل نسخه برای
هر دو اندروید ۱۰ است، چون هسته‌های همراه اپ برای همین نسخه
ساخته شده‌اند؛ اندروید قدیمی‌تر اصلاً نمی‌تواند WayOut را نصب
کند، چه armv7 باشد چه نباشد. نسخه‌های قبلی در
**[صفحهٔ نسخه‌ها](https://github.com/justVisiting992/WayOut/releases)**
هستند. نسخهٔ جدید روی نسخهٔ قبلی نصب می‌شود و تنظیمات و هویت
ذخیره‌شدهٔ WARP می‌ماند. فعلاً فقط اندروید است و نسخهٔ ویندوز
بعداً می‌آید و هنوز منتشر نشده است. ساخت armv7 هم هنوز روی
دستگاه واقعی armv7 اثبات نشده است.

دانلودتان را بررسی کنید: همهٔ APKهای نسخه‌ها با یک گواهی امضا
می‌شوند و اثر انگشت SHA-256 گواهی این است:

<div dir="ltr">

```text
b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6
```

</div>

برای بررسی، از دستور `apksigner verify --print-certs WayOut-*.apk`
در build-tools مربوط به Android SDK استفاده کنید. اثر انگشت متفاوت
یعنی نسخهٔ WayOut نیست.

> [!CAUTION]
> داده‌های برنامه را پاک نکنید: هویت ذخیره‌شدهٔ WARP پاک می‌شود و
> ثبت‌نام تازه ممکن است زیر تیغ شبکه بیفتد.

## <a id="screenshots"></a>📸 عکس‌ها

<table dir="rtl" align="center">
<tr>
<th align="center">پارسی</th>
<th align="center">AMOLED</th>
<th align="center">روشن</th>
<th align="center">تیره</th>
</tr>
<tr>
<td align="center"><img src="docs/screenshots/04-main-persian.png" width="200" alt="صفحهٔ اصلی پارسی"></td>
<td align="center"><img src="docs/screenshots/03-main-amoled.png" width="200" alt="صفحهٔ اصلی AMOLED"></td>
<td align="center"><img src="docs/screenshots/02-main-light.png" width="200" alt="صفحهٔ اصلی روشن"></td>
<td align="center"><img src="docs/screenshots/01-main-dark.png" width="200" alt="صفحهٔ اصلی تیره"></td>
</tr>
</table>

<table dir="rtl" align="center">
<tr>
<th align="center">مراحل اتصال</th>
<th align="center">تست سرعت</th>
<th align="center">تمیزی IP</th>
<th align="center">کشور خروجی</th>
</tr>
<tr>
<td align="center"><img src="docs/screenshots/08-session-steps.png" width="200" alt="مراحل اتصال"></td>
<td align="center"><img src="docs/screenshots/07-speed-test.png" width="200" alt="تست سرعت"></td>
<td align="center"><img src="docs/screenshots/06-ip-cleanness.png" width="200" alt="تمیزی IP"></td>
<td align="center"><img src="docs/screenshots/05-exit-country.png" width="200" alt="کشور خروجی"></td>
</tr>
</table>

## <a id="features"></a>✨ امکانات

<table dir="rtl" width="100%">
<tr>
<th align="center"></th>
<th align="right">امکان</th>
<th align="right">چه کار می‌کند</th>
</tr>
<tr>
<td align="center">🚪</td>
<td align="right"><b>راه‌های ورودی WARP</b></td>
<td align="right">راه‌های عادی MASQUE روی HTTP/2 و HTTP/3 با STUN opener برابر امتحان می‌شوند و هیچ‌کدام حق تقدم ندارد. اگر جواب ندهند، اول IPv4 و IPv6 اجباری و بعد راه فرار WireGuard می‌آید. گیت‌وی به‌یادمانده اول امتحان می‌شود و اگر مرده باشد یا دست بدهد ولی داده رد نکند، WayOut اسکن می‌کند و گیت‌وی تازهٔ WARP پیدا می‌کند.</td>
</tr>
<tr>
<td align="center">👆</td>
<td align="right"><b>اتصال با یک ضربه</b></td>
<td align="right">اول بررسی، بعد اتصال. ورودی‌ها و خروجی‌های سالم خودکار اسکن و با ترافیک واقعی پروب می‌شوند و ضربان اتصال جریان را نگه می‌دارد. دست‌دهی یا پینگ به‌تنهایی چیزی را ثابت نمی‌کند. در حالت زنجیره‌ای چهار خروجی آماده است تا هنگام گیر کردن یا با دکمهٔ خروجی بعدی، جابه‌جایی فوری انجام شود.</td>
</tr>
<tr>
<td align="center">🌍</td>
<td align="right"><b>انتخاب خروجی</b></td>
<td align="right">فقط WARP اول است و حالت خودکار زنجیره‌ای پیش‌فرض می‌ماند. بعد از آن کشورها، خروجی‌های ذخیره‌شده، اشتراک‌ها و کانفیگ‌های خودتان. انتخاب دقیق در خروجی‌های ذخیره‌شده بعد از بستن برنامه و در اتصال بعدی می‌ماند و اگر مرده باشد، شکستش روشن گفته می‌شود. هر جا نام ایران آمده، پرچم شیر و خورشید است.</td>
</tr>
<tr>
<td align="center">🎮</td>
<td align="right"><b>فقط WARP و حالت بازی</b></td>
<td align="right">هیچ کانفیگی زنجیر نمی‌شود و آی‌پی Cloudflare موقعیت تقریبی شما را اعلام می‌کند. پروتکل ترجیحی، خودکار یا MASQUE h2 یا MASQUE h3 یا WireGuard، اول امتحان می‌شود؛ اگر ترافیک را نبرد بقیه می‌آیند و وضعیت می‌گوید با کدام وصل شده‌اید. حالت بازی مسیر را با UDP می‌سنجد و فقط وقتی سنجش ضعیف یا نامعلوم باشد پروتکل دیگر را امتحان می‌کند. تفکیک برنامه دقیقاً همان که ذخیره کرده‌اید می‌ماند.</td>
</tr>
<tr>
<td align="center">📚</td>
<td align="right"><b>اشتراک‌ها</b></td>
<td align="right">لینک اشتراک یا یک کانفیگ را با چسباندن متن یا اسکن QR اضافه کنید. به مجموعهٔ خودکار اضافه می‌شوند، یا وقتی انتخابشان کنید فقط داخل خودشان می‌چرخند.</td>
</tr>
<tr>
<td align="center">🛡️</td>
<td align="right"><b>VPN یا فقط پروکسی</b></td>
<td align="right">یا VPN برای کل گوشی، یا فقط یک پروکسی SOCKS محلی بدون اجازهٔ VPN.</td>
</tr>
<tr>
<td align="center">🔒</td>
<td align="right"><b>Kill switch و Always-on</b></td>
<td align="right">در حالت VPN، هنگام جست‌وجو، چرخش خروجی یا خطا، ترافیک نگه داشته می‌شود و مستقیم نشت نمی‌کند. راهنمای Always-on تنظیمات VPN اندروید را باز می‌کند. برنامه‌هایی که خودتان در تفکیک برنامه کنار گذاشته‌اید مستقیم می‌مانند.</td>
</tr>
<tr>
<td align="center">📶</td>
<td align="right"><b>اشتراک‌گذاری در شبکه</b></td>
<td align="right">گوشی‌های دیگر روی همان Wi-Fi یا هات‌اسپات با QR از اتصال استفاده می‌کنند. پورت و نام کاربری و رمز دلخواه شماست.</td>
</tr>
<tr>
<td align="center">🧭</td>
<td align="right"><b>مسیریابی و پروکسی به تفکیک برنامه</b></td>
<td align="right">سایت‌های ایرانی و محلی می‌توانند مستقیم بروند، تبلیغات بسته می‌شوند و خودتان انتخاب می‌کنید کدام برنامه‌ها از تونل رد شوند. شبکهٔ محلی مستقیم داخل تنظیمات مسیریابی است. نام‌ها و نشانی‌هایی را که خودتان در دور زدن دستی می‌نویسید مستقیم می‌روند.</td>
</tr>
<tr>
<td align="center">💧</td>
<td align="right"><b>تمیزی IP</b></td>
<td align="right">هر خروجی امتیاز می‌گیرد و فهرست کامل بررسی‌ها با یک ضربه باز می‌شود: امتیاز ایمنی، ریسک، کشور، شهر، سازمان و ASN.</td>
</tr>
<tr>
<td align="center">🚀</td>
<td align="right"><b>تست سرعت</b></td>
<td align="right">تأخیر، جیتر، دانلود و آپلود از داخل زنجیره. پیش‌فرض حدود 18 MB است، یا دانلود 20، 50، 100 یا 500 MB با نصف آن آپلود. هزینه پیش از شروع روشن است و عوض شدن خروجی یا قطع اتصال نتیجه را از نو شروع می‌کند.</td>
</tr>
<tr>
<td align="center">📈</td>
<td align="right"><b>ترافیک زنده</b></td>
<td align="right">شمارندهٔ سرعت و مجموع همراه نمودار، روی صفحهٔ اصلی.</td>
</tr>
<tr>
<td align="center">🔌</td>
<td align="right"><b>اتصال‌ها</b></td>
<td align="right">هر اتصال زنده همراه برنامهٔ صاحب آن نشان داده می‌شود.</td>
</tr>
<tr>
<td align="center">📍</td>
<td align="right"><b>جعل GPS</b></td>
<td align="right">وقتی وصل هستید، موقعیت GPS در کشور خروجی نشان داده می‌شود. WayOut را در گزینه‌های توسعه‌دهنده به‌عنوان برنامهٔ موقعیت ساختگی انتخاب کنید. در حالت پروکسی یا با تفکیک برنامه، جعل GPS کامل کنار می‌ایستد و با قطع اتصال موقعیت واقعی برمی‌گردد.</td>
</tr>
<tr>
<td align="center">🪜</td>
<td align="right"><b>مراحل اتصال و لاگ</b></td>
<td align="right">هر مرحله با زبان ساده نشان داده می‌شود و لاگ کامل برای اشتراک‌گذاری هست. بعد از ثابت شدن اتصال، هر ورودی برقرارشده مستطیل پروتکل، آی‌پی و پورت خودش را اضافه می‌کند. چیپ پینگ فقط با ضربهٔ شما اندازه می‌گیرد.</td>
</tr>
<tr>
<td align="center">🦁</td>
<td align="right"><b>پارسی، English، 简体中文، Русский</b></td>
<td align="right">ترجمهٔ کامل پارسی با فونت Vazirmatn و چیدمان درست راست‌به‌چپ، و چینی ساده و روسی با جمله‌بندی طبیعی، نه ترجمهٔ کلمه‌به‌کلمه. در اولین اجرا، زبان گوشی انتخاب می‌شود.</td>
</tr>
<tr>
<td align="center">🎨</td>
<td align="right"><b>تم‌ها</b></td>
<td align="right">تیره، روشن، مشکی خالص AMOLED، سیستمی، هفت رنگ و Material You.</td>
</tr>
<tr>
<td align="center">📐</td>
<td align="right"><b>چیدمان واکنش‌گرا</b></td>
<td align="right">در گوشی یک ستون است. در حالت افقی و تبلت، دکمهٔ روشن و خاموش سمت چپ است و وضعیت، ترافیک و کشور در ستون راست اسکرول می‌شوند. پنجرهٔ کوتاه اسکرول می‌شود، نه اینکه بریده شود.</td>
</tr>
<tr>
<td align="center">📣</td>
<td align="right"><b>اطلاعیه‌ها</b></td>
<td align="right">نگه‌دارنده می‌تواند از یک فایل عمومی در همین مخزن، پیامی یک‌باره به برنامه‌های نصب‌شده بفرستد. پیام پس از اتصال، یک بار و به زبان شما دیده می‌شود. برای اطلاعیه، نسخهٔ تازه لازم نیست.</td>
</tr>
<tr>
<td align="center">🔄</td>
<td align="right"><b>به‌روزرسانی و کاشی</b></td>
<td align="right">برنامه نسخه‌های GitHub را بررسی می‌کند، نسخه‌های آزمایشی هم حساب‌اند، و APK جدید را پیشنهاد می‌دهد. کاشی تنظیمات سریع بدون باز کردن برنامه وصل و قطع می‌کند و با نگه داشتن آن صفحهٔ اصلی باز می‌شود.</td>
</tr>
</table>

## <a id="how-it-works"></a>🔗 چطور کار می‌کند

```mermaid
flowchart RL
    A["📱 گوشی شما"] --> B["🚪 ورودی WARP<br/>MASQUE h2 + h3، راه فرار WireGuard"]
    B --> C["🌍 کانفیگ خروجی<br/>بررسی‌شده، کشور ثابت‌شده"]
    C --> D["🌐 اینترنت"]
```

۱. **ورودی.** Aether یک تونل WARP روی MASQUE باز می‌کند. در شبکهٔ تازه
HTTP/2 و HTTP/3 با STUN opener برابر امتحان می‌شوند و هیچ‌کدام اول نیست. در راه HTTP/3 پیش از
دست‌دهی QUIC، دو درخواست STUN به سبک ICE جریان UDP را باز می‌کنند تا
فایروالی که جریان UDP ناشناخته را بعد از چند بسته می‌بندد، کل جریان را
رد کند. اگر راهی اول سالم جواب بدهد و بعد سیاه شود، چه هنگام دانلود
لیست کانفیگ‌ها چه هنگام بررسی کانفیگ‌ها، WayOut خودش به حامل دیگر
می‌رود و دوباره امتحان می‌کند، با تعداد دور محدود. راهی که ترافیک
دریافتی واقعی رد کرده باشد دفعهٔ بعد اول می‌آید و لیستی که کامل از
داخل ورودی دانلود شود همین اثبات حساب می‌شود. SNI و اثر انگشت و
دروازه‌های ثابت‌شدهٔ IPv4 و IPv6 برای هر شبکه وفق داده می‌شوند.
هویت ذخیره‌شدهٔ WARP می‌ماند، برای همین اتصال دوباره سریع است.
اگر راه‌های عادی MASQUE جواب ندهند، IPv4 و IPv6 اجباری امتحان
می‌شود و بعد راه فرار WireGuard می‌آید. گیت‌وی به‌یادمانده اول
است و وقتی بمیرد یا فقط دست بدهد و داده رد نکند، WayOut اسکن
می‌کند و گیت‌وی تازهٔ WARP پیدا می‌کند.

۲. **خروجی.** کانفیگ‌های لیست داخلی، اشتراک‌های شما یا خروجی‌های
ذخیره‌شده از داخل ورودی بررسی می‌شوند. اولین کانفیگی که جواب بدهد و
کشور انتخاب‌شده را ثابت کند، خروجی می‌شود. در فقط WARP اصلاً
مرحلهٔ خروجی در کار نیست. کانفیگی که دقیق داخل خروجی‌های
ذخیره‌شده انتخاب کرده باشید همان استفاده می‌شود و اگر مرده
باشد، شکستش روشن گفته می‌شود.

۳. **تونل.** Zeptun ترافیک گوشی را به هستهٔ Xray می‌رساند و هسته آن
را از خروجیِ زنجیره‌شده پشت ورودی رد می‌کند. اگر خروجی گیر کند، یک
خروجی آماده جایش را می‌گیرد. خروجی سنجاق‌شده هیچ‌وقت عوض نمی‌شود.

لیست کانفیگ‌ها از داخل تونل گرفته و روی گوشی ذخیره می‌شود، پس لیست
قدیمی هم وصل می‌شود و در پس‌زمینه تازه می‌شود.

## <a id="good-to-know"></a>⚠️ دانستنی‌ها

> [!WARNING]
> اشتراک‌گذاری در شبکهٔ محلی به‌صورت پیش‌فرض خاموش است. وقتی
> دستگاه‌های دیگر باید از اتصال استفاده کنند، در تنظیمات روشنش
> کنید؛ آن‌وقت هنگام اتصال روی پورت 11080 گوش می‌دهد و تا وقتی
> خودتان رمز نگذارید، بدون رمز است. هر کسی روی همان Wi-Fi یا
> هات‌اسپات که نشانی را بداند می‌تواند از آن استفاده کند. خالی
> یعنی بدون رمز، پس در شبکه‌هایی که به آن‌ها اعتماد ندارید رمز
> بگذارید.

<details>
<summary><b>پورت‌ها و مسیریابی، جزئیات ریز</b></summary>

<br>

- هنگام اتصال، دو پورت SOCKS روی خود گوشی گوش می‌دهند: 11079 برای
  اتصال کامل و 10819 فقط برای ورودی WARP، هر دو بدون رمز. از گوشی
  بیرون نمی‌روند، ولی برنامهٔ دیگری که پورت را بداند می‌تواند مستقیم
  به آن وصل شود و از مسیریابی و تفکیک برنامه رد شود.
- با مسیریابی روشن، سایت‌ها و نشانی‌های ایرانی و محلی مستقیم
  می‌روند، BitTorrent مستقیم می‌رود و تبلیغات و UDP روی پورت 443
  بسته می‌شوند. نام‌های مستقیم و دور زدن دستی در محدودهٔ FakeDNS
  و حل‌کنندهٔ داخلی گوشی می‌مانند و روی خود گوشی حل می‌شوند. بقیه
  از راه خروجی، و در فقط WARP از راه WARP، با Google DoH حل
  می‌شوند. تنظیم جداگانه‌ای هم برای انتخاب DNS نیست.

</details>

## <a id="support"></a>❤️ از من حمایت کنید

WayOut رایگان و مستقل است و یک توسعه‌دهنده آن را می‌سازد. زنده نگه
داشتنش وقت و تلاش زیادی می‌خواهد. اگر به کارتان آمده، لطفاً کمک
مالی را در نظر بگیرید.

<table dir="rtl" width="100%">
<tr><th align="right">ارز</th><th align="right">شبکه</th><th align="right">نشانی</th></tr>
<tr><td align="right">USDT</td><td align="right">TRC20</td><td align="left" dir="ltr"><code>TM1af8sE86r61wqwpuicD46EK622FWDnut</code></td></tr>
<tr><td align="right">USDT</td><td align="right">BEP20</td><td align="left" dir="ltr"><code>0xfbd156D521455C7438BB13112dDaEF7dD172a3e2</code></td></tr>
<tr><td align="right">TON (GRAM)</td><td align="right">TON</td><td align="left" dir="ltr"><code>UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5</code></td></tr>
</table>

پیش از ارسال، شبکه را بررسی کنید. ارز دیجیتال ارسالی روی شبکهٔ اشتباه
ممکن است برای همیشه از دست برود.

## <a id="built-on"></a>🙏 ساخته‌شده بر پایهٔ

WayOut روی کار ثابت‌شدهٔ دیگران ایستاده است، با ذکر نام و اعتبار:

<table dir="rtl" width="100%">
<tr>
<th align="right">پروژه</th>
<th align="right">WayOut چه چیزی از آن گرفته است</th>
</tr>
<tr>
<td align="right"><a href="https://github.com/patterniha/PattNG">PattNG</a> از patterniha</td>
<td align="right">روش‌های تونل، بررسی کانفیگ، مسیریابی و DNS</td>
</tr>
<tr>
<td align="right"><a href="https://github.com/CluvexStudio/Aether">Aether</a> از CluvexStudio، در فورک patterniha</td>
<td align="right">ورودی WARP، روی MASQUE و WireGuard</td>
</tr>
<tr>
<td align="right"><a href="https://github.com/patterniha/AndroidLibXrayLite">AndroidLibXrayLite</a> همراه هستهٔ Xray</td>
<td align="right">موتور پروکسی</td>
</tr>
<tr>
<td align="right"><a href="https://github.com/Noisemux/Zeptun">Zeptun</a> از Noisemux</td>
<td align="right">لایهٔ TUN، با hev-socks5-tunnel به‌عنوان جایگزین</td>
</tr>
<tr>
<td align="right"><a href="https://github.com/appshubcc/Bettbox">Bettbox</a></td>
<td align="right">تمیزی IP، طراحی تست سرعت و نمای اتصال‌ها</td>
</tr>
<tr>
<td align="right">TunnelMonitor از Mullvad</td>
<td align="right">نگهبان گیر کردن اتصال</td>
</tr>
<tr>
<td align="right">Windscribe</td>
<td align="right">لرزش‌ها و مدل Kill switch و Always-on و جعل GPS</td>
</tr>
</table>

اجزای همراه هنگام ساخت با نسخه‌های ثابت گرفته می‌شوند:

- AndroidLibXrayLite نسخهٔ v26.12.20
- Aether نسخهٔ v2.5.4
- Zeptun نسخهٔ v1.1.3
- hev-socks5-tunnel نسخهٔ 2.20.0 (hev-r6)
- اسکنر QR با AndroidX CameraX نسخهٔ 1.5.3 و ZXing core نسخهٔ 3.5.4
- فونت‌های Vazirmatn و Rajdhani

متن مجوزهایشان در پوشهٔ [`licenses/`](licenses/) است.

## 🔨 ساخت از سورس

به JDK 17 و Android SDK (پلتفرم 35 و build-tools 35.0.0) نیاز
دارید. Gradle wrapper داخل مخزن است و نیازی به نصب Gradle نیست.

<div dir="ltr">

```sh
git clone https://github.com/justVisiting992/WayOut.git
cd WayOut
./scripts/fetch-cores.sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

</div>

اسکریپت `scripts/fetch-cores.sh` هسته‌های بومی ثابت‌شده در
[`scripts/pins.env`](scripts/pins.env) را دانلود می‌کند، هرکدام را
با sha256 ثابت‌شده‌اش بررسی می‌کند و سر جایشان می‌گذارد:

- `app/libs/libv2ray.aar` برای AndroidLibXrayLite
- `libaether.so` و `libzeptun.so` و `libzeptun-jni.so` و
  `libhev-socks5-tunnel.so` در `app/src/main/jniLibs/arm64-v8a/` و
  `app/src/main/jniLibs/armeabi-v7a/`
- `app/src/main/assets/mixed_seed.txt` برای فهرست فعلی خروجی‌های
  Collector؛ همان فهرست داخلی‌ای که نصب تازه وقتی اولین دانلود
  فهرستش نشد به آن برمی‌گردد

این فایل‌ها در gitignore هستند
و هیچ‌وقت commit نمی‌شوند. همین اسکریپت در CI هم اجرا می‌شود، پس
ساخت محلی و ساخت GitHub Actions دقیقاً همان هسته‌ها را همراه
دارند. APKهای دیباگ در `app/build/outputs/apk/debug/`، برای هر معماری یکی،
ساخته می‌شود. ساخت نسخهٔ رسمی فقط در GitHub Actions امضا می‌شود و
ساخت محلی بدون keystore عمداً بدون امضا می‌ماند.

## 📄 مجوز

WayOut نرم‌افزار آزاد است و با مجوز
<bdi>GNU Affero General Public License</bdi> نسخهٔ ۳ منتشر می‌شود.
متن کامل در فایل [`LICENSE`](LICENSE) است.

<div align="center">

**WayOut** · اتصال بی‌وقفه، با یک ضربه · [⬆️ برگشت به بالا](#wayout)

ساخته شده با عشق ♥️ در ایران

</div>

</div>
