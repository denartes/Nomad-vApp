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

The Android ARM64 APK packages QEMU-Henge. During onboarding the app downloads
pinned Alpine guest kernel/runtime assets from Alpine Linux; they are not
distributed in the APK. The Android workflow publishes a
corresponding-source archive alongside the APK. It contains the exact QEMU and
QEMU-Henge source archives, upstream and Android compatibility patches, build
scripts and dependency provenance needed to reproduce the emulator binary.

QEMU-Henge revision
`28d4e2906703e241d50eb184437dcea0d062da09` and QEMU revision
`005c61c0ef6f6ae615283440b4bb7be51b2c6ddd` are GPL-2.0; QEMU includes some
LGPL-2.1-or-later files. The Henge notices identify libslirp as BSD-3-Clause,
libvhost-user as GPL-2.0-or-later, and the modified Henge engine as GPL-2.0.
The Android build also uses GLib and gvdb (LGPL-2.1-or-later), proxy-libintl
(LGPL-2.0), PCRE2 (BSD-3-Clause), libffi (MIT), and Pixman (MIT). The source
archive contains the exact pinned versions and upstream license texts for
these dependencies. All Android application source is distributed under
GPL-2.0-only.

The configured QEMU TCG support pulls in Berkeley SoftFloat 3e and TestFloat
3e during Meson setup. Both are distributed under the Berkeley/Regents
three-clause BSD license; the source archive includes the pinned revisions and
their original license texts. Nomad explicitly selects Henge at VM launch and
does not fall back to TCG.

The build also uses DTC's libfdt, which is dual-licensed under GPL and
BSD-2-Clause; the build uses the BSD-2-Clause terms. The standalone `dtc`
utility is not packaged in the APK. QEMU also uses keycodemapdb revision
`f5772a62ec52591ff6870b7e8ef32482371f22c6`, whose source and generated
keymaps are dual-licensed under GPL-2.0-or-later and BSD-3-Clause; the build
uses the BSD-3-Clause terms for generated keymaps.

The Gradle wrapper scripts and JAR remain separately licensed under Apache-2.0.
The Android Gradle Plugin, Kotlin plugin, Android SDK/NDK and CI host tools are
build-time tools and are not included as runtime components in the APK.

The Alpine Linux guest kernel and userspace are distributed under their
upstream licenses. The runtime download version and SHA-256 digests are pinned
in `VmProvisioner.kt`; guest license notices and source access are available
from Alpine Linux. No Microsoft installation media is included.
