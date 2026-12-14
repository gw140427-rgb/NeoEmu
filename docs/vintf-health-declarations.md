# Health HAL declarations of a vendor firmware (Samsung One UI)

Status: implemented on the `fix/samsung-sehhealth-updater` branch, built by CI; not yet run on a device.

## Symptom

A Samsung One UI guest (SM-G960N, Android 10 / API 29, native arm64 engine) never finishes booting:

```text
I hwservicemanager: getTransport: Cannot find entry vendor.samsung.hardware.health@1.0::ISehHealth/sehhealth in either framework or device manifest.
I hwservicemanager: getTransport: Cannot find entry vendor.samsung.hardware.health@1.0::ISehHealth/backup in either framework or device manifest.
E Zygote: System zygote died with exception
java.lang.RuntimeException: Failed to start service com.android.server.BatteryService: onStart threw an exception
Caused by: java.util.NoSuchElementException: No IHealth service instance among [sehhealth, backup] is available. Perhaps no permission?
	at com.android.server.BatteryService$HealthServiceWrapper.init(BatteryService.java:4100)
```

The health service itself did start (`I sehhealth@1.0-service: Service Start!!!`, `health@2.0/default: Hal init done`) and was never reported as exited.

## Root cause

`TreeFixer.installNative64()` installs the engine's device manifest
(`assets/engines/n64-<api>-own/vendor#etc#vintf#manifest.xml`) at `/vendor/etc/vintf/manifest.xml` for a firmware that
has a vendor side of its own, and the firmware's own manifest is set aside in
`system/.aemu-parked/vendor#etc#vintf#manifest.xml`. The engine's manifest lists exactly the HALs the engine serves
(graphics, audio, keymaster, sensors, ...) plus its own `android.hardware.health@2.0::IHealth/default`.

A vendor's health HAL is not one of them. On Samsung firmware
`/vendor/bin/hw/android.hardware.health@2.0-service.samsung` registers
`vendor.samsung.hardware.health@1.0::ISehHealth/sehhealth` (and `android.hardware.health@2.0::IHealth/sehhealth`) — and
those declarations were only in the firmware manifest that was set aside, so the tree no longer declared them.

Android 10's libhidl (`getRawServiceInternal`) asks hwservicemanager for the descriptor's **transport** before it asks
for the service. `getTransport` answers from the device manifest; an undeclared descriptor gives `Transport::EMPTY`, the
client-side loop is skipped entirely (`vintfHwbinder || vintfLegacy` is false) and `getService()` returns null without a
hwservicemanager round trip — that is the `getTransport: Cannot find entry ...` line. One UI's
`BatteryService$HealthServiceWrapper` asks for the instances `[sehhealth, backup]`, gets null for both and throws from
`onStart`; system_server dies and zygote follows it (exit 137, boot loop).

Registration is *not* the problem: hwservicemanager's `add()` (android10-release) checks SELinux `canAdd` only, not the
manifest. The lookup is what the manifest gates.

## Fix

`VintfHealthDeclarations` (pure text, unit-tested) reads the `<hal>` blocks of the firmware's own manifest and returns
the health declarations the tree has lost:

* only health packages (`android.hardware.health`, `vendor.*.hardware.health`, `*.hardware.health.storage`);
* only interface instances nothing declares any more (`IHealth/default` is dropped when the engine already declares it);
* a package the tree declares at a different major version is skipped as a whole (two major versions of one package are a
  VINTF conflict and libvintf then reads none of the manifest).

`TreeFixer.restoreFirmwareHealthDeclarations()` runs on every start (`fixup()`), after the engine files are in place:

* only for the native engine, a Treble firmware with its own `/vendor/build.prop`, and only when a health service of the
  firmware's own is in the tree (the engine's goldfish stand-in does not count);
* source: the firmware's manifest kept in `system/.aemu-parked` or `system/.aemu-vintf-orig` (never modified);
* API 29+: written to `/vendor/etc/vintf/manifest/aemu-firmware-health.xml`, which libvintf reads on top of the engine's
  manifest; API 28 and older: appended to the monolithic manifest, because the fragment directory is an Android 10 feature;
* idempotent — it is rewritten only when it changes, and removed when nothing is missing or the service is gone.

On the failing image the fragment becomes:

```xml
<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.health</name>
        <transport>hwbinder</transport>
        <version>2.0</version>
        <interface>
            <name>IHealth</name>
            <instance>sehhealth</instance>
        </interface>
    </hal>
    <hal format="hidl">
        <name>vendor.samsung.hardware.health</name>
        <transport>hwbinder</transport>
        <version>1.0</version>
        <interface>
            <name>ISehHealth</name>
            <instance>sehhealth</instance>
            <instance>backup</instance>
        </interface>
    </hal>
</manifest>
```

The boot log then carries:
`vintf: the firmware's own health HAL declarations are back in aemu-firmware-health.xml (the engine's device manifest replaced the firmware's, and BatteryService asks the vendor health service for them)`.

## What this does not do

* It does not declare a HAL that nothing serves: a declaration whose service is not in the tree makes every client wait
  in `getService()` instead of getting null, which is the worse failure (see `dropHalsWithoutService`).
* It does not claim a hardware battery: `aemu-battery`/healthd still publish the host's state through
  `/sys/class/power_supply`, and the vendor HAL reads those nodes.
* Samsung TrustZone / TEE is still not emulated (see `samsung-tee-compatibility.md`); nothing here touches Keymaster.

## Verification

* Unit tests: `VintfHealthDeclarationsTest` (instance-level merge, another major version, non-health packages,
  passthrough transport, monolithic form).
* On device: boot the SM-G960N image and look for the `vintf:` line above, then for
  `BatteryService` no longer throwing `NoSuchElementException`; `dumpsys battery` in the guest should show the host
  battery state.
