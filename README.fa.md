<div dir="rtl" align="right">

<div dir="rtl" align="center">

&#x200F;[<img src="docs/lion-and-sun-flag.svg" width="22" alt="پرچم شیر و خورشید"> پارسی](README.fa.md) · &#x200F;[English 🇬🇧](README.md) · &#x200F;[简体中文 🇨🇳](README.zh-CN.md) · &#x200F;[Русский 🇷🇺](README.ru.md)

<img src="docs/icon.png" width="128" alt="آیکون WayOut">

# WayOut

**اتصال بی‌وقفه، با یک ضربه.**

</div>

<p dir="rtl" align="right">&#x200F;WayOut برنامه‌ای اندرویدی برای اتصال از شبکه‌های فیلترشده است، به‌خصوص در ایران. در حالت پیش‌فرض، ترافیک شما اول از WARP می‌گذرد و بعد از یک خروجی بررسی‌شده به اینترنت می‌رسد. اگر بخواهید، حالت فقط WARP هم هست؛ آنجا خروجی جداگانه‌ای در کار نیست و کشور خروجی دست شما نیست.</p>

<div dir="rtl" align="center">

[![Version](https://img.shields.io/badge/version-v0.9.21--beta-0ea472?style=for-the-badge&labelColor=404040)](https://github.com/justVisiting992/WayOut/releases/tag/v0.9.21-beta)
[![License](https://img.shields.io/badge/license-AGPL--3.0-orange?style=for-the-badge&labelColor=404040)](LICENSE)

![Entry](https://img.shields.io/badge/ENTRY-WARP-00838F?style=for-the-badge&labelColor=404040)
![Exit](https://img.shields.io/badge/EXIT-CHAINED_OR_WARP--ONLY-00C853?style=for-the-badge&labelColor=404040)
![Checked first](https://img.shields.io/badge/CHECKED--FIRST-THEN_SERVED-7B1FA2?style=for-the-badge&labelColor=404040)

![Android](https://img.shields.io/badge/Android-arm64--v8a_%2B_armeabi--v7a-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=404040)
![Languages](https://img.shields.io/badge/LANGUAGES-ENGLISH_%C2%B7_PARSI_%C2%B7_ZH_%C2%B7_RU-1E88E5?style=for-the-badge&labelColor=404040)
![Updates](https://img.shields.io/badge/UPDATES-VIA_GITHUB-FF9800?style=for-the-badge&labelColor=404040)

</div>

<div dir="rtl" align="center">

**[⬇️ دانلود](#download) · [📸 عکس‌ها](#screenshots) · [✨ امکانات](#features) · [🔗 چطور کار می‌کند](#how-it-works) · [⚠️ دانستنی‌ها](#good-to-know) · [❤️ حمایت](#support) · [🙏 ساخته‌شده بر پایهٔ](#built-on)**

</div>

---

نیازی به جست‌وجوی کانفیگ ندارید. WayOut ورودی WARP را برقرار
می‌کند، فهرست کانفیگ‌ها را از داخل همان تونل می‌گیرد و آن‌ها را
با ترتیب تصادفی بررسی می‌کند تا اولین خروجی سالم را بیابد. اگر
کشوری انتخاب کرده باشید، کشور خروجی پیش از اتصال بررسی می‌شود.
انتخاب دستی فقط به خواست خودتان است.

</div>

> [!IMPORTANT]
> <p dir="rtl" align="right">&#x200F;WayOut هنوز نسخهٔ آزمایشی عمومی است و هر روز روی شبکهٔ واقعی ایران آزمایش می‌شود. اگر مشکلی پیش آمد، گزارش همراه با لاگ بیشترین کمک را می‌کند.</p>

<div dir="rtl" align="right">

## <a id="download"></a>⬇️ دانلود

<div dir="rtl" align="center">

<p dir="rtl" align="center">&#x200F;<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-arm64-v8a.apk"><img alt="Download WayOut v0.9.21-beta arm64-v8a APK" src="https://img.shields.io/badge/DOWNLOAD-arm64--v8a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a>
<a href="https://github.com/justVisiting992/WayOut/releases/download/v0.9.21-beta/WayOut-v0.9.21-beta-armeabi-v7a.apk"><img alt="Download WayOut v0.9.21-beta armeabi-v7a APK" src="https://img.shields.io/badge/DOWNLOAD-armeabi--v7a_v0.9.21--beta-1F7A3D?style=for-the-badge&logo=android&logoColor=3DDC84&labelColor=404040"></a></p>

</div>

<p dir="rtl" align="right">&#x200F;WayOut روی اندروید ۱۰ (API 29) و بالاتر، روی گوشی و تبلت arm64 و armv7 کار می‌کند. هر نسخه دو APK دارد: <code dir="ltr">arm64-v8a</code> برای تقریباً همهٔ گوشی‌های پس از ۲۰۱۵ و <code dir="ltr">armeabi-v7a</code> برای گوشی‌های قدیمی‌تر ۳۲ بیتی. اگر مطمئن نیستید، اول arm64 را امتحان کنید؛ روی گوشی ناسازگار نصب نمی‌شود و آن‌گاه نوبت armv7 است.</p>

حداقل نسخه برای هر دو معماری اندروید ۱۰ است، چون هسته‌های همراه
برای همین نسخه ساخته شده‌اند؛ روی اندروید قدیمی‌تر، WayOut نصب
نمی‌شود. نسخه‌های قبلی در
**[صفحهٔ نسخه‌ها](https://github.com/justVisiting992/WayOut/releases)**
هستند. نسخهٔ تازه روی نسخهٔ قبلی نصب می‌شود و تنظیمات و هویت
ذخیره‌شدهٔ WARP شما باقی می‌ماند. فعلاً فقط اندروید منتشر شده
است؛ نسخهٔ ویندوز بعداً می‌آید و هنوز منتشر نشده است. ساخت
armv7 نیز هنوز روی
دستگاه واقعی armv7 اثبات نشده است.

پیش از نصب، دانلود را بررسی کنید. همهٔ APKها با یک گواهی امضا
می‌شوند و اثر انگشت SHA-256 آن چنین است:

<div dir="ltr" align="left">

```text
b18406d4cdbc2b867b85dbdcbcc92dbd7b06c5254342b87b16f77bc8f4754df6
```

</div>

دستور `apksigner verify --print-certs WayOut-*.apk` را با
build-tools اندروید SDK اجرا کنید. اگر اثر انگشت متفاوت بود،
فایل نسخهٔ WayOut نیست.

</div>

> [!CAUTION]
> <p dir="rtl" align="right">داده‌های برنامه را پاک نکنید؛ هویت ذخیره‌شدهٔ WARP پاک می‌شود و ممکن است شبکه جلوی ثبت‌نام تازه را بگیرد.</p>

<div dir="rtl" align="right">

## <a id="screenshots"></a>📸 عکس‌ها

<table dir="rtl" align="center">
<tr>
<th dir="rtl" align="center">پارسی</th>
<th dir="rtl" align="center">&#x200F;AMOLED</th>
<th dir="rtl" align="center">روشن</th>
<th dir="rtl" align="center">تیره</th>
</tr>
<tr>
<td dir="rtl" align="center"><img src="docs/screenshots/04-main-persian.png" width="200" alt="صفحهٔ اصلی پارسی"></td>
<td dir="rtl" align="center"><img src="docs/screenshots/03-main-amoled.png" width="200" alt="صفحهٔ اصلی AMOLED"></td>
<td dir="rtl" align="center"><img src="docs/screenshots/02-main-light.png" width="200" alt="صفحهٔ اصلی روشن"></td>
<td dir="rtl" align="center"><img src="docs/screenshots/01-main-dark.png" width="200" alt="صفحهٔ اصلی تیره"></td>
</tr>
</table>

<table dir="rtl" align="center">
<tr>
<th dir="rtl" align="center">مراحل اتصال</th>
<th dir="rtl" align="center">تست سرعت</th>
<th dir="rtl" align="center">تمیزی IP</th>
<th dir="rtl" align="center">کشور خروجی</th>
</tr>
<tr>
<td dir="rtl" align="center"><img src="docs/screenshots/08-session-steps.png" width="200" alt="مراحل اتصال"></td>
<td dir="rtl" align="center"><img src="docs/screenshots/07-speed-test.png" width="200" alt="تست سرعت"></td>
<td dir="rtl" align="center"><img src="docs/screenshots/06-ip-cleanness.png" width="200" alt="تمیزی IP"></td>
<td dir="rtl" align="center"><img src="docs/screenshots/05-exit-country.png" width="200" alt="کشور خروجی"></td>
</tr>
</table>

## <a id="features"></a>✨ امکانات

<table dir="rtl" width="100%">
<tr>
<th dir="rtl" align="center"></th>
<th dir="rtl" align="right">امکان</th>
<th dir="rtl" align="right">چه کار می‌کند</th>
</tr>
<tr>
<td dir="rtl" align="center">🚪</td>
<td dir="rtl" align="right"><b>راه‌های ورودی WARP</b></td>
<td dir="rtl" align="right">برای ورودی WARP، MASQUE روی HTTP/2 و HTTP/3 با opener خودکار STUN و QUIC v2 برابر و بدون حق تقدم امتحان می‌شوند. اگر کار نکنند، IPv4 و IPv6 اجباری و سپس WireGuard راه فرار است. اگر WireGuard آخرین مسیر موفق همین شبکه بوده باشد، دفعهٔ بعد اول امتحان می‌شود. گیت‌وی موفق قبلی اول امتحان می‌شود؛ اگر از کار افتاده باشد یا handshake کند ولی داده‌ای عبور ندهد، WayOut اسکن می‌کند و گیت‌وی تازه‌ای می‌یابد.</td>
</tr>
<tr>
<td dir="rtl" align="center">👆</td>
<td dir="rtl" align="right"><b>اتصال با یک ضربه</b></td>
<td dir="rtl" align="right">بررسی پیش از اتصال است. ورودی و خروجی سالم خودکار یافته و با ترافیک واقعی آزمایش می‌شوند؛ ضربان اتصال جریان را زنده نگه می‌دارد. handshake یا پینگ به‌تنهایی کافی نیست. در حالت زنجیره‌ای چهار خروجی آماده نیز هست تا هنگام توقف خروجی فعلی، یا با انتخاب شما، جابه‌جایی بی‌درنگ انجام شود.</td>
</tr>
<tr>
<td dir="rtl" align="center">🌍</td>
<td dir="rtl" align="right"><b>انتخاب خروجی</b></td>
<td dir="rtl" align="right">پیش‌فرض، حالت خودکار زنجیره‌ای است. فقط WARP، کشور مشخص، خروجی ذخیره‌شده، اشتراک یا کانفیگ خودتان را نیز می‌توانید انتخاب کنید. کانفیگ مشخص ذخیره‌شده پس از بستن برنامه و در اتصال بعدی باقی می‌ماند و اگر از کار افتاده باشد، شکست آن روشن اعلام می‌شود. هر جا نام ایران آمده، پرچم شیر و خورشید است.</td>
</tr>
<tr>
<td dir="rtl" align="center">🎮</td>
<td dir="rtl" align="right"><b>فقط WARP و حالت بازی</b></td>
<td dir="rtl" align="right">در فقط WARP خروجی جداگانه‌ای زنجیر نمی‌شود؛ آی‌پی Cloudflare موقعیت تقریبی شما را اعلام می‌کند و کشور دست شما نیست. پروتکل ترجیحی می‌تواند خودکار، MASQUE h2، MASQUE h3 یا WireGuard باشد: اول همان امتحان می‌شود، اگر ترافیک را عبور ندهد بقیه به نوبت می‌آیند و وضعیت، پروتکل نهایی را اعلام می‌کند. حالت بازی کیفیت مسیر را با UDP می‌سنجد و فقط در نتیجهٔ ضعیف یا نامعلوم پروتکل دیگری را امتحان می‌کند. تنظیم تفکیک برنامه دقیقاً همان می‌ماند که ذخیره کرده‌اید.</td>
</tr>
<tr>
<td dir="rtl" align="center">📚</td>
<td dir="rtl" align="right"><b>اشتراک‌ها</b></td>
<td dir="rtl" align="right">لینک اشتراک یا کانفیگ را بچسبانید یا QR آن را اسکن کنید تا به مجموعهٔ خودکار افزوده شود. اگر خودتان انتخابش کنید، اتصال فقط در همان مجموعه می‌چرخد.</td>
</tr>
<tr>
<td dir="rtl" align="center">🛡️</td>
<td dir="rtl" align="right">&#x200F;<b>VPN یا فقط پروکسی</b></td>
<td dir="rtl" align="right">یا کل گوشی از تونل می‌گذرد، یا فقط پروکسی SOCKS محلی دارید و اجازهٔ VPN لازم نیست.</td>
</tr>
<tr>
<td dir="rtl" align="center">🔒</td>
<td dir="rtl" align="right">&#x200F;<b>Kill switch و Always-on</b></td>
<td dir="rtl" align="right">در حالت VPN، هنگام جست‌وجوی خروجی، تعویض آن یا بروز خطا، ترافیک نگه داشته می‌شود تا بدون تونل بیرون نرود. راهنمای Always-on تنظیمات VPN اندروید را باز می‌کند. برنامه‌های کنارگذاشته‌شده در تفکیک برنامه، به انتخاب شما مستقیم می‌مانند.</td>
</tr>
<tr>
<td dir="rtl" align="center">📶</td>
<td dir="rtl" align="right"><b>اشتراک‌گذاری در شبکه</b></td>
<td dir="rtl" align="right">گوشی‌های دیگر روی همان Wi-Fi یا هات‌اسپات می‌توانند با اسکن QR از اتصال شما استفاده کنند. پورت، نام کاربری و رمز را خودتان تعیین می‌کنید.</td>
</tr>
<tr>
<td dir="rtl" align="center">🧭</td>
<td dir="rtl" align="right"><b>مسیریابی و پروکسی به تفکیک برنامه</b></td>
<td dir="rtl" align="right">سایت‌های ایرانی و محلی را می‌توانید مستقیم باز کنید، تبلیغات را ببندید و برنامه‌های عبوری از تونل را انتخاب کنید. مستقیم رفتن شبکهٔ محلی در تنظیمات مسیریابی است و نام‌ها و نشانی‌های دور زدن دستی نیز مستقیم می‌روند.</td>
</tr>
<tr>
<td dir="rtl" align="center">💧</td>
<td dir="rtl" align="right"><b>تمیزی IP</b></td>
<td dir="rtl" align="right">هر خروجی امتیاز تمیزی دارد. با یک ضربه، فهرست کامل بررسی‌ها را می‌بینید: امتیاز ایمنی، ریسک، کشور، شهر، سازمان و ASN را می‌بینید.</td>
</tr>
<tr>
<td dir="rtl" align="center">🚀</td>
<td dir="rtl" align="right"><b>تست سرعت</b></td>
<td dir="rtl" align="right">تأخیر، جیتر و سرعت دانلود و آپلود در همان زنجیرهٔ اتصال سنجیده می‌شود. حالت پیش‌فرض سبک است و حدود 18 MB مصرف می‌کند. دانلود 20، 50، 100 یا 500 MB نیز ممکن است و آپلود نصف آن است. هزینهٔ هر تست پیش از شروع مشخص است؛ با تعویض خروجی یا قطع اتصال، نتیجه از نو آغاز می‌شود.</td>
</tr>
<tr>
<td dir="rtl" align="center">📈</td>
<td dir="rtl" align="right"><b>ترافیک زنده</b></td>
<td dir="rtl" align="right">سرعت لحظه‌ای و مجموع ترافیک را همراه نمودار روی صفحهٔ اصلی می‌بینید.</td>
</tr>
<tr>
<td dir="rtl" align="center">🔌</td>
<td dir="rtl" align="right"><b>اتصال‌ها</b></td>
<td dir="rtl" align="right">هر اتصال زنده را می‌بینید و مشخص است مال کدام برنامه است.</td>
</tr>
<tr>
<td dir="rtl" align="center">📍</td>
<td dir="rtl" align="right"><b>جعل GPS</b></td>
<td dir="rtl" align="right">هنگام اتصال، موقعیت GPS در کشور خروجی نشان داده می‌شود. WayOut را در گزینه‌های توسعه‌دهنده به‌عنوان برنامهٔ موقعیت ساختگی انتخاب کنید. در حالت فقط پروکسی یا با تفکیک برنامه، جعل GPS کامل کنار می‌ایستد و با قطع اتصال، موقعیت واقعی بازمی‌گردد.</td>
</tr>
<tr>
<td dir="rtl" align="center">🪜</td>
<td dir="rtl" align="right"><b>مراحل اتصال و لاگ</b></td>
<td dir="rtl" align="right">مراحل اتصال با زبان ساده نشان داده می‌شود و لاگ کامل را می‌توانید به اشتراک بگذارید. پس از ثابت شدن اتصال، پروتکل، آی‌پی و پورت هر ورودی برقرارشده جداگانه می‌آید. پینگ فقط با ضربهٔ شما سنجیده می‌شود.</td>
</tr>
<tr>
<td dir="rtl" align="center">🦁</td>
<td dir="rtl" align="right"><b>پارسی، English، 简体中文، Русский</b></td>
<td dir="rtl" align="right">پارسی کامل با فونت Vazirmatn و چیدمان درست راست‌به‌چپ است. چینی ساده و روسی نیز طبیعی نوشته شده‌اند، نه کلمه‌به‌کلمه. در نخستین اجرا زبان گوشی انتخاب می‌شود.</td>
</tr>
<tr>
<td dir="rtl" align="center">🎨</td>
<td dir="rtl" align="right"><b>تم‌ها</b></td>
<td dir="rtl" align="right">تیره، روشن، مشکی خالص AMOLED، هماهنگ با سیستم، هفت رنگ و Material You.</td>
</tr>
<tr>
<td dir="rtl" align="center">📐</td>
<td dir="rtl" align="right"><b>چیدمان واکنش‌گرا</b></td>
<td dir="rtl" align="right">در گوشی چیدمان یک‌ستونه است. در حالت افقی و روی تبلت، دکمهٔ روشن و خاموش سمت چپ است و وضعیت، ترافیک و کشور در ستون راست اسکرول می‌شوند. در پنجرهٔ کوتاه نیز صفحه اسکرول می‌شود و چیزی بریده نمی‌شود.</td>
</tr>
<tr>
<td dir="rtl" align="center">📣</td>
<td dir="rtl" align="right"><b>اطلاعیه‌ها</b></td>
<td dir="rtl" align="right">می‌توانم از فایلی عمومی در همین مخزن پیامی یک‌باره به برنامه‌های نصب‌شده بفرستم. پیام پس از اتصال، یک بار و به زبان شما نشان داده می‌شود و نیازی به نسخهٔ تازه نیست.</td>
</tr>
<tr>
<td dir="rtl" align="center">🔄</td>
<td dir="rtl" align="right"><b>به‌روزرسانی و کاشی</b></td>
<td dir="rtl" align="right">برنامه نسخه‌های GitHub، از جمله آزمایشی‌ها، را بررسی و APK تازه را پیشنهاد می‌کند. با کاشی تنظیمات سریع بدون باز کردن برنامه وصل و قطع می‌شوید؛ نگه داشتن کاشی صفحهٔ اصلی را باز می‌کند.</td>
</tr>
</table>

## <a id="how-it-works"></a>🔗 چطور کار می‌کند

```mermaid
flowchart RL
    A["📱 گوشی شما"] --> B["🚪 ورودی WARP<br/>MASQUE h2 و h3، راه فرار WireGuard"]
    B --> C["🌍 کانفیگ خروجی<br/>بررسی‌شده، کشور ثابت‌شده"]
    C --> D["🌐 اینترنت"]
```

۱. **ورودی.** Aether تونل WARP را روی MASQUE باز می‌کند. روی
شبکهٔ تازه، HTTP/2 و HTTP/3 با opener خودکار برابر امتحان
می‌شوند. در HTTP/3، پیش از handshake مربوط به QUIC درخواست‌های
STUN به سبک ICE و یک بستهٔ QUIC v2 فرستاده می‌شود تا جریان UDP باز شود؛ این برای
فایروالی است که جریان ناشناخته را پس از چند بسته می‌بندد و کل
جریان را رد می‌کند.

اگر مسیری پس از کار کردن سیاه شود، چه هنگام دانلود فهرست
کانفیگ‌ها چه هنگام بررسی آن‌ها، WayOut مسیر دیگر را در دورهایی
محدود امتحان می‌کند. مسیری که ترافیک واقعی را عبور داده باشد،
از جمله با دانلود کامل فهرست از داخل ورودی، دفعهٔ بعد اول
می‌آید. SNI،
fingerprint و گیت‌وی‌های ثابت IPv4 و IPv6 با هر شبکه وفق داده
می‌شوند و هویت ذخیره‌شدهٔ WARP برای اتصال دوبارهٔ سریع
می‌ماند. اگر MASQUE عادی کار نکند، IPv4 و IPv6 اجباری و سپس
WireGuard امتحان می‌شود. گیت‌وی به‌یادمانده اول است؛ اگر از کار
بیفتد یا handshake کند ولی داده عبور ندهد، WayOut گیت‌وی
تازه‌ای اسکن می‌کند.

۲. **خروجی.** کانفیگ‌های فهرست داخلی، اشتراک‌ها و خروجی‌های
ذخیره‌شده از داخل ورودی بررسی می‌شوند، نه مستقیم از شبکهٔ شما.
نخستین کانفیگ سالم که کشور انتخاب‌شده را ثابت کند خروجی می‌شود.
در فقط WARP این مرحله نیست. کانفیگ مشخص ذخیره‌شده همان به کار
می‌رود و اگر از کار افتاده باشد، شکستش روشن اعلام می‌شود.

۳. **تونل.** Zeptun ترافیک گوشی را به هستهٔ Xray می‌رساند تا از
خروجی زنجیره‌شده پشت ورودی بگذرد. اگر خروجی متوقف شود، خروجی
آماده‌ای جای آن را می‌گیرد؛ خروجی سنجاق‌شده هرگز خودکار عوض
نمی‌شود.

فهرست کانفیگ‌ها از داخل تونل گرفته و روی گوشی ذخیره می‌شود؛ پس
اتصال حتی با فهرست قدیمی آغاز می‌شود و فهرست در پس‌زمینه تازه
می‌شود.

## <a id="good-to-know"></a>⚠️ دانستنی‌ها

</div>

> [!WARNING]
> <p dir="rtl" align="right">اشتراک‌گذاری شبکهٔ محلی پیش‌فرض خاموش است و در تنظیمات روشن می‌شود. هنگام اتصال روی پورت 11080 گوش می‌دهد و تا وقتی رمز نگذارید، رمز ندارد. هر کس روی همان Wi-Fi یا هات‌اسپات که نشانی را بداند می‌تواند از آن استفاده کند؛ در شبکهٔ نامطمئن حتماً رمز بگذارید.</p>

<div dir="rtl" align="right">

<details dir="rtl" align="right">
<summary dir="rtl" align="right"><b>پورت‌ها و مسیریابی، جزئیات ریز</b></summary>

<ul dir="rtl" align="right">
<li dir="rtl" align="right">هنگام اتصال، دو پورت SOCKS روی گوشی گوش می‌دهند: 11079 برای اتصال کامل و 10819 فقط برای ورودی WARP. هر دو بدون رمزند و از گوشی بیرون نمی‌روند، اما برنامه‌ای که پورت را بداند می‌تواند مستقیم وصل شود و از مسیریابی و تفکیک برنامه بگذرد.</li>
<li dir="rtl" align="right">با مسیریابی روشن، سایت‌ها و نشانی‌های ایرانی و محلی و نیز BitTorrent مستقیم می‌روند. تبلیغات و UDP روی پورت 443 بسته می‌شوند. نام‌های مستقیم و دور زدن دستی در محدودهٔ FakeDNS و حل‌کنندهٔ داخلی گوشی می‌مانند و روی گوشی حل می‌شوند. بقیه از راه خروجی، و در فقط WARP از راه WARP، با Google DoH حل می‌شوند. تنظیم جداگانه‌ای برای انتخاب DNS نیست.</li>
</ul>

</details>

## <a id="support"></a>❤️ از من حمایت کنید

<p dir="rtl" align="right">&#x200F;WayOut رایگان و مستقل است و یک نفر آن را می‌سازد و نگه می‌دارد. این کار وقت و تلاش زیادی می‌خواهد؛ اگر به کارتان آمده است، لطفاً کمک مالی را در نظر بگیرید.</p>

<table dir="rtl" width="100%">
<tr><th dir="rtl" align="right">ارز</th><th dir="rtl" align="right">شبکه</th><th dir="rtl" align="right">نشانی</th></tr>
<tr><td dir="rtl" align="right">&#x200F;USDT</td><td dir="rtl" align="right">&#x200F;TRC20</td><td dir="ltr" align="right"><code>TM1af8sE86r61wqwpuicD46EK622FWDnut</code></td></tr>
<tr><td dir="rtl" align="right">&#x200F;USDT</td><td dir="rtl" align="right">&#x200F;BEP20</td><td dir="ltr" align="right"><code>0xfbd156D521455C7438BB13112dDaEF7dD172a3e2</code></td></tr>
<tr><td dir="rtl" align="right">&#x200F;TON (GRAM)</td><td dir="rtl" align="right">&#x200F;TON</td><td dir="ltr" align="right"><code>UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5</code></td></tr>
</table>

پیش از ارسال شبکه را بررسی کنید؛ ارز دیجیتال روی شبکهٔ اشتباه
ممکن است برای همیشه از دست برود.

## <a id="built-on"></a>🙏 ساخته‌شده بر پایهٔ

<p dir="rtl" align="right">&#x200F;WayOut بر کار ثابت‌شدهٔ دیگران ایستاده است و اعتبارشان اینجاست:</p>

<table dir="rtl" width="100%">
<tr>
<th dir="rtl" align="right">پروژه</th>
<th dir="rtl" align="right">&#x200F;WayOut چه چیزی از آن گرفته است</th>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;<a href="https://github.com/patterniha/PattNG">PattNG</a> از patterniha</td>
<td dir="rtl" align="right">روش تونل، بررسی کانفیگ، مسیریابی و DNS</td>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;<a href="https://github.com/CluvexStudio/Aether">Aether</a> از CluvexStudio، در فورک patterniha</td>
<td dir="rtl" align="right">ورودی WARP روی MASQUE و WireGuard</td>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;<a href="https://github.com/patterniha/AndroidLibXrayLite">AndroidLibXrayLite</a> همراه هستهٔ Xray</td>
<td dir="rtl" align="right">موتور پروکسی</td>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;<a href="https://github.com/Noisemux/Zeptun">Zeptun</a> از Noisemux</td>
<td dir="rtl" align="right">لایهٔ TUN و جایگزین آن، hev-socks5-tunnel</td>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;<a href="https://github.com/appshubcc/Bettbox">Bettbox</a></td>
<td dir="rtl" align="right">امتیاز تمیزی IP، طراحی تست سرعت و نمای اتصال‌ها</td>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;TunnelMonitor از Mullvad</td>
<td dir="rtl" align="right">نگهبان توقف اتصال</td>
</tr>
<tr>
<td dir="rtl" align="right">&#x200F;Windscribe</td>
<td dir="rtl" align="right">لرزش‌ها، مدل Kill switch و Always-on و جعل GPS</td>
</tr>
</table>

اجزای همراه هنگام ساخت با نسخه‌های ثابت گرفته می‌شوند:

<ul dir="rtl" align="right">
<li dir="rtl" align="right">&#x200F;AndroidLibXrayLite نسخهٔ v26.12.20</li>
<li dir="rtl" align="right">&#x200F;Aether نسخهٔ v2.5.4</li>
<li dir="rtl" align="right">&#x200F;Zeptun نسخهٔ v1.1.3</li>
<li dir="rtl" align="right">&#x200F;hev-socks5-tunnel نسخهٔ 2.20.0 (hev-r6)</li>
<li dir="rtl" align="right">اسکنر QR با AndroidX CameraX نسخهٔ 1.5.3 و ZXing core نسخهٔ 3.5.4</li>
<li dir="rtl" align="right">فونت‌های Vazirmatn و Rajdhani</li>
</ul>

متن مجوزها در پوشهٔ <a href="licenses/"><code dir="ltr"><bdi>licenses/</bdi></code></a> است.

## 🔨 ساخت از سورس

برای ساخت به JDK 17 و Android SDK با پلتفرم 35 و build-tools
35.0.0 نیاز دارید. Gradle wrapper در مخزن است و نصب Gradle
لازم نیست.

<div dir="ltr" align="left">

```sh
git clone https://github.com/justVisiting992/WayOut.git
cd WayOut
./scripts/fetch-cores.sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

</div>

اسکریپت `scripts/fetch-cores.sh` هسته‌های بومی ثابت‌شده در
[`scripts/pins.env`](scripts/pins.env) را دانلود می‌کند، sha256
هر یک را بررسی می‌کند و سر جایش می‌گذارد:

<ul dir="rtl" align="right">
<li dir="rtl" align="right">&#x200F;<code dir="ltr">app/libs/libv2ray.aar</code> برای AndroidLibXrayLite</li>
<li dir="rtl" align="right">&#x200F;<code dir="ltr">libaether.so</code> و <code dir="ltr">libzeptun.so</code> و <code dir="ltr">libzeptun-jni.so</code> و <code dir="ltr">libhev-socks5-tunnel.so</code> در <code dir="ltr"><bdi>app/src/main/jniLibs/arm64-v8a/</bdi></code> و <code dir="ltr"><bdi>app/src/main/jniLibs/armeabi-v7a/</bdi></code></li>
<li dir="rtl" align="right">&#x200F;<code dir="ltr">app/src/main/assets/mixed_seed.txt</code> برای فهرست فعلی خروجی‌های Collector؛ همان فهرست داخلی که نصب تازه، اگر نخستین دانلود فهرست نشد، به آن بازمی‌گردد.</li>
</ul>

این فایل‌ها در gitignore هستند و commit نمی‌شوند. همین اسکریپت
در CI اجرا می‌شود، پس ساخت محلی و GitHub Actions دقیقاً همان
هسته‌ها را دارند. APKهای دیباگ هر معماری در
<code dir="ltr"><bdi>app/build/outputs/apk/debug/</bdi></code> ساخته می‌شوند. ساخت رسمی فقط در
GitHub Actions امضا می‌شود و ساخت محلی بدون keystore عمداً بدون
امضا می‌ماند.

## 📄 مجوز

<p dir="rtl" align="right">&#x200F;WayOut نرم‌افزار آزاد است و با مجوز <bdi>GNU Affero General Public License</bdi> نسخهٔ ۳ منتشر می‌شود؛ متن کامل در <a href="LICENSE"><code dir="ltr">LICENSE</code></a> است.</p>

<div dir="rtl" align="center">

<p dir="rtl" align="center">&#x200F;<strong>WayOut</strong> · اتصال بی‌وقفه، با یک ضربه · <a href="#wayout">⬆️ برگشت به بالا</a></p>

<p dir="rtl" align="center">ساخته شده با عشق ♥️ در ایران</p>

</div>

</div>
