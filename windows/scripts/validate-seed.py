#!/usr/bin/env python3
# Seed guard at fetch time, same floor and cap as Android ListSeed
# and the same parseable verdict as packaging: scripts/seedcheck.py
# mirrors ConfigLinkParser.IsParseable, so fetch and verify-exe
# can never disagree about a seed again.
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from seedcheck import check_seed_bytes, count_parseable

data = open(sys.argv[1], "rb").read()
problem = check_seed_bytes(data, "validate-seed")
if problem:
    print(problem, file=sys.stderr)
    sys.exit(1)
print(f"seed: {count_parseable(data.decode('utf-8', 'replace'))} "
      "distinct parseable configs")
