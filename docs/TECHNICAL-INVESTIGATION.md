# Cortex and Debian runtime investigation

## Evidence and validation status

The implementation integrates the standalone Cortex v1.30.12 ARM64 runtime
behind `LinuxExecutionBackend`, provisions a Debian 12 ARM64 root filesystem,
and adds independent Cortex diagnostics. Existing Android and Linux feasibility
probes remain present. Compilation, lint, unit tests, attestation verification
and device execution are separate checks; none implies another. No physical
Galaxy S25 execution result is claimed. In particular, execution of both the
static Linux ELF and dynamically linked glibc ELF on that device remains the
acceptance gate.

## Cortex architecture

The upstream [embedding guide](https://github.com/ssfuisu/cortex/blob/v1.30.12/docs/embedding.md),
[technical description](https://github.com/ssfuisu/cortex/blob/v1.30.12/docs/TECHNICAL.md)
and [v1.30.12 release](https://github.com/ssfuisu/cortex/releases/tag/v1.30.12)
describe the standalone runtime package. `libcortex-run.so` is started from
Android's extracted native-library directory. It performs rootfs preparation
and uses `libcortex-exec.so` to load Linux ELF files. `libcortex-hook.so` is
preloaded into guest programs to map rootfs paths and provide compatibility
behavior. There is no PRoot, syscall tracing, VM or CPU emulation in this
execution path. The app packages the three required ARM64 libraries; the
optional PTY library is not used.

The app passes rootfs path, guest working directory, simulated UID/GID,
environment variables, executable and arguments directly to a `ProcessBuilder`.
It captures stdin, stdout, stderr and exit status, enforces timeouts, and
starts the process in a dedicated session and kills its process group on
timeout, with a fallback to observed same-UID descendant cleanup. These guest
identities are not Android privileges. All guest processes have the Android
application's real UID, access and permissions.

Cortex prepares a compatible rootfs by copying its hook into `/usr/lib`,
patching glibc and `ld.so` calls to `set_robust_list`, `rseq` and `clone3` that
conflict with Android seccomp, and converting selected absolute symlinks to
relative links. Run Cortex with `--prepare` again if adding files that may add
absolute symlinks. Keep the original downloaded OS image separate from its
prepared writable rootfs, as this app does.

The upstream guide documents ARM64 Debian/Ubuntu-style glibc 2.36+ rootfs;
Debian 12 is listed as tested. Alpine/musl is unsupported. Limitations include
no namespaces, mounts, bind mounts, real root, systemd or application
isolation, and static 32-bit path handling. Cortex's own app also installs
wrappers and configures apt which are not part of this runtime package. Its
guide recommends disabling apt's sandbox and holding glibc packages because
package updates can replace the patched files. Nomad does not configure or run
apt in this proof of concept.

## Runtime and rootfs integrity

The runtime archive URL, release version, Cortex source commit and published
archive SHA-256 are pinned in `scripts/prepare-cortex-runtime.sh`. Android CI
uses `gh attestation verify` and requires the expected Cortex repository,
release workflow, source tag and source commit. The script fails closed on
download, checksum, provenance, archive-integrity or ARM64 ELF verification
failures. The GitHub Actions token is scoped to read attestations. A local
build can verify the pinned SHA-256 without an attestation; only CI enables
mandatory upstream provenance verification.

The Debian rootfs is downloaded from Docker Hub's official `library/debian`
OCI repository as a version-pinned Debian 12 ARM64 image, not from a PRoot
runtime. The ARM64 OCI manifest, image configuration and single gzip layer
SHA-256 digests are embedded in `CortexRootfsProvisioner`. The app verifies the
raw manifest digest, config digest and ARM64 metadata, layer metadata,
compressed byte count and layer digest. The compressed image
remains under `filesDir/os-images/`; extraction is staged under private app
storage and promoted only after validating Debian 12 and its package database.
Interrupted `.part` downloads and staging trees are discarded and retried;
an existing installed filesystem is not replaced until the new one validates.

Tar extraction rejects absolute and parent-traversal archive paths, escaping
symlink targets, paths traversing escaping links and unsupported special
entries. It preserves symlinks and recreates hard-link contents as file copies,
since Android apps cannot make hard links. Available storage is checked before
download and expanded data is bounded. First-time provisioning requires
network connectivity and substantial private storage. Debian package contents
have their own license obligations; review them before redistributing a
provisioned rootfs.

## Security and platform caveats

Android target SDK stays at 35. Native libraries are packaged with legacy
extraction because Cortex's launcher must be executable from the
Android-managed native library directory; the guest executables are loaded
through Cortex rather than directly executed from app data. The app's existing
diagnostics continue to inspect runtime-specific device behavior.

Root, bootloader unlocking, ADB, wireless debugging, companion applications
and Android security-setting changes are neither required nor acceptable
substitutes. A successful CI build or emulator test does not establish
Galaxy S25/Android 15 compatibility. Record actual device command arguments,
paths, outputs, errors and statuses. Treat any failed static or glibc execution
as a blocker; do not silently switch to PRoot or emulation.

Cortex is not an application sandbox. A Linux application is untrusted code
running with the Nomad Android app's real privileges. Same-UID process cleanup
is best-effort lifecycle management, not containment. Direct syscalls, Android
seccomp, SELinux, filesystem behavior and individual application requirements
can still limit compatibility.

## Future responsibilities

Application management should call the generic runtime contract and remain
independent of Cortex. The OS layer owns versioned reusable rootfs data; the
platform layer may later provide display, input, audio, network or filesystem
integration; application data should remain distinct from OS updates. Layer
composition, graphical environments, GPU acceleration, catalogs and launcher
integration are later milestones and are not implemented here.

## Licensing

Cortex v1.30.12 is Apache-2.0. The packaged Cortex libraries and release
archive have pinned provenance and hashes; the required notices are recorded
in [`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md). The optional PTY
library, which contains a Zstandard decoder under BSD terms, is not included.
Apache Commons Compress and Commons IO are also Apache-2.0. Debian rootfs
packages and dependencies carry their individual terms. Preserve applicable
notices and review package licenses before redistribution.
