# WayOut.Engine, M1 supervision

Plan sections 3, 5, 10, 12. SOCKS mode chain only; TUN, WFP, system
proxy and helper are M2 and M3 and are not in this folder.

## Files

- `EngineConstants.cs`: values from brain-constants.json and pins.env.
- `CoreProcess.cs`: core spawn discipline, folders, orphan reaping.
- `JobObject.cs`: kill-on-close job for both cores.
- `AetherArguments.cs`: WayOut entry spawn contract, upstream append.
- `AetherFingerprints.cs`: Patt's five fingerprints, tables verbatim.
- `ChainConfig.cs`: serving and test-batch Xray JSON, refusal rules.
- `ChainSupervisor.cs`: fail-closed start, stop, swap, death verdicts.
- `CheckedFirstSelection.cs`: batch 15, first answering serves, spares 4.
- `ListBootstrap.cs`: cache, download, seed precedence.
- `DecisiveLog.cs`: 512 KB cap, redaction, incident lines.

## Copied from PattN (my-releases, read 2026-12-20)

Spawn discipline (ArgumentList, stdin closed, UTF-8 ANSI-stripped pump,
NO_COLOR=1, AETHER_ and RUST_LOG scrub, identity under user state,
whole-tree kill, drain wait, pid leftover guard), fail-closed order
(missing core leaves running cores alone, Xray first, secondary wait
5s, stop Aether then Xray), chain shape (10819, secondary mixed 10822,
rule position 0 to exit-node, upstream append), fingerprint tables,
argument names and order, port picking.

## Adapted, named in each file header

Stricter secondary verdict (no listener, no Aether; PattN starts it
anyway), either core dying stops both, Xray swap under running Aether,
exit outbound chained by dialerProxy and refused when unprovable,
fingerprint default removed, no Psiphon or Tor, Job Object assigned
after start instead of create-suspended, selection and seed semantics
are WayOut's on the copied subprocess shape.

## Not yet proven

Nothing here has compiled (no dotnet in the sandbox) or run on Windows.
Device proof owed at the M1 gate: real connect on MCI and Irancell,
12 MB upload proof, Aether upstream redial across the Xray swap, Job
Object behavior, probe 204 road, log incident line on a forced failure.
The subscription link parser, country proof hook, entry budgets and
brain verdicts are caller work, not in this folder.
