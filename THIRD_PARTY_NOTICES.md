# Third-party notices

The Gradle wrapper scripts and JAR are from
[Gradle 8.10.2](https://github.com/gradle/gradle/tree/v8.10.2), licensed under
the [Apache License 2.0](https://github.com/gradle/gradle/blob/v8.10.2/LICENSE).
The wrapper downloads a separately distributed Gradle binary whose SHA-256 is
pinned in `gradle-wrapper.properties`.

The build resolves Android Gradle Plugin and Kotlin Gradle Plugin as build-time
dependencies; their own distributions contain their applicable notices.

The diagnostic Linux executables are built from repository-owned source. The
static probe uses Linux syscalls directly and contains no statically linked
third-party library. The glibc probe is dynamically linked and does not bundle
glibc or its dynamic loader. The GCC/binutils/cross-glibc packages are CI build
tools and are not distributed in the APK. The APK also contains an Android PIE
and JNI library built from repository-owned C/C++ source with the Android NDK.

The APK includes `libcortex-run.so`, `libcortex-exec.so` and
`libcortex-hook.so` from the Cortex standalone runtime v1.30.12. The release
archive is pinned to SHA-256
`6ca839c7109048a6a56fea61f221116496b47b38b9c58a60b50e38c937a99c16` and source
commit `bd7a9fccb22c82e7a19a6353a58e2054e22e4777` in
`scripts/prepare-cortex-runtime.sh`; CI verifies its GitHub Actions
attestation. The Cortex runtime is licensed under Apache License 2.0. The
complete Apache 2.0 license text is in the repository `LICENSE`. The optional
PTY library is not packaged, so its bundled Zstandard decoder and BSD notice
are not redistributed.

The app can provision a Debian 12 ARM64 root filesystem from the official
`library/debian` OCI image. The ARM64 manifest, configuration and compressed
layer are pinned by SHA-256 in `CortexRootfsProvisioner.kt`, verified before
extraction and stored as private application data rather than included in the
APK. The Debian image and installed packages carry their respective Debian and upstream
licenses; users and redistributors must review those notices before
redistributing provisioned rootfs contents.

Apache Commons Compress 1.27.1 and its Commons IO, Commons Lang and Commons
Codec dependencies are used for safe tar extraction. These libraries are
licensed under Apache License 2.0. Their source and license notices are
available from their Maven Central distributions.

No PRoot, Termux, X11, GTK or Mousepad code or assets are included. Cortex does
not provide application isolation; see the
[architecture and security notes](docs/ARCHITECTURE.md#compatibility-and-security-limits).
