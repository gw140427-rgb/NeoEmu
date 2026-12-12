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


## Source inspection (NeoEmu main, 2026-12-12)

The source tree confirms that this is not simply a missing generic old-Android compatibility layer:

- `Engine.kt` selects the universal KK engine for older API levels and the Native ARM64 path for 64-bit guests. The API-specific native layers are installed by `TreeFixer.installNative64()`.
- The API 31 engine assets include a 64-bit Keymaster 3.0 service and implementation. The API 31 `arm32/` sublayer also contains AOSP software-Keymaster libraries, while the separate `n64-31-own` layer contains a 64-bit software-Keymaster library family.
- `useSoftwareKeymasterOnPure32()` explicitly returns for non-pure-32 trees. It therefore does not establish that the 64-bit Samsung One UI path is already covered by the 32-bit fallback.
- `disableTeeKeyMint()` handles the AIDL KeyMint / secure-clock / shared-secret service family. It is not proof that the older HIDL `android.hardware.keymaster@3.0` Samsung TEE service or its Trustonic/Samsung transport is handled.
- The native `aemu-keymaster-answerer` implementation is documented for a specific Cuttlefish/kiwi remote-keymaster protocol over `/dev/hvc1`; it is not a generic Samsung TEE emulator and must not be wired to Samsung services without protocol evidence.

This narrows the next code investigation to the API 31 64-bit layer selection and the exact Samsung Keymaster service/manifest path. The presence of a software-Keymaster asset in `n64-31-own` is not, by itself, proof that it is ABI-compatible with the imported Samsung vendor tree or safe to activate. Do not enable it until the service's ABI, dependencies, VINTF declaration, and reported security level are verified.

## Version-compatibility conclusion

Older Android versions do need generation-matched engine layers, but the reported Samsung error is specifically a secure-world session failure. The correct test is to compare the imported guest's Android API, bitness, Keymaster interface version, and service protocol against the selected engine layer. Do not assume that adding more old Android libraries will resolve a rejected or unavailable TrustZone session.

## Diagnostic-only implementation (2026-12-12)

The investigation branch now calls `diagnoseSamsungTeeKeymaster64()` for 64-bit ARM Treble guests before the existing Keymaster/TEE compatibility passes. It records matching live and parked vendor binaries/libraries, init.rc references, VINTF references, and matching `/dev` entries.

This is deliberately read-only: it does not move or replace firmware files, disable Keymaster/Gatekeeper, fabricate a TEE response, or enable a software fallback. The log explicitly states that hardware-backed security is not emulated. The purpose is to capture the exact Samsung service names and declarations from the failing image before designing a protocol- and ABI-correct compatibility path.

Validation limitation: this change has been committed to the investigation branch, but it has not yet been built or run against the reported One UI image. It is a diagnostic improvement, not a One UI boot fix.
