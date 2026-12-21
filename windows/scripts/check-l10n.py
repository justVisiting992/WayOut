#!/usr/bin/env python3
# Completeness check for the four app languages. The Fa, Zh and Ru
# tables in L10n.cs must carry exactly the same keys with no empty
# values, every L10n.T("...") literal in the app sources must be a
# table key, the footer must read exactly in all four languages,
# and the picker must offer en/fa/zh/ru under their native names.
# When the Android tree is present, shared keys must also match the
# Android ZH/RU values verbatim, so the two apps speak one language.
# Usage: check-l10n.py [android-project-dir]
import codecs
import glob
import os
import re
import sys

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
android = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser(
    '~/workspace/wayout-app/project')
fails = []
STR = r'"(?:\\.|[^"\\])*"'


def unq(s):
    inner = s[1:-1]
    if '\\' not in inner:
        return inner
    return codecs.decode(inner.encode('utf-8'), 'unicode_escape') \
        .encode('latin1').decode('utf-8')


def read(path):
    try:
        return open(path, encoding='utf-8').read()
    except OSError:
        fails.append(f'missing source file: {path}')
        return ''


l10n = read(os.path.join(root, 'src/WayOut.App/L10n.cs'))


def cs_table(name):
    start = l10n.find(f'Dictionary<string, string> {name}')
    if start < 0:
        fails.append(f'L10n.cs: no {name} table')
        return {}
    seg = l10n[start:l10n.index('\n    };', start)]
    table = {}
    for k, v in re.findall(r'\[\s*(' + STR + r')\s*\]\s*=\s*(' + STR + r')', seg):
        if unq(k) in table:
            fails.append(f'L10n.cs {name}: duplicate key {unq(k)!r}')
        table[unq(k)] = unq(v)
    return table


fa, zh, ru = cs_table('Fa'), cs_table('Zh'), cs_table('Ru')
for name, table in (('Zh', zh), ('Ru', ru)):
    for key in sorted(set(fa) - set(table)):
        fails.append(f'L10n.cs {name}: missing key {key!r}')
    for key in sorted(set(table) - set(fa)):
        fails.append(f'L10n.cs {name}: extra key {key!r}')
for name, table in (('Fa', fa), ('Zh', zh), ('Ru', ru)):
    for key, value in table.items():
        if not value.strip():
            fails.append(f'L10n.cs {name}: empty value for {key!r}')

# Every displayed literal the code translates must be a table key,
# or that language silently falls back to English.
for path in glob.glob(os.path.join(root, 'src/**/*.cs'), recursive=True):
    for lit in re.findall(r'L10n\.T\(\s*(' + STR + r')', read(path)):
        if unq(lit) not in fa:
            fails.append(f'{os.path.relpath(path, root)}: '
                         f'L10n.T({unq(lit)!r}) is not a table key')
    # Session steps render through L10n.T(step.Text), so their
    # literals are displayed text too and must be table keys.
    for lit in re.findall(r'AddStep\(\s*(' + STR + r')', read(path)):
        if unq(lit) not in fa:
            fails.append(f'{os.path.relpath(path, root)}: '
                         f'AddStep({unq(lit)!r}) is not a table key')

# Dynamic-key roads the L10n.T scan cannot see: tray items,
# update MessageKey, provenance signing identity and speed
# test errors render through L10n.T(variable), so their
# literals are displayed text too.
dynamic = (
    ('src/WayOut.App/Tray.cs',
     r'\b(?:Item|AddMode)\(\s*(' + STR + r')'),
    ('src/WayOut.App/UpdateCheck.cs',
     r'UpdateFailure\.\w+(?:\s+or\s+UpdateFailure\.\w+)?'
     r'\s*=>\s*(' + STR + r')'),
    ('src/WayOut.App/Provenance.cs',
     r'\?\s*(' + STR + r')\s*\n\s*:\s*(' + STR + r')'),
)
for rel, pattern in dynamic:
    for match in re.findall(pattern,
                            read(os.path.join(root, rel))):
        for lit in (match if isinstance(match, tuple)
                    else (match,)):
            if lit and unq(lit) not in fa:
                fails.append(f'{rel}: dynamic key '
                             f'{unq(lit)!r} is not a table key')
speed = read(os.path.join(root, 'src/WayOut.App/SpeedTest.cs'))
for lit in re.findall(r'Error\s*=.*?(' + STR + r')',
                      speed, re.S):
    if unq(lit) and unq(lit) not in fa:
        fails.append(f'SpeedTest.cs: error key {unq(lit)!r} '
                     f'is not a table key')

footer_key = 'Made with love ♥️ in Iran'
footer = {
    'en': footer_key,
    'fa': 'ساخته شده با عشق ♥️ در ایران',
    'zh': '在伊朗用爱制作 ♥️',
    'ru': 'Сделано с любовью ♥️ в Иране',
}
for lang, table in (('fa', fa), ('zh', zh), ('ru', ru)):
    if table.get(footer_key) != footer[lang]:
        fails.append(f'footer {lang}: {table.get(footer_key)!r} '
                     f'!= {footer[lang]!r}')
    if '\n' in footer[lang]:
        fails.append(f'footer {lang}: not one line')

for native in ('"English"', '"پارسی"', '"简体中文"', '"Русский"'):
    if native not in l10n:
        fails.append(f'L10n.cs: native picker name {native} missing')
for const in ('English = "en"', 'Persian = "fa"',
              'Chinese = "zh"', 'Russian = "ru"'):
    if const not in l10n:
        fails.append(f'L10n.cs: language constant {const} missing')

# Android cross-check. A windows-only human run without an
# argument skips it when that tree is absent, but an
# explicit argument (CI passes the repo root) is a promise
# the tree stands there: a moved L10n.kt must fail this
# gate, never silently drop the parity check.
kt_path = os.path.join(
    android, 'app/src/main/java/app/wayout/L10n.kt')
if len(sys.argv) > 1 and not os.path.exists(kt_path):
    fails.append(
        f'Android L10n.kt missing under explicit tree '
        f'{android}: {kt_path}')
if os.path.exists(kt_path):
    kt = read(kt_path)

    def kt_map(name, next_name=None):
        start = kt.index(f'private val {name}:')
        end = kt.index(f'private val {next_name}:', start) \
            if next_name else kt.index('// Long explanations with', start)
        return {unq(k): unq(v) for k, v in re.findall(
            r'(' + STR + r')\s+to\s+(' + STR + r')', kt[start:end])}

    for name, win, andr in (('Zh', zh, kt_map('ZH', 'RU')),
                            ('Ru', ru, kt_map('RU'))):
        for key in sorted(set(win) & set(andr)):
            if win[key] != andr[key]:
                fails.append(f'{name} {key!r}: Windows {win[key]!r} '
                             f'!= Android {andr[key]!r}')

if fails:
    print('check-l10n FAILED:')
    for fail in fails:
        print(' -', fail)
    sys.exit(1)
print(f'check-l10n ok: {len(fa)} keys in fa/zh/ru '
      f'(en is the key itself), footer exact in 4 languages')
