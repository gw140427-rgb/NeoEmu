# Samsung One UI / TEE compatibility investigation

Status: investigation and regression-test plan. This document does not claim that Samsung
TrustZone is emulated or that a One UI boot fix is implemented.

## Reproduction reported by a tester

- Host: Samsung Galaxy A16 LTE, MediaTek MT6789, Mali-G57 MC2
- Engine: Native ARM64
- App baseline: AEmulator Plus 0.0.0.3.20 (NeoEmu fork)
- AOSP guest: boots on the same host
- Samsung One UI guests: reported to fail across tested One UI versions
- Example guest: SM-A217N, Android 12 / API 31, One UI 4.1

Observed log signatures include:

```text
error: TZ is not opened
Property vendor.tzts_daemon is different from Ready
Fail to open session
nwd_tz_open failed
can't open connection to trustlet; error: -49
skeymaster is not registered yet
no keymaster HAL is running
no keymaster HAL registered
```

A separate boot trace also reported SurfaceFlinger exit 139 and zygote exit 137.
Those are downstream or parallel symptoms; the available logs do not prove that they share
one root cause.

## Working diagnosis

The Samsung vendor Keymaster implementation is attempting to open a TrustZone / secure-world
session through Samsung-specific services (including the TEE daemon and trustlet). A normal
Android userspace emulator does not automatically provide the matching secure-world firmware,
TEE device interface, trustlet loader, or hardware-backed key storage.

The existing `KeymasterLibs` code addresses a different class of problem: missing or
inconsistent software-Keymaster shared-library dependencies for a 32-bit Keymaster 3.0
implementation. Copying those libraries cannot create a working Samsung TrustZone session,
and it must not be treated as a fix for `nwd_tz_open failed`.

## Safety and compatibility requirements

- Do not fake a successful TEE session or report hardware-backed keys when no secure world exists.
- Do not globally disable Keymaster, Gatekeeper, or keystore services to make the boot appear
  successful; Android framework services may depend on them.
- Do not replace a vendor Keymaster implementation with arbitrary libraries from another Android
  release. Keymaster ABI and C++ object layouts must match.
- Preserve the original firmware files and record any overlay/patch in the boot log.
- Keep AOSP behavior unchanged.
- If a non-hardware-backed software implementation is considered, it must be an explicit,
  opt-in compatibility mode, use a matched software-Keymaster library set, clearly report the
  reduced security level, and pass API-level-specific keystore tests. It must never claim TEE
  or StrongBox support.

## Required investigation before runtime changes

1. Capture the full init/service log around `vendor.tzts_daemon`, `skeymaster4dev`,
   `android.hardware.keymaster`, `keystore2`, and `system_server`.
2. Identify the exact service binary, init rc declaration, VINTF manifest entry, and all
   `DT_NEEDED` dependencies for each affected One UI image.
3. Determine whether the emulator supplies the required TEE device nodes and vendor service
   protocol. If not, classify the vendor TEE Keymaster as unsupported rather than retrying it
   indefinitely.
4. Check whether the firmware contains a complete, same-build software-Keymaster implementation
   and whether its HAL can be selected without modifying unrelated vendor services.
5. Only then implement a guarded compatibility path, with an explicit security warning and
   fallback behavior that does not misrepresent hardware-backed security.

## Regression matrix

| Host / guest | Expected result |
|---|---|
| Same host + existing AOSP image | Must continue to boot |
| Same host + Samsung One UI 4.1 image | Reproduce and classify TEE failure |
| Other One UI releases | Test individually; do not infer compatibility from one release |
| Non-Samsung vendor images | No behavior change |
| Software-Keymaster compatibility mode, if implemented | Keystore functional tests pass; hardware-backed claims absent |

## Acceptance criteria for a real fix

- AOSP regression tests pass.
- The affected Samsung image either boots with a verified software-Keymaster path or fails
  early with a precise unsupported-TEE diagnostic (not a boot loop).
- Logs distinguish missing libraries, ABI/symbol mismatch, unavailable TEE transport, and
  trustlet/session rejection.
- No security level is overstated.
- Tests cover more than one Samsung firmware build before advertising general One UI support.
