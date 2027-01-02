# Release Runbook

This guide covers signing setup, verification, and publishing for AegisBox's two automated GitHub Actions release pipelines:

1. **App Release** (`.github/workflows/release.yml`) — builds, signs, audits, and publishes SemVer `vX.Y.Z` split APKs.
2. **Official Turnip Runtime Release** (`.github/workflows/turnip-runtime.yml`) — builds, verifies, attests, and publishes the dual-libc (`glibc` + `musl`) ARM64 Mesa Adreno Turnip KGSL runtime bundle to the rolling `turnip-runtime` tag.

---

## 1. One-Time Signing Keystore Setup

Generate a dedicated Android release signing keystore locally (keep this file **offline and backed up safely** — never commit it to Git):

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

---

## 2. App Release Pipeline (`.github/workflows/release.yml`)

### Pre-Release Checklist

1. Ensure `main` passes `.github/workflows/ci.yml` completely (Rust tests, Clippy gates, Android unit tests, Lint, 16 KB ELF verification, Red-Line & LOC gates).
2. Confirm full AVD red-team verification (`tests/redteam_avd.ps1`) and non-destructive physical device verification pass with `0 AVC` denials and `0` uninstall residue.
3. Update `CHANGELOG.md` for the target release version (licensed under GNU GPLv3 in `LICENSE`).
4. *(Optional)* Run `.github/workflows/release.yml` via **Actions → Release → Run workflow** with `dry_run = true` and `tag = vX.Y.Z` (for example `v1.4.0`) to validate the full build, signing, and audit pipeline before publishing.

### Publishing `vX.Y.Z`

Create and push an annotated SemVer tag (for example `v1.4.0`):

```bash
git tag -a v1.4.0 -m "AegisBox v1.4.0"
git push origin v1.4.0
```

GitHub Actions automatically:

1. Validates `vMAJOR.MINOR.PATCH[-prerelease]`, computes `versionName = X.Y.Z` and monotonic `versionCode = MAJOR*10000 + MINOR*100 + PATCH` (for example `v1.4.0` → `10400`).
2. Runs pre-release Rust unit tests (`cargo test -p aegis-proto -p aegis-init --locked`) and static Red-Line / LOC gates (`scripts/ci/check_gate.sh`).
3. Compiles all 16 KB-aligned native binaries (`arm64-v8a` & `x86_64`) from pinned sources (cached upstream `virglrenderer` and headless `Xlorie`, plus `scripts/ci/build_runtime.sh`).
4. Runs Android unit tests and Lint (`:app:testGithubDebugUnitTest :app:lintGithubDebug`).
5. Builds, R8-shrinks, and v2/v3-signs the `github` flavor split APKs (`io.github.beingnoability.aegisbox.github`):
   - `AegisBox-vX.Y.Z-github-arm64-v8a.apk`
   - `AegisBox-vX.Y.Z-github-x86_64.apk`
   - `AegisBox-vX.Y.Z-github-universal.apk`
6. Audits every APK:
   - `scripts/ci/verify_16kb_elf.sh` (16 KB ELF page-size alignment)
   - `aapt2 dump badging` (`applicationId` and `versionName`)
   - `scripts/ci/check_gate.sh --with-merged-manifests` (merged-manifest Red Lines and R8 JNI callback preservation)
   - `apksigner verify --verbose --print-certs` (v2/v3 signature verification)
7. Wipes the temporary signing keystore, generates `SHA256SUMS.txt`, publishes SLSA build provenance attestations (`actions/attest-build-provenance@v4`), and creates the GitHub Release.

### GitHub Release Notes Convention

After the workflow publishes the GitHub Release, edit the release notes so every public `vX.Y.Z` release follows this exact structure:

- **Plain-Language Bilingual Summary**: Open with a concise, one-sentence user-facing summary of what practical problem(s) the release solves in both English and Simplified Chinese (`**What's New**` and `**更新说明**`, zero internal or technical jargon).
- **High-Contrast Formatting Only**: Write the summaries as normal Markdown paragraphs — **never** wrap them in `>` Markdown blockquotes or visually muted/de-emphasized markup (such as `<small>` or `<sub>`).
- **Technical & Direct Download Links**: Follow with direct commit and compare links (`https://github.com/BeingNoAbility/AegisBox/compare/vPREV...vX.Y.Z`), plus direct clickable download links (`https://github.com/BeingNoAbility/AegisBox/releases/download/vX.Y.Z/<asset>`) for all three split APKs and `SHA256SUMS.txt`.

---

## 3. Official Turnip Runtime Release Pipeline (`.github/workflows/turnip-runtime.yml`)

AegisBox distributes its official Qualcomm Adreno Turnip KGSL Vulkan ICD (`libvulkan_freedreno.so`) on demand via a separate rolling GitHub Release tag (`turnip-runtime`) so the APK stays lean and GPU runtime updates ship independently of app versions.

### Triggering a Build or Release

Run the workflow manually under **Actions → Turnip Runtime (Adreno KGSL) → Run workflow**:

| Input | Description | Example |
| :--- | :--- | :--- |
| `mesa_version` | Upstream Mesa release version (`MAJOR.MINOR.PATCH`) | `26.3.3` |
| `release_revision` | AegisBox packaging revision suffix (`r<N>`) | `r1` |
| `publish_release` | `false` = dry run (build, verify, attest only); `true` = publish to `turnip-runtime` | `true` |

### What the Workflow Does

All three jobs run natively on `ubuntu-24.04-arm`:

1. **`build-glibc`**: Compiles and ELF-verifies `glibc/libvulkan_freedreno.so` (max `GLIBC_2.35`) inside `ubuntu:22.04` (`arm64`) via `scripts/ci/build_turnip_kgsl.sh --mode container-glibc`.
2. **`build-musl`**: Compiles and ELF-verifies `musl/libvulkan_freedreno.so` (Alpine 3.21+) inside `alpine:3.21` (`arm64`) via `scripts/ci/build_turnip_kgsl.sh --mode container-musl`.
3. **`package-and-publish`**: Combines both verified 16 KB ELF-aligned variants (statically linked C++ runtime; zero `libdrm`, `libstdc++`, or Android Bionic dependencies) via `scripts/ci/build_turnip_kgsl.sh --mode package` into:
   - `aegis-turnip-kgsl-<mesa_version>-<release_revision>-aarch64.zip`
   - `turnip-manifest.json`
   - `SHA256SUMS.txt`

   It then attaches SLSA build provenance attestations (`actions/attest-build-provenance@v4`) to the runtime zip and manifest, and (when `publish_release = true`) uploads all three files to the rolling `turnip-runtime` GitHub Release with bilingual high-contrast release notes and direct download links.

### Keeping `vX.Y.Z` App Releases Marked `Latest`

The `turnip-runtime` tag is an auxiliary rolling runtime feed, not an app release. After publishing a new `turnip-runtime` build, verify that the latest SemVer `vX.Y.Z` app release remains marked **Latest** on GitHub Releases so `/releases/latest` and AegisBox's in-app update checker always resolve the latest APK:

```bash
gh release edit v1.4.0 --latest
```
