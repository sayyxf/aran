# Security policy

## Reporting a vulnerability

Please report security issues **privately** rather than opening a public issue
with exploit details or working secrets.

- Preferred: GitHub **Security → Report a vulnerability** (private
  vulnerability reporting) on this repository, if enabled.
- Otherwise: open a minimal public issue asking for a private channel, without
  technical details, keys, or proof-of-concept payloads.

Please include the affected version/runtime (Python or Android build), the
impact and, if possible, a minimal reproduction. Do not test against systems or
accounts you do not own.

## Supported versions

| Version | Supported |
|---|---|
| `0.1.x` (Python + Android APK) | Yes — current release |
| Older pre-releases | No |

## Scope and known gaps

Aran is a local-first assistant: the Python server binds loopback by default,
and the Android APK runs an in-app loopback server only while the activity is
alive. Reports about the following documented limitations are still welcome,
but they are known and not treated as surprises:

- User-typed chat messages are not redacted on the way to the model provider.
- The Android loopback API has no auth token (any local app could reach it);
  the Python API supports `ARAN_API_KEY`, but the bundled HUD does not attach
  it.
- API keys and settings are stored in plain files / app-private SharedPreferences
  (no hardware-backed keystore).
- Prompt injection is mitigated (untrusted-data wrapper, tool gating, approval
  gate) but not eliminated.
- Android reminders are foreground-only; there is no background service.
- No telemetry, analytics or automatic update checks exist in Aran.

When in doubt, report it privately. Full threat model and controls:
[`docs/SECURITY.md`](docs/SECURITY.md).
