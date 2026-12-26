# Testing

## Automated

CI runs Android lint, JVM unit tests and `assembleDebug` from a clean checkout,
then uploads the APK, QEMU-Henge corresponding-source archive and diagnostics.
A successful CI run is not claimed until the workflow reports one. An APK
build alone does not validate Henge acceleration or guest execution. In the
current environment, Gradle distribution download worked but resolving the
Android Gradle Plugin from Google Maven failed.

## Physical-device acceptance

The user reports an earlier QEMU-Henge process launch and clean exit on Galaxy
S25. Guest readiness and this version's behavior still need physical testing.
Install the workflow APK and use its controls directly (no ADB is needed):

1. Install on the stock, locked Galaxy S25, Android 15. Run All and verify no
   feasibility test prevents later tests from completing. Run individual
   tests, clear results, copy diagnostics and share diagnostics.
2. Save diagnostics with APK version and device build. Confirm the environment
   probe reports API 35, target SDK 35, device properties, ABI, kernel, UID,
   SELinux context where accessible, paths, `/proc` restrictions and relevant
   mount entries.
3. Provision the Alpine guest from the VM controls. Record each downloaded
   asset's verification result and provisioning error, if any.
4. Start the VM, enter credentials if the console requests login, and wait
   for the shell handshake. Execute `uname -a`, `cat /etc/os-release`,
   `free -m`, and `echo NOMAD_VM_ALIVE`. Check network access and test disk
   persistence across a controlled shutdown and restart. The attached blank
   disk is not automatically formatted or mounted.
5. Confirm cleanup after normal shutdown and forced termination; share APK
   version, device build and exported VM logs. The export contains guest
   serial output and emulator stderr and may contain private guest data.
   Logs are retained for the latest run and replaced at the next start. Do not claim success until
   the serial output shows that the guest itself booted and responded.

Graphical guest input/output, application windows, QCOW2 layers, and Windows
ARM64 are not implemented or validated. A process launch does not prove guest
execution.

Implementation gaps and evidence are described in the
[QEMU-Henge status](TECHNICAL-INVESTIGATION.md). Probe and VM output are device
evidence, not proof of untested graphical or layering capabilities.
