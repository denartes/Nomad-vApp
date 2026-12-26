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
   reports guest disk capacity and available device storage. Repeat provisioning
   and confirm disk contents are unchanged; a nonempty or unexpected-size disk
   must be preserved.
4. Start the netboot VM and inspect the full serial log. Confirm that Alpine
   retrieves and mounts the module loop from its HTTPS URL and that `apk update`
   installs Alpine base userspace. Confirm each readiness check reports PASS,
   including PID 1 resolving to `/bin/busybox` when `/sbin/init` is a BusyBox
   symlink; confirm the console does not show raw ANSI escape sequences. If
   any check fails, capture the individual failure and confirm retries stop
   after three attempts. If `/sbin/init not found`, an emergency
   shell, or a failed userspace health probe appears, verify the app does not
   report ready and the persistent-install action remains disabled. Record the
   original APKINDEX error before retrying.
5. Use the Network/package check button. Record the independent DHCP address,
   default-route, DNS lookup, DNS-independent TCP to `1.1.1.1:443`, repository
   host TCP/443, HTTPS APKINDEX, and `apk update` results, plus resolver
   configuration and package list. Repeat on Wi-Fi and mobile data. Confirm the
   guest sees SLIRP's `10.0.2.3` DNS while exported diagnostics identify
   Android's upstream resolver.
6. After normal-userspace readiness only, choose **Recover / install**. Nomad
   transfers the recovery script in acknowledged serial lines of at most 1024 bytes,
   verifies the assembled byte count and SHA-256, then loads ext4 and checks
   existing partitions read-only with `noload`. Confirm no BusyBox `>` continuation
   prompt appears and a missing chunk or checksum mismatch fails promptly.
   If it finds an Alpine root, confirm it exports the installed kernel and
   initramfs without running setup-disk or changing guest files. On a fresh,
   blank disk only, confirm the destructive sys install. Any existing
   partitions that cannot be identified as Alpine must be preserved. Observe
   live setup output; verify errors are recorded in `guest-install.log`. After
   completion, confirm asset byte counts and SHA-256 checks pass and metadata
   is written before the restart. On restart, verify UI says **persistent
   Alpine guest** and the health results confirm the expected UUID argument and
   an ext4 `/` mount from `/dev/vda`; a failed persistent boot must not
   automatically restart as netboot. Run `uname -a`, `cat /etc/os-release`,
   `mount`, `df -h /`, and `echo NOMAD_VM_ALIVE`.
   Verify stdout, stderr and exit status for successful and failing commands.
   Check that console input, other commands and installation are disabled while
   a command runs and restored afterwards. Stop the VM during a running command
   and confirm cancellation is reported without waiting for its timeout.
7. Run `apk update`, `apk add --no-cache curl`, and `curl --version`; confirm
   `apk info -v` lists the installed package. Shut down using the VM control,
   restart the app and VM, and execute `curl --version` again without reinstalling.
   Create a file under `/root`, restart, and verify its contents. Repeat the
   file and package checks after force-closing and relaunching the Android app.
   Confirm the default temporary netboot mode is explicitly labeled when
   installed boot metadata is absent or corrupt; use recovery to export the
   existing disk's boot assets instead of reinstalling.
   Repeat the
   DHCP/DNS/HTTPS diagnostic on Wi-Fi and mobile data and after a network
   change. Confirm Android network/DNS changes appear in diagnostics; restart
   the guest after a DNS resolver change, then retest outbound HTTPS.
8. Confirm cleanup after normal shutdown and forced termination. If CPU
   soft-lockup or RCU timer-stall warnings recur, export logs with the install
   progress, `dmesg` watchdog/RCU lines, `/proc/interrupts`, and
   `/sys/devices/system/clocksource/clocksource0/current_clocksource`. Do not
   treat a longer timeout or disabled watchdog as a fix. Share APK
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
