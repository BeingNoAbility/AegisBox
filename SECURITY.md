# Security Policy

## Core Security Guarantees

AegisBox is engineered around three non-negotiable security boundaries:

1. **Zero Kernel / System Invasion** — No modifications to `/system`, `/vendor`, `/boot`, `/data/adb/modules`, boot scripts, or `sepolicy.rule`. Global Android SELinux remains `Enforcing` at all times.
2. **Zero Personal Data Access** — No storage or media permissions (`MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*`, `READ_EXTERNAL_STORAGE`), no default `/sdcard` bind mounts, and no global Android `settings`/`iptables`/`/etc/hosts` mutations.
3. **100% Traceless Uninstall** — Every persistent file resides inside `/data/user/0/<pkg>/files/vault/`, and all mounts live exclusively in private RAM mount namespaces with `LO_FLAGS_AUTOCLEAR`.

## Supported Versions

| Version | Supported |
| :--- | :--- |
| `1.0.x` | Yes |

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, report vulnerabilities privately via **[GitHub Security Advisories](https://github.com/BeingNoAbility/AegisBox/security/advisories/new)** with:

- Device model, Android version, kernel version (`uname -r`), page size (`getconf PAGESIZE`), and root manager version.
- Steps to reproduce (and minimal PoC if applicable).
- Observed SELinux AVC denials (`dmesg | grep 'avc: denied'`) or isolation boundary impact.

We will acknowledge receipt promptly and coordinate a fix and disclosure timeline before publishing details.
