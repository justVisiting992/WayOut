# Hand paste needed: .github/workflows/build.yml

Workflow files cannot be pushed through the connector. When the
user decides, replace the whole `.github/workflows/build.yml` in
the WayOut repo with `build.yml` beside this file, entire file,
never a patch snippet. It is the live workflow plus: a
build-windows job (path-filtered on ordinary pushes, always on a
release run), and the publish job uploading the Windows zip,
setup and SHA256SUMS assets into the same version release as the
APKs, bot-authored.

Signing is self-signed like the APK (user ruling 2026-12-20), no
certificate authority. Before the first version run, the
WINDOWS_CERT_BASE64 and WINDOWS_CERT_PASSWORD Actions secrets must
exist in the repo, because no unsigned Windows asset ships and a
release run fails without them. Public fingerprint pin:
windows/scripts/pins.env. Until the paste, CI is unchanged and
Windows assets do not publish.
