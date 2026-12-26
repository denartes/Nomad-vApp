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
   asset's verification result and provisioning error, if any. Confirm the UI
   reports the logical guest disk capacity and remaining device storage. Repeat
   provisioning and confirm the existing disk is unchanged; an unexpected-size
   disk must be preserved with an error, not replaced.
4. Start the VM, enter credentials if the console requests login, and wait
   for the shell handshake. Execute `uname -a`, `cat /etc/os-release`,
   `free -m`, and `echo NOMAD_VM_ALIVE`. Confirm the serial log shows that
   `/dev/vdb` was mounted as the modloop; the `modloop=/dev/vdb` boot argument
   is a build change, not evidence that the earlier mount failure is resolved.
   Check DHCP, DNS, outbound TCP and HTTPS. User-mode networking has no host
   port forwarding by default. Confirm connectivity after changing Wi-Fi or
   mobile data, including after restarting the guest if needed.
5. The writable `/dev/vda` disk is currently blank from Alpine's perspective:
   it is not formatted, mounted, or configured as a persistent root. Therefore
   guest files and packages do not yet survive restart. Do not report storage,
   `apk` installation/removal, or package persistence as accepted until a
   persistent guest filesystem and package workflow have been implemented and
   verified.
6. Confirm cleanup after normal shutdown and forced termination; share APK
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
