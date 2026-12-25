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
the diagnostic activity. The QEMU-Henge diagnostic checks for packaged
system-emulator candidates and, if executable, runs a bounded version command;
a self-reported build marker does not establish that the Henge accelerator is
usable or boot a guest. There is no VM
runtime, guest image, display server, application manager or layer
implementation. No network, storage or root permissions were added. RWX
mappings are not requested. Disabling backup avoids inadvertently backing up
future private runtime data.

## Intended boundaries

These are responsibilities, not implemented interfaces:

These are the intended boundaries for evaluating a common QEMU-Henge VM
backend; none is implemented:

1. **Execution:** provision, configure, observe and stop ARM64 guests through a
   shared QEMU-Henge backend. It must support persistent virtual disks, guest
   communication, and display/input integration without requiring KVM.
2. **OS images:** independently versioned, shared Linux ARM64 and Windows 11
   ARM64 base images with separate lifecycle and update/rollback policies.
3. **Platform images:** reusable guest agents, runtime libraries/frameworks,
   graphics/input integration and OS-specific configuration.
4. **Application images:** independently installable application metadata,
   dependencies, installation changes and launch configuration.
5. **Writable data:** persistent user files, application preferences and state
   kept separate from immutable base images.
6. **Presentation:** Android activities present individual guest application
   windows and forward input; window discovery/lifecycle, clipboard, launcher
   shortcuts and DeX compatibility require a separate design.

QCOW2 backing files and writable overlays are candidates, not a composable
layer engine. Dependency conflicts, image consistency, shared-backing
concurrency, disk growth, rollback, and independent application instances
require implementation and validation. Windows installation media must be
obtained by the user from legitimate sources; Nomad must not redistribute
Microsoft media or bypass activation.

QEMU-Henge source revision, build reproducibility, Android executable
compatibility and distribution licensing are gates to implementation, not
proven capabilities. See the [investigation](TECHNICAL-INVESTIGATION.md) for
the pinned upstream references, build gap and unresolved GPL-2.0 versus
Apache-2.0 distribution question. No Galaxy S25 execution claim is made.
