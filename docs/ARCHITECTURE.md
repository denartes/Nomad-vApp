# Architecture

## Diagnostics and runtime

The Android activity continues to run independent diagnostics off the UI
thread, display not-tested/running/passed/failed/unsupported states, and support
Run All, individual runs, copy/share and clear. The existing Android/JNI,
filesystem, mapping, ptrace and Linux ELF controls remain available. Cortex
diagnostics run through the same interface and export actual command arguments,
execution mechanism, stdout, stderr, exit status, elapsed time and failures.

`LinuxExecutionBackend` is the generic execution contract;
`CortexRuntimeBackend` implements it without coupling application management
or rootfs provisioning to Cortex. The backend starts the extracted
`libcortex-run.so` from `nativeLibraryDir`, passes the private rootfs, guest
working directory, simulated guest UID/GID, environment and command through
`ProcessBuilder`, streams stdin/stdout/stderr, enforces a timeout and starts it
in a dedicated process session using a small NDK-built launcher. Timeout
handling kills the process group and falls back to observed same-UID descendant
cleanup. Target SDK remains 35. The APK packages Cortex v1.30.12's ARM64
launcher, ELF runner and hook with legacy native-library extraction enabled,
as required for Android to execute the launcher.

Cortex's ELF runner loads Linux ELF programs after the Android-managed launcher
has started; the preload hook maps guest filesystem paths into the rootfs and
provides compatibility behavior. This addresses Android's restriction on
executing downloaded programs directly from writable app-data directories.
The runtime is not PRoot, a VM, CPU emulation, a kernel, or an isolation
boundary. Cortex copies its hook into the rootfs, patches glibc/loader calls to
`set_robust_list`, `rseq` and `clone3` that conflict with Android seccomp, and
converts selected absolute rootfs symlinks to relative links. Re-run its
`--prepare` after adding files that may introduce such links.

## Debian rootfs

The app provisions a Debian 12 ARM64 filesystem from the official Debian
`library/debian` OCI image. The ARM64 manifest and gzip layer digests are pinned
in code and verified before use. The compressed original image stays under
private `filesDir/os-images/`; extraction uses a staging directory and commits
only after validation. Archive extraction preserves symlinks, copies hard
links, rejects traversal/escaping links and unsupported special files, checks
available space, and removes incomplete staging data on failure. Cortex then
prepares a separate writable filesystem in private application storage.

Rootfs installation is not APK-bundled and requires network access the first
time. Its package database is present, but package installation/updates and
apt sandbox configuration are not implemented. Cortex upstream documents
holding glibc packages after preparing the rootfs because package updates can
replace patched glibc files. Debian packages and the official image's contents
have their own licensing obligations.

## Compatibility and security limits

Cortex documents ARM64 Debian/Ubuntu-style glibc 2.36+ root filesystems and
tested Debian 12. Alpine/musl is unsupported. Guest UID/GID values are
simulated process metadata; Android always enforces the app's real UID and
permissions. There are no guest namespaces, mounts, bind mounts, real root,
systemd or application isolation. Static 64-bit path handling has documented
limitations. Direct syscalls and Android-specific restrictions may not be
covered by the hook. Linux applications are untrusted code operating with the
Nomad Android application's privileges and may access files and permissions
available to that app.

The app attempts cleanup of timed-out process groups and observed same-UID
descendants; a guest that deliberately escapes its process group can outlive
that cleanup. This is best-effort process management, not a security boundary.
No compatibility claim is made for a device based on compilation, CI, or
emulator testing.
Physical Galaxy S25 execution of both static ARM64 and dynamically linked
glibc binaries remains an explicit acceptance gate. Failure is a blocker, not
a reason to substitute PRoot or emulation.

## Future layer boundaries

1. **Application management** owns metadata and lifecycle and calls a generic
   runtime interface; it does not manage Cortex internals.
2. **Runtime** executes programs and observes/stops processes. Cortex is the
   initial candidate backend.
3. **OS layer** owns the reusable Debian ARM64 filesystem. The downloaded
   original image remains distinct from Cortex-prepared runtime files.
4. **Platform layer** may later own shared display, input, audio, networking
   and Android filesystem integration.
5. **Application layer** may later own application files and writable
   per-application data independent of OS updates.

Layer composition, overlays, application catalogues, desktop environments,
X11/Wayland, GPU acceleration and launcher integration remain out of scope.
See [testing](TESTING.md), the
[technical investigation](TECHNICAL-INVESTIGATION.md), and
[third-party notices](../THIRD_PARTY_NOTICES.md).
