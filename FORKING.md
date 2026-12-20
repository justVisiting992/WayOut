# Forking WayOut honestly

Forks are welcome. The AGPL gives you the code; this page
gives you the checklist that keeps a fork clean, so users
are never confused about whose build they run.

1. Keep LICENSE, NOTICE and the SPDX headers. Modified
   versions carry prominent modification notices, stay under
   the AGPL as a whole, and publish corresponding source.
2. Give the fork its own name, icon, package name, signing
   key, update endpoint and announcement endpoint. Never
   ship a fork that can update over, or be mistaken for, an
   official WayOut build.
3. Keep upstream attribution: based on WayOut, with a link
   to https://github.com/justVisiting992/WayOut. The About
   provenance block is built for this: update the fork fields,
   keep the upstream line.
4. Bundled engines keep their own licenses in licenses/.
   Their notices travel with your build too.
5. Do not present the fork as official, do not reuse the
   channel or release identity, and do not strip provenance
   strings, tests or headers to make the ancestry invisible.

A fork that does these things has the project's blessing and
full function. Nothing in the code punishes it.
