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

No PRoot, Termux, Debian, X11, GTK or Mousepad code or assets are included.
Before distributing any of them, audit their exact versions and dependencies,
preserve notices, and satisfy the relevant source-distribution obligations; see
the [licensing investigation](docs/TECHNICAL-INVESTIGATION.md#licensing).

QEMU-Henge is under evaluation only and is not included in the source tree or
APK. Its upstream GPL-2.0 terms and the exact terms of QEMU, patches,
dependencies and any distributed binary must be reviewed before integration.
Process separation alone is not treated as establishing license
compatibility.
