# Testing

## Automated

CI is configured to run Android lint, ELF parser unit tests and `assembleDebug`
from a clean checkout, then upload the APK and build diagnostics. A successful
CI run is not claimed until the workflow reports one. An APK build alone does
not validate Linux execution. Kotlin sources were compiled against the
installed API 35 SDK, the NDK native sources built with CMake, and Linux ELF
assets were cross-built twice with identical hashes in the investigation
environment. Google Maven resolution blocked the complete Gradle/APK build
there.

## Physical-device acceptance

All device-specific results remain **not tested**. The developer should install
the workflow APK and use its controls directly (no ADB or terminal is needed):

1. Install on stock, locked Galaxy S25 SM-S931B, Android 15, One UI 7. Run All
   and verify no test prevents later tests from completing. Run individual
   tests, clear results, copy diagnostics and share diagnostics.
2. Save diagnostics with APK version and device build. Confirm the environment
   probe reports API 35, target SDK 35, device properties, ABI, kernel, UID,
   SELinux context where accessible, paths, `/proc` restrictions and relevant
   mount entries.
3. Inspect each test's state, errno, stdout/stderr, exit status and duration.
   Distinguish `execve` denial from missing interpreter, linker error, missing
   library, and a process that ran but returned nonzero. A pass for the Android
   ELF does not prove Linux ELF execution works. Run the QEMU-Henge diagnostic:
   no packaged candidate is unsupported; a candidate's version output does not
   prove Henge support or VM execution.
4. Share the results with the maintainer. No device-specific restriction or
   working mechanism is confirmed by repository code or CI. VM boot, guest
   commands, persistent disks, layering, guest communication, GUI, input,
   shutdown/restart and target acceptance remain unimplemented and require
   separate validation.

Execution feasibility gates and failure evidence are described in the
[investigation](TECHNICAL-INVESTIGATION.md). Probe results are device evidence,
not proof of overall runtime or graphical-application acceptance.
