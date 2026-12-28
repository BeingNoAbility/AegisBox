# Release Runbook (`v1.0.0`+)

This guide covers preparing, signing, verifying, and publishing an official AegisBox release via `.github/workflows/release.yml`.

## 1. One-Time Signing Keystore Setup

Generate a dedicated Android release signing keystore locally (keep this file **offline and backed up safely** — never commit it to Git!):

```bash
keytool -genkeypair -v \
  -keystore aegisbox-release.jks \
  -storetype PKCS12 \
  -keyalg RSA \
  -keysize 4096 \
  -validity 10000 \
  -alias aegisbox
```

Encode the keystore as single-line Base64:

- **Linux / macOS**: `base64 -w 0 aegisbox-release.jks`
- **Windows PowerShell**: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("aegisbox-release.jks"))`

Add these four **Repository Secrets** under **GitHub → Settings → Secrets and variables → Actions**:

| Secret Name | Value |
| :--- | :--- |
| `ANDROID_KEYSTORE_BASE64` | Single-line Base64 contents of `aegisbox-release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias (e.g. `aegisbox`) |
| `ANDROID_KEY_PASSWORD` | Key password |

## 2. Pre-Release Checklist

1. Ensure `main` passes `.github/workflows/ci.yml` completely (Rust tests, Android unit tests, Lint, 16 KB ELF verification, Red-Line & LOC gates).
2. Confirm full AVD red-team verification (`tests/redteam_avd.ps1`) and non-destructive physical device verification have passed with `0 AVC` and `0` uninstall residue.
3. Confirm `CHANGELOG.md` reflects the target release version (licensed under GNU GPLv3 in `LICENSE`).
4. (Optional) Run `.github/workflows/release.yml` via **Actions → Release → Run workflow** with `dry_run = true` and `tag = v1.0.0` to validate the full build and packaging pipeline before publishing.

## 3. Publishing `v1.0.0`

Create and push an annotated SemVer tag:

```bash
git tag -a v1.0.0 -m "AegisBox v1.0.0"
git push origin v1.0.0
```

GitHub Actions automatically:
1. Computes `versionName = 1.0.0` and monotonic `versionCode = 10000` (`MAJOR*10000 + MINOR*100 + PATCH`).
2. Runs the full test, Lint, and Red-Line/LOC gates.
3. Compiles all 16 KB-aligned native binaries (`arm64-v8a` & `x86_64`) from pinned sources.
4. Builds, R8-shrinks, and v2/v3-signs the `github` flavor split APKs (`io.github.beingnoability.aegisbox.github`):
   - `AegisBox-v1.0.0-github-arm64-v8a.apk`
   - `AegisBox-v1.0.0-github-x86_64.apk`
   - `AegisBox-v1.0.0-github-universal.apk`
5. Verifies `16 KB ELF` alignment, `aapt2 dump badging`, merged manifest Red Lines, and `apksigner verify --verbose`.
6. Generates `SHA256SUMS.txt`, SLSA build provenance attestations, and publishes the GitHub Release.
