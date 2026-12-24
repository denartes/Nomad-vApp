# Architecture

## Current implementation

The Android activity runs independent, bounded feasibility probes off the UI
thread and displays each as not tested, running, passed, failed or unsupported.
It provides Run All, per-probe execution, diagnostics copy/share and clear.
Probes inspect device/process/filesystem metadata; call a packaged JNI library;
execute an APK-managed Android PIE; copy that executable into private
directories and attempt `execve`; exercise anonymous, transitioned, file-backed
and memfd executable mappings; and test tracing a child. Two small ARM64 Linux
ELFs (a freestanding static syscall test and dynamically linked glibc test) are
built with pinned CI toolchain packages, packaged with SHA-256 checksums and
attempted. Android `linker64` and the Linux ELF interpreter are separate tests.
PRoot, another ELF loader and QEMU are reported unsupported because none is
included.

These are experiments, not a runtime abstraction or proof of Galaxy S25
compatibility. Results require running the APK on the target. Child execution
is bounded and its stdout, stderr and exit status are captured. The ptrace
probe uses a forked child and bounded waits. Native calls run in a private
same-UID Android service process, so a native probe crash does not take down
the diagnostic activity. There is no downloaded runtime,
display server, application manager or layer implementation. No network,
storage or root permissions were added. RWX mappings are not requested.
Disabling backup avoids inadvertently backing up future private runtime data.

## Intended boundaries

These are responsibilities, not implemented interfaces:

1. **Presentation:** an Android activity hosts application pixels and forwards
   input; diagnostic UI stays separate from the eventual user experience.
2. **Application management:** metadata, configuration, install/remove and
   lifecycle; it calls a runtime contract rather than a concrete backend.
3. **Runtime:** provision, execute, observe and stop processes. A native ARM64
   Linux backend is the first candidate; Windows and CPU translation are out of
   scope. A contract should be introduced when a real backend proves its needs.
4. **OS layer:** a reusable ARM64 Linux root filesystem. Debian is a candidate,
   not an adopted distribution.
5. **Platform layer:** shared display, input and application libraries, with
   future audio, networking and filesystem integration.
6. **Application layer:** app binaries and metadata, with independent persistent
   data. A real layer engine and launcher integration are future work.

The intended backend runs in the Android application sandbox and uses the host
kernel; PRoot is not a VM or an isolation boundary. Probe output is evidence for
whether specific mechanisms work on the tested device only. It does not prove
PRoot compatibility, arbitrary Linux compatibility, a secure sandbox or
production viability. See the [investigation](TECHNICAL-INVESTIGATION.md) and
its explicit distinction between documented restrictions, hypotheses and
physical-device results.
