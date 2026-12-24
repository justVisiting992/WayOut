#!/usr/bin/env python3
# Diff brain-constants.json against the Android source of truth and
# against the compiled C# mirrors (BrainConstants, EngineConstants).
# Usage: check-constants.py [android-project-dir]
# M6 widened: fingerprints, budgets, entry shape, selection, memory,
# ghost, list, speed test and log cap, not only SNI and two numbers.
import json, os, re, sys

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
android = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser('~/workspace/wayout-app/project')
c = json.load(open(os.path.join(root, 'brain-constants.json'), encoding='utf-8'))
fails = []

def read(path):
    try:
        return open(path, encoding="utf-8").read()
    except OSError:
        fails.append(f"missing source file: {path}")
        return ""

def check(name, got, want):
    if got != want:
        fails.append(f"{name} differs: got={got!r} want={want!r}")

def cs_const(text, name):
    m = re.search(rf'\b{name}\s*=\s*("[^"]*"|true|false|[0-9][0-9_]*\.?[0-9]*)\s*;', text)
    if not m:
        return None
    raw = m.group(1)
    if raw.startswith('"'):
        return raw[1:-1]
    if raw in ('true', 'false'):
        return raw == 'true'
    return float(raw.replace('_', '')) if '.' in raw else int(raw.replace('_', ''))

def cs_list(text, name):
    m = re.search(rf'\b{name}\b.*?new\[\]\s*\{{(.*?)\}}', text, re.S)
    return re.findall(r'"([^"]+)"', m.group(1)) if m else None

def kt_const(text, name):
    m = re.search(rf'\b{name}\s*=\s*([0-9][0-9_]*)\s*L?\b', text)
    return int(m.group(1).replace('_', '')) if m else None

eng = os.path.join(android, 'app/src/main/java/app/wayout/engine')
proxy = os.path.join(android, 'app/src/main/java/app/wayout/proxy')
sup = read(os.path.join(eng, 'AetherSupervisor.kt'))
ghost = read(os.path.join(eng, 'GhostEntryGuard.kt'))
dead = read(os.path.join(eng, 'DeadMemoryGuard.kt'))
fpkt = read(os.path.join(eng, 'AetherFingerprint.kt'))
enginekt = read(os.path.join(eng, 'Engine.kt'))
witness = read(os.path.join(eng, 'NetworkWitness.kt'))
speed = read(os.path.join(eng, 'SpeedTest.kt'))
living = read(os.path.join(eng, 'LivingLog.kt'))
countries = read(os.path.join(proxy, 'Countries.kt'))
listseed = read(os.path.join(proxy, 'ListSeed.kt'))
brain = read(os.path.join(root, 'src/WayOut.Core/BrainConstants.cs'))
enginecs = read(os.path.join(root, 'src/WayOut.Engine/EngineConstants.cs'))
fpcs = read(os.path.join(root, 'src/WayOut.Engine/AetherFingerprints.cs'))

# SNI order and entry shape.
m = re.search(r'private val SNIS = listOf\((.*?)\)', sup, re.S)
check("android SNI order", re.findall(r'"([^"]+)"', m.group(1)) if m else [], c['sniOrder'])
check("brain SNI order", cs_list(brain, 'SniOrder'), c['sniOrder'])
if c['entry']['blockedSni'][0] in c['sniOrder']:
    fails.append("blocked SNI present in order")
check("android entry port", kt_const(sup, 'PORT'), 10819)
check("brain entry bind", cs_const(brain, 'EntryBind'), c['entry']['bind'])
check("engine aether port", cs_const(enginecs, 'AetherListenPort'), 10819)
for label, needle in [
        ("protocol", '"--protocol", "masque"'), ("scan", '"--scan", scanMode'),
        ("ip", '"--ip", "both"'), ("masque-sni explicit", '"--masque-sni", sni'),
        ("quick-reconnect", '"--quick-reconnect"'),
        ("no-quick-reconnect", '"--no-quick-reconnect"'),
        ("verified scan", '"verified"'), ("balanced scan", '"balanced"'),
        ("log level", '"--log-level", "info"'),
        ("h3 opener", 'listOf("--opener", "stun")')]:
    if needle not in sup:
        fails.append(f"android entry {label} shape not found: {needle}")
# Ghost recovery batch 2026-12-24: selected dial silence bound is
# one number on both platforms, 10 seconds.
check("android selected dial TLS ms", kt_const(sup, 'SELECTED_DIAL_TLS_MS'), 10000)
chaincs = read(os.path.join(root, 'src/WayOut.Engine/ChainSupervisor.cs'))
if 'TimeSpan.FromSeconds(10)' not in chaincs:
    fails.append("windows selected dial TLS timeout 10s not found")
argscs = read(os.path.join(root, 'src/WayOut.Engine/AetherArguments.cs'))
for needle in ['"--no-quick-reconnect"', '"--scan", attempt.ScanRoad',
               '? "verified" : "balanced"', '"--quick-reconnect"']:
    if needle not in argscs:
        fails.append(f"windows entry shape not found: {needle}")
if '"--fragment"' in sup:
    fails.append("android entry names --fragment")
for name, key in [('EntryProtocol', 'protocol'), ('EntryScan', 'scan'),
                  ('EntryIp', 'ip'), ('H2Flag', 'h2Flag'), ('H3Opener', 'h3Opener'),
                  ('LogLevel', 'logLevel')]:
    check(f"brain {name}", cs_const(brain, name), c['entry'][key])
for name, key in [('SniExplicit', 'sniExplicit'), ('QuickReconnect', 'quickReconnect'),
                  ('NeverFragmentOnIrMci', 'neverFragmentOnIrMci')]:
    check(f"brain {name}", cs_const(brain, name), c['entry'][key])
check("brain blocked SNI", cs_const(brain, 'BlockedSni'), c['entry']['blockedSni'][0])
check("engine blocked SNI", cs_const(enginecs, 'BlockedSni'), c['entry']['blockedSni'][0])
check("brain known MCI h2 lead", cs_const(brain, 'KnownMciH2LeadSni'), c['knownMciLead']['h2'])
check("brain known MCI h3 lead", cs_const(brain, 'KnownMciH3LeadSni'), c['knownMciLead']['h3'])
check("brain learned second", cs_const(brain, 'LearnedSecondOnKnownMci'), c['knownMciLead']['learnedSecond'])
if 'if (carrier == Carrier.H2) "grok.com" else "www.chess.com"' not in sup:
    fails.append("android known MCI leads not found")

# Fingerprints: Android rotation order, brain list, engine All order.
enum_type = dict(re.findall(r'\b(CHROME_120|CHROME|FIREFOX|SEMI_PYTHON|GO)\(\s*"([^"]+)"', fpkt))
m = re.search(r'val ROTATION = listOf\(([^)]*)\)', fpkt)
rotation = [enum_type.get(name.strip()) for name in m.group(1).split(',')] if m else []
check("android fingerprint rotation", rotation, c['fingerprints'])
check("brain fingerprints", cs_list(brain, 'Fingerprints'), c['fingerprints'])
m = re.search(r'Array\.AsReadOnly\(new\[\] \{ ([^}]*) \}\)', fpcs)
cs_names = {'Firefox': 'firefox', 'Chrome120': 'chrome-120', 'Go': 'go',
            'SemiPython': 'semi-python', 'Chrome': 'chrome'}
check("engine fingerprint order",
      [cs_names.get(n.strip()) for n in m.group(1).split(',')] if m else [],
      c['fingerprints'])
check("brain IR-MCI never fingerprint",
      cs_const(brain, 'IrMciNeverFingerprint'), c['irMciNeverFingerprint'])
if c['fingerprints'][-1] != c['irMciNeverFingerprint']:
    fails.append("chrome is not last in fingerprint rotation")

# Budgets, seconds in JSON and brain, milliseconds in Android.
for json_key, brain_name, kt_name in [
        ('provenPeerPerCarrier', 'ProvenPeerPerCarrierSeconds', 'PINNED_BUDGET_MS'),
        ('silentScanCut', 'SilentScanCutSeconds', 'NO_CANDIDATE_QUICK_MS'),
        ('noEvidence', 'NoEvidenceSeconds', 'NO_EVIDENCE_QUICK_MS'),
        ('positiveEvidenceLeadCap', 'PositiveEvidenceLeadCapSeconds', 'LEAD_ATTEMPT_BUDGET_MS'),
        ('deepPass', 'DeepPassSeconds', 'ATTEMPT_BUDGET_MS'),
        ('wholeStartCeiling', 'WholeStartCeilingSeconds', 'TOTAL_BUDGET_MS')]:
    check(f"brain budget {json_key}", cs_const(brain, brain_name), c['budgetsSeconds'][json_key])
    check(f"android budget {json_key}", kt_const(sup, kt_name),
          c['budgetsSeconds'][json_key] * 1000)

# Selection.
check("brain batch width", cs_const(brain, 'BatchWidth'), c['selection']['batchWidth'])
check("engine batch width", cs_const(enginecs, 'BatchWidth'), c['selection']['batchWidth'])
check("brain spares", cs_const(brain, 'Spares'), c['selection']['spares'])
check("engine spares", cs_const(enginecs, 'Spares'), c['selection']['spares'])
check("brain country min", cs_const(brain, 'CountryMinConfigs'), c['selection']['countryMinConfigs'])
check("brain selected below min visible",
      cs_const(brain, 'SelectedCountryBelowMinStaysVisible'),
      c['selection']['selectedCountryBelowMinStaysVisible'])
check("android country min", kt_const(countries, 'MIN_SELECTABLE_CONFIGS'),
      c['selection']['countryMinConfigs'])

# Learned memory and cluster guard.
check("android RX proof bytes", kt_const(ghost, 'RX_PROOF_BYTES'), c['memory']['rxProofBytes'])
check("brain RX proof bytes", cs_const(brain, 'RxProofBytes'), c['memory']['rxProofBytes'])
check("brain max remembered networks",
      cs_const(brain, 'MaxRememberedNetworks'), c['memory']['maxRememberedNetworks'])
check("android max remembered networks", kt_const(sup, 'MAX_LEARNED_NETWORKS'),
      c['memory']['maxRememberedNetworks'])
check("android max proven peers", kt_const(sup, 'MAX_PROVEN_PEERS'), c['memory']['maxProvenPeers'])
check("brain max proven peers", cs_const(brain, 'MaxProvenPeers'), c['memory']['maxProvenPeers'])
check("android cluster min", kt_const(dead, 'CLUSTER_MIN_DISTINCT'), c['clusterGuard']['minDistinct'])
check("brain cluster min", cs_const(brain, 'ClusterGuardMinDistinct'), c['clusterGuard']['minDistinct'])

# Ghost.
check("brain ghost min zero proved", cs_const(brain, 'GhostMinZeroProved'), c['ghost']['minZeroProved'])
check("ghost min equals cluster min", c['ghost']['minZeroProved'], c['clusterGuard']['minDistinct'])
check("brain outside witness", cs_list(brain, 'OutsideWitnessHosts'), c['ghost']['outsideWitness'])
m = re.search(r'IPV4_TARGETS = listOf\(([^)]*)\)', witness)
check("android outside witness",
      re.findall(r'"([^"]+)"', m.group(1)) if m else [], c['ghost']['outsideWitness'])
for brain_name, key in [('GhostSelectionMaxRounds', 'selectionMaxRounds'),
                        ('GhostSelectionBudgetSeconds', 'selectionBudgetSeconds'),
                        ('GhostHandoverMaxRounds', 'handoverMaxRounds'),
                        ('GhostDemoteAfterIncidents', 'demoteAfterIncidents')]:
    check(f"brain {brain_name}", cs_const(brain, brain_name), c['ghost'][key])

# List.
check("brain cache fresh hours", cs_const(brain, 'ListCacheFreshHours'), c['list']['cacheFreshHours'])
check("engine cache fresh hours", cs_const(enginecs, 'CacheFreshHours'), c['list']['cacheFreshHours'])
if 'LIST_CACHE_MAX_AGE_MS = 12L * 60 * 60 * 1000' not in enginekt:
    fails.append("android list cache max age 12h not found")
check("brain list floor", cs_const(brain, 'ListUsableFloor'), c['list']['usableFloor'])
check("engine list floor", cs_const(enginecs, 'UsableListFloor'), c['list']['usableFloor'])
check("android list floor", kt_const(listseed, 'MIN_USABLE_CONFIGS'), c['list']['usableFloor'])
check("brain list cap", cs_const(brain, 'ListSizeCapBytes'), c['list']['sizeCapBytes'])
check("engine list cap", cs_const(enginecs, 'ListSizeCapBytes'), c['list']['sizeCapBytes'])
if 'MAX_BYTES = 16L * 1024 * 1024' not in listseed:
    fails.append("android list size cap 16 MiB not found")

# Heartbeat, speed test, log cap.
check("brain heartbeat seconds", cs_const(brain, 'HeartbeatSeconds'), c['heartbeatSeconds'])
check("brain speed light down", cs_const(brain, 'SpeedTestLightDownMiB'), c['speedTest']['lightDownMiB'])
check("brain speed light up", cs_const(brain, 'SpeedTestLightUpMiB'), c['speedTest']['lightUpMiB'])
if 'LIGHT("Light", 12L * 1024 * 1024, 6L * 1024 * 1024' not in speed:
    fails.append("android light speed sizes not found")
check("brain log cap KB", cs_const(brain, 'LogCapKb'), c['logCapKb'])
if 'MAX_BYTES = 512 * 1024' not in living:
    fails.append("android log cap 512 KB not found")
m = re.search(r'LogCapBytes = (\d+) \* 1024', enginecs)
check("engine log cap KB", int(m.group(1)) if m else None, c['logCapKb'])

# Pins versions named in the engine mirror.
pins = read(os.path.join(root, 'scripts/pins.env'))
for env_name, cs_name in [('AETHER_VERSION', 'AetherVersion'), ('XRAY_VERSION', 'XrayVersion')]:
    m = re.search(rf'{env_name}="([^"]+)"', pins)
    check(f"engine {cs_name} vs pins", cs_const(enginecs, cs_name),
          m.group(1) if m else None)

print("constants diff:", "CLEAN" if not fails else fails)
sys.exit(1 if fails else 0)
