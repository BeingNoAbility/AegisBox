# Security Policy

## Core Security Guarantees

AegisBox is engineered around three non-negotiable security boundaries:

1. **Zero Kernel / System Invasion** — Makes no modifications to `/system`, `/vendor`, `/boot`, `/data/adb/modules`, boot scripts, or `sepolicy.rule`. Global Android SELinux remains `Enforcing` at all times with zero AVC denials.
2. **Zero Personal Data Access** — Declares no storage or media permissions (`MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*`, `READ_EXTERNAL_STORAGE`), performs no default `/sdcard` bind mounts, and applies no global Android `settings`, `device_config`, `iptables`, or `/etc/hosts` mutations. Optional USB passthrough is confined to a strict 3-layer host-subsystem, driver, and multi-config descriptor allowlist.
3. **100% Traceless Uninstall** — Stores every persistent file (including Linux rootfs images, OCI volumes, and on-demand Turnip GPU runtimes) strictly inside `/data/user/0/<pkg>/files/vault/`, and confines all container mounts exclusively to private RAM mount namespaces with `LO_FLAGS_AUTOCLEAR`.

## Supported Versions

| Version | Supported |
| :--- | :--- |
| `1.4.x` | Yes |
| `< 1.4` | No (upgrade to the latest release) |

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, report vulnerabilities privately via **[GitHub Security Advisories](https://github.com/BeingNoAbility/AegisBox/security/advisories/new)** with:

- Device model, Android version, kernel version (`uname -r`), page size (`getconf PAGESIZE`), and root manager version.
- Steps to reproduce (and a minimal PoC if applicable).
- Observed SELinux AVC denials (`dmesg | grep 'avc: denied'`) or isolation boundary impact.

We acknowledge receipt promptly and coordinate a fix and disclosure timeline before publishing details.
