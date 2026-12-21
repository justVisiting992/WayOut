# Vazirmatn fonts

The three TTF files are not duplicated here. They already live in this
repository as base64 chunks under app/font/ (the founded road Android
uses, because the GitHub connector push is text only), and the Windows
build decodes them from there with scripts/decode-fonts.py, verifying
SHA-256 before use:

- Vazirmatn-Regular.ttf ac74c5afbeec8c8284f60e0b87c1551f8dd2720b5c3c44a0d04efbcd964e1a41
- Vazirmatn-Medium.ttf aefc0078da74a7f69a4bdafdf10b21ca142327e5aef13163854d59db8809eb28
- Vazirmatn-Bold.ttf 547eac7cc61797e2c0598e98587072835868968ef274031b12acda12c25b6e43

Verified 2026-12-20: decoding app/font/vazirmatn_regular.ttf.b64.* and
app/font/vazirmatn_medium.ttf.b64.* and
app/font/vazirmatn_bold.ttf.b64.* reproduces exactly these hashes, byte
identical to the local M0 font files. License: licenses/Vazirmatn-LICENSE.txt
at the repository root.
