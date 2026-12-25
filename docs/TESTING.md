# Testing

## Automated

CI verifies the Cortex v1.30.12 release ZIP against its pinned SHA-256 and
GitHub Actions provenance (release repository, workflow, tag and source commit)
before staging its ARM64 native libraries. Any download, checksum,
attestation, extraction, or architecture check failure stops the build. The
workflow then runs Android lint, unit tests and a debug APK build and uploads
the APK and diagnostics.

Focused unit tests exercise safe Debian tar extraction, including regular
files, symlinks, hard-link copying, directory traversal and escaping-link
rejection. Existing ELF parser and diagnostic-model tests remain in place.
These tests and a successful Android build do not establish device execution.

## Device acceptance

No physical-device test is claimed by this repository. Install the workflow's
debug APK on a stock, locked Samsung Galaxy S25 running Android 15 with target
SDK 35; no ADB, wireless debugging, root, bootloader changes, external app or
Android security-setting changes are required.

1. Run existing diagnostics first and confirm JNI, Android executable,
filesystem, memory mapping, ptrace and Linux ELF controls still execute or
report their actual unsupported/failure status.
2. Run **Cortex runtime and version** and **Cortex runtime library integrity**.
   Confirm Cortex v1.30.12 and each extracted library's SHA-256 are reported.
3. Run **Debian 12 ARM64 rootfs provisioning** with network available. The app
   reports download/extraction progress, verifies the pinned official OCI
   manifest and layer digests, retains the compressed source image separately,
   and installs under private application storage.
4. Run **Cortex rootfs compatibility preparation**, **Debian distribution
   identification**, then each static ARM64, dynamic glibc, shell, child
   process, filesystem translation, temporary-file, package database and
   termination test. Preserve all exported command arguments, stdout, stderr,
   status, timing and failure details.
5. The first persistence probe writes a guest file and reports **Not tested**.
   Fully close/restart the app, run it again, and confirm it reads the file
   from the previous Android process. A same-process run cannot pass this test.
6. Run All, then copy/share diagnostics. Results are observations, not claims
   of application isolation or general Debian compatibility.

Successful static ARM64 and dynamically linked glibc execution on this target
is the final feasibility gate. Any failure is a blocker for investigation;
do not substitute PRoot, CPU emulation or an unsupported execution path.

## Limitations

Cortex guest identities are simulated, not Android security boundaries.
Programs execute with the app's UID and permissions. Cortex does not provide
namespaces, mounts, real root, systemd, or isolation. Do not install arbitrary
software into the rootfs during this proof of concept; upstream documents that
glibc updates can undo its Android compatibility patches.
