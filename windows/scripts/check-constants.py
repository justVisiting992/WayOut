#!/usr/bin/env python3
# Diff brain-constants.json against the Android source of truth.
# Usage: check-constants.py [android-project-dir]
import json,os,re,sys
root=os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
android=sys.argv[1] if len(sys.argv)>1 else os.path.expanduser('~/workspace/wayout-app/project')
c=json.load(open(os.path.join(root,'brain-constants.json')))
sup=open(os.path.join(android,'app/src/main/java/app/wayout/engine/AetherSupervisor.kt')).read()
ghost=open(os.path.join(android,'app/src/main/java/app/wayout/engine/GhostEntryGuard.kt')).read()
dead=open(os.path.join(android,'app/src/main/java/app/wayout/engine/DeadMemoryGuard.kt')).read()
fails=[]
m=re.search(r'private val SNIS = listOf\((.*?)\)',sup,re.S)
snis=re.findall(r'"([^"]+)"',m.group(1)) if m else []
if snis!=c['sniOrder']: fails.append(f"SNI order differs: android={snis}")
if 'const val PORT = 10819' not in sup: fails.append("entry port 10819 not found")
if f"RX_PROOF_BYTES = {c['memory']['rxProofBytes']}L" not in ghost: fails.append("RX proof bytes differ")
if f"CLUSTER_MIN_DISTINCT = {c['clusterGuard']['minDistinct']}" not in dead: fails.append("cluster min differs")
if 'www.cloudflare.com' in c['sniOrder']: fails.append("blocked SNI present in order")
print("constants diff:", "CLEAN" if not fails else fails)
sys.exit(1 if fails else 0)
