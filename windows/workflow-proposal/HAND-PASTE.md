# Hand paste needed: .github/workflows/build.yml

Workflow files cannot be pushed through the connector. When the
user decides, replace the whole `.github/workflows/build.yml` in
the WayOut repo with `build.yml` beside this file, entire file,
never a patch snippet. It is the live workflow plus: a
build-windows job (path-filtered on ordinary pushes, always on a
release run), and the publish job uploading the Windows zip,
setup and SHA256SUMS assets into the same version release as the
APKs, bot-authored.

Warning, plain: after the paste, a version run fails until the
WINDOWS_CERT_BASE64 and WINDOWS_CERT_PASSWORD secrets exist,
because no unsigned Windows asset ships. Paste timing follows the
signing certificate decision (OV, EV or Azure Trusted Signing,
with real prices), which is the user's call before first public
Windows release. Until the paste, CI is unchanged and Windows
assets do not publish.
