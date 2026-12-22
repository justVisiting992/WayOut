# Workflow copies: separated builds, release coordinator

The three files beside this note mirror the live workflows in
`.github/workflows/`: `android.yml` and `windows.yml` build each
platform alone on ordinary pushes, each on its own paths, and
`build.yml` is the release coordinator only. It calls the chosen
platform workflows at one commit and publishes one bot-authored
release; the platforms input chooses android alone or both, and
a tag push keeps both. The coordinator concurrency group stands
apart from the platform groups, because a reusable workflow and
its caller sharing one group deadlocked the first Android-only
publish run.

Workflow files cannot be pushed through the connector. When one
of these copies changes, replace the whole live file in the
browser, entire file, never a patch snippet, then refresh the
copy here so the static gate keeps gating the shape CI runs.

Signing is self-signed like the APK (user ruling 2026-12-20), no
certificate authority. The WINDOWS_CERT_BASE64 and
WINDOWS_CERT_PASSWORD Actions secrets must exist in the repo,
because no unsigned Windows asset ships and a release run fails
without them. Public fingerprint pin: windows/scripts/pins.env.
