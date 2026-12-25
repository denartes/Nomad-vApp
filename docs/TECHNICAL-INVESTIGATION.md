# Technical investigation

## Evidence status

The Android app now includes the executable probes listed below. Implementing
a probe does not mean its capability passed. **No Galaxy S25/Android 15 result
has been supplied or confirmed**, and this document does not claim that any
mechanism works on that device. Copy/share the installed APK diagnostics to
record device-specific evidence.

- **Documented/upstream evidence:** Android-target executable restrictions and
  Termux/PRoot behavior summarized below, with upstream references.
- **Hypotheses to measure:** the impact of target SDK 35, Samsung SELinux and
  filesystem mount policies, child tracing, executable mappings and the
  Android linker on these exact probes.
- **Implemented:** environment inspection, JNI call, packaged Android PIE,
  writable-directory execution, executable mappings, child ptrace,
  freestanding static Linux ELF, glibc dynamic Linux ELF and loader experiments.
- **Physical validation:** every outcome above, including errno, still requires
  a developer-run test on the target. No result has been supplied.

The official Android developer documentation was unavailable from the initial
investigation environment; the Android 10 restriction below is corroborated by
the upstream Termux issue rather than independently confirmed against that page.

## Implemented diagnostics

Each test has an independent UI control and Run All continues after failures.
Outputs include identifiers, mechanism, paths, syscall results, errno, captured
stdout/stderr and child exit/signal/timeout where applicable. Test duration
and five-second child execution limits are reported. The UI supports copy,
Android share and clear. Results are ephemeral and export as text.

The environment test reads Android build/API and target SDK, manufacturer/model,
supported ABIs, kernel release, UID, SELinux context when accessible, app
directories, selected `/proc/self/status` fields, and most-specific
`/proc/self/mountinfo` rows for app directories.

JNI is an in-process deterministic native call. APK-executable and writable
directory probes run a small Android PIE in a forked child. Files/cache/code
cache copies receive owner rwx permissions before `execve`; there is no attempt
to move files to alternate executable locations. The exact `chmod(0700)` result
and errno are recorded before execution. Native calls run in a private
same-UID Android service process; child execution is additionally isolated and
bounded. The runner reports `execve`
errno through a close-on-exec error pipe and drains bounded stdout/stderr
concurrently, killing/reaping timed-out child process groups.

The memory test separately reports anonymous RX `mmap`, RW-to-RX `mprotect`,
file-backed RX mapping, and memfd-backed RX mapping, with controlled ARM64 code
returning 42. No simultaneous writable+executable mapping is requested. The
ptrace test forks only its own child, performs `PTRACE_TRACEME`, waits for stop,
reads and modifies ARM64 registers, uses `PTRACE_SYSCALL` to observe `getpid`,
then resumes/reaps the child with bounded waits. These tests are experiments,
not isolation.

Linux controls are built in CI from repository-owned source with pinned
toolchain package versions. The static executable is freestanding ARM64 Linux
syscall code without Bionic or glibc. The dynamic control is ARM64 glibc and
requests `/lib/ld-linux-aarch64.so.1`. Checksums are packaged and verified
before execution. The app separately tries the PT_INTERP path if present and
an explicit `/system/bin/linker64` experiment. It does not bundle a glibc
loader, PRoot, QEMU or another ELF loader; those controls report unsupported
rather than claiming execution.

## Execution and packaging: blocking decision

- **Candidate:** ARM64 Linux userspace on the Android kernel, with a
  Termux-compatible PRoot build for path translation. Native ARM64 guests do not
  inherently need CPU translation. PRoot intercepts syscalls using `ptrace`;
  it does not provide a kernel, real root, or security isolation.
  [PRoot manual](https://github.com/termux/proot/blob/master/doc/proot/manual.txt),
  [PRoot-Distro architecture and limitations](https://github.com/termux/proot-distro/blob/master/README.md).
- **Evidence and blocker:** [Termux issue #1072](https://github.com/termux/termux-app/issues/1072)
  documents the Android 10+ restriction on `execve` of executables in writable
  app data for apps targeting API 29 or later. Its discussion describes an
  APK/system-managed native-library packaging approach, not evidence that
  arbitrary downloaded Debian executables work. The
  [Termux configuration](https://github.com/termux/termux-app/blob/master/gradle.properties)
  targets API 28. Its success cannot establish API 35 compatibility. SELinux,
  linker namespaces, executable mappings and the glibc ELF interpreter and
  shared libraries must also be verified for the exact packaging approach.
  PRoot path rewriting alone does not demonstrate that these restrictions are
  satisfied. Android's sandbox and SELinux remain enabled.
- **Alternatives:** investigate bundling signed, preselected native binaries in
  APK-managed native-library locations and a compatible loader, including their
  libraries and process creation. This may limit dynamic installation and is
  not yet shown to execute unmodified Debian binaries. A different, legitimate
  userspace runtime may be evaluated with the same constraints. API 28 targeting,
  root, ADB, undocumented writable executable paths and an external app are not
  acceptable substitutes.
- **Device gate:** on stock S25/API 35 with target SDK 35, test `ptrace` of a
  child, executable mappings and a packaged native executable, then separately
  demonstrate an unmodified dynamically linked ARM64 Linux executable and
  child process. Record exact APK, device/build, paths, errors, SELinux denials
  if available without elevated access, output and exit status. Failure is a
  blocker, not evidence of compatibility. PRoot's tracing overhead and Android
  process management, including [phantom-process restrictions](https://github.com/termux/termux-app#termux-app),
  require measurement. No PRoot binary is included here.

## Root filesystem and application data

- **Candidate:** Debian ARM64 for its established packages, provided execution
  and dependency licensing prove compatible. Alpine/musl is an alternative, but
  does not remove Android execution restrictions. No distribution or asset is
  selected or downloaded yet.
- **Provisioning design to validate:** store versioned OS data in private
  storage, with separate per-application data. Pin a trusted manifest/digest in
  the APK or verify a signed manifest against a pinned key; a digest downloaded
  from the same untrusted source alone is not authentication. Verify before
  extraction, enforce size limits and reject traversal, escaping links, special
  files and unsafe archive entries. Stage and atomically promote only complete
  installations; preserve the previous version on failure. Plan updates,
  rollback, disk-space checks and cleanup before shipping.
- **Limitations and device gate:** Android filesystems, symlinks, permissions,
  case sensitivity, root ownership and absent privileged mounts may not match a
  Debian installation. Verify extraction, restart persistence, recovery from
  interrupted installation and app-data separation on the target. These steps
  do not solve the execution blocker.

## Embedded graphics and input

- **Candidate:** adapt an embedded local X11 server, subject to execution and
  licensing gates. [Termux:X11](https://github.com/termux/termux-x11) is an
  NDK-built X server, but upstream distributes an Android app and a companion
  package; merely depending on those installed apps violates this project's
  constraints. Its [source and submodules](https://github.com/termux/termux-x11/blob/master/.gitmodules)
  must be audited and integrated into this APK before reuse can be claimed.
  Sharing PRoot `/tmp` and `DISPLAY`, as upstream documents, is not proof of
  integration or socket security here.
- **Rendering and input:** investigate its native renderer and Android view
  integration for an activity-owned Surface/SurfaceView. Translate touch,
  mouse buttons, motion, scrolling and physical key events; investigate Android
  input methods and text composition separately. Do not expose unauthenticated
  TCP listeners; use a private local transport and verify its access controls.
- **Alternatives:** evaluate a Wayland compositor or private local remote-display
  protocol only if embedded X11 is blocked; do not silently substitute VNC.
  X11 and GTK dependencies, performance and display lifecycle remain unverified.
- **Device gate:** launch a single unmodified Mousepad process without a desktop
  environment; test display recreation, rotation, touch, mouse, hardware and
  software keyboards, termination and relaunch. No graphical execution exists yet.

## Lifecycle and security

An eventual runtime must capture stdout, stderr and exit status without blocking
on full pipes, stop the entire process tree, handle activity and process death,
and report errors rather than success. Measure background/foreground behavior
on Android 15; no reliable lifecycle implementation is established yet.

Desktop programs run with the app's Android privileges and can access its
private runtime and user data. PRoot does not isolate a malicious program from
those files or from other programs under the same UID. Request only necessary
permissions, treat application packages as untrusted code, and do not claim a
security sandbox. Any network or filesystem sharing requires explicit design.

## Licensing

[Termux PRoot package metadata](https://github.com/termux/termux-packages/blob/master/packages/proot/build.sh)
identifies GPL-2.0; [Termux:X11](https://github.com/termux/termux-x11/blob/master/LICENSE)
is GPL-3.0. Termux app and PRoot-Distro also have GPL terms; their dependencies,
Debian packages, Xorg, GTK and Mousepad require individual review. Apache 2.0
project code can be used in a GPLv3 combined distribution subject to GPLv3
requirements; compatibility with GPLv2-only components depends on the actual
linking and distribution arrangement and needs review. Before incorporation,
pin exact source versions, preserve notices, verify all licence versions and
exceptions, and provide corresponding source and any required build/install
information. No such runtime components are currently incorporated.
