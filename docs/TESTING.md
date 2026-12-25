# Testing

## Automated

CI runs Android lint, JVM unit tests and `assembleDebug` from a clean checkout,
then uploads the APK, QEMU-Henge corresponding-source archive and diagnostics.
A successful CI run is not claimed until the workflow reports one. An APK
build alone does not validate Henge acceleration or guest execution. In the
current environment, Gradle distribution download worked but resolving the
Android Gradle Plugin from Google Maven failed; the QEMU-Henge native build
also remains unverified.

## Physical-device acceptance

All device-specific results remain **not tested**. The developer should install
the workflow APK and use its controls directly (no ADB or terminal is needed):

1. Install on the stock, locked Galaxy S25, Android 15. Run All and verify no
   feasibility test prevents later tests from completing. Run individual
   tests, clear results, copy diagnostics and share diagnostics.
2. Save diagnostics with APK version and device build. Confirm the environment
   probe reports API 35, target SDK 35, device properties, ABI, kernel, UID,
   SELinux context where accessible, paths, `/proc` restrictions and relevant
   mount entries.
3. Provision the Alpine guest from the VM controls. Record each downloaded
   asset's verification result and provisioning error, if any.
4. Start the VM and capture serial logs proving Henge initialization, Linux
   kernel boot, guest userspace and shell input/output. Check network access,
   guest identity, CPU/memory configuration, and persistent disk writes across
   a controlled shutdown and restart.
5. Confirm cleanup after normal shutdown and forced termination; share APK
   version, device build and copied diagnostics. Do not claim success until
   the serial output shows that the guest itself booted and responded.

Graphical guest input/output, application windows, QCOW2 layers, and Windows
ARM64 are not implemented or validated. Physical execution on Galaxy S25 is
not claimed by repository code or CI.

Implementation gaps and evidence are described in the
[QEMU-Henge status](TECHNICAL-INVESTIGATION.md). Probe and VM output are device
evidence, not proof of untested graphical or layering capabilities.
