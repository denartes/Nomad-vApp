# Development

The repository is intended to build in GitHub Actions without a local machine.
Push a branch or open a pull request to run the Android workflow; on success,
download the `nomad-vapp-debug` artifact from the workflow run. Build logs and
reports are uploaded separately, including on failure where available. No
successful workflow run has yet been verified.

The workflow uses JDK 17, Android SDK platform 35, build tools 35.0.0, CMake
3.22.1, NDK 27.3.13750724, Gradle 8.10.2, Android Gradle Plugin 8.7.3 and
Kotlin 2.0.21. It builds the JNI library, the packaged QEMU-Henge ARM64 system
emulator, and the two Linux ELF test controls. The native build script pins
QEMU-Henge/QEMU source revisions and SHA-256 checksums for dependencies; the
workflow uploads the GPL corresponding-source archive with the APK.
The non-Bionic Linux ELF controls use GCC 13.3.0, binutils 2.42 and cross
glibc 2.39 packages pinned in the workflow. The Gradle wrapper verifies the
Gradle distribution SHA-256.

With the same SDK and JDK available, the CI command is:

```sh
./gradlew --no-daemon --stacktrace --console plain lintDebug testDebugUnitTest assembleDebug
```

The debug APK is expected at `app/build/outputs/apk/debug/`, and the matching
native source archive is under `app/build/generated/qemuHenge/`. Building requires
access to Gradle distribution hosting, Google Maven and Maven Central. The
current investigation environment could download Gradle but could not resolve
Google's Maven host, so the Android plugin and APK build were not verified. ELF
header parsing has focused unit tests. No test can substitute for running the
probes on the target device.

To reproduce the QEMU-Henge ARM64 executable outside CI, install Android NDK
27.3.13750724, Meson 1.5.2, Ninja, Autoconf/Automake, and pkg-config, then run:

```sh
bash scripts/build-qemu-henge.sh /tmp/nomad-qemu-output
```

The script downloads only checksum-pinned source archives, builds dependencies
and QEMU-Henge for Android API 35, and verifies the output ELF architecture and
Android linker before producing the source archive. Gradle invokes this script
as a pre-build task.

To reproduce the Linux ELF artifacts outside CI, install the exact cross
compiler and dependencies listed in `.github/workflows/android.yml`, then run
`bash scripts/build-linux-probes.sh /tmp/nomad-probe-output`. The script rejects
other GCC versions, fixes the source date, records toolchain versions and
produces checksums. Gradle runs this script before packaging assets.
