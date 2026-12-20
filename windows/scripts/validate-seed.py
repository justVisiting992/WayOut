#!/usr/bin/env python3
# Seed guard, same floor and cap as Android ListSeed: at least 1000
# distinct parseable config lines, at most 16 MiB. Parseable here means
# a known scheme prefix; the full ProxyLink road ports in M1 and this
# check tightens to it then. Named adaptation, not silent.
import sys
SCHEMES=("vless://","vmess://","trojan://","ss://","hysteria2://","hy2://","tuic://")
data=open(sys.argv[1],'rb').read()
assert len(data)<=16777216, "seed over 16 MiB cap"
lines={l.strip() for l in data.decode('utf-8','ignore').splitlines() if l.strip().startswith(SCHEMES)}
print(f"seed: {len(lines)} distinct parseable configs")
assert len(lines)>=1000, "seed under 1000 floor"
