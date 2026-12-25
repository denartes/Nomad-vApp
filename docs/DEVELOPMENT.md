# Development

The repository is intended to build in GitHub Actions without a local machine.
Push a branch or open a pull request to run the Android workflow; on success,
download the `nomad-vapp-debug` artifact from the workflow run. Build logs and
reports are uploaded separately, including on failure where available. No
successful workflow run has yet been verified.

The workflow uses JDK 17, Android SDK platform 35, build tools 35.0.0, CMake
3.22.1, NDK 27.3.13750724, Gradle 8.10.2, Android Gradle Plugin 8.7.3 and
Kotlin 2.0.21. Before building, CI downloads Cortex runtime v1.30.12, checks
its pinned SHA-256, verifies its GitHub Actions attestation against the pinned
release workflow/tag/source commit, validates the ARM64 ELF libraries and
stages them for APK packaging. CI sets `CORTEX_VERIFY_ATTESTATION=true`; any
attestation failure stops the build. Local Gradle builds verify the same
pinned archive checksum but do not require authenticated GitHub attestation
access. The APK also contains the runtime library hash manifest.

The build creates the JNI library and packaged Android executable with the
NDK. The two non-Bionic Linux ELF controls are generated from repository
sources using GCC 13.3.0, binutils 2.42 and cross glibc 2.39 packages pinned in
the workflow; the APK includes their build manifest and checksums. The static
ELF uses Linux syscalls directly and has no statically linked third-party
library. The wrapper verifies the Gradle distribution SHA-256.

With the same SDK and JDK available, the CI command is:

```sh
./gradlew --no-daemon --stacktrace --console plain \
  :app:prepareCortexRuntime lintDebug testDebugUnitTest assembleDebug
```

The debug APK is expected at `app/build/outputs/apk/debug/`. Building requires
access to Gradle distribution hosting, Google Maven and Maven Central. The
runtime download additionally requires GitHub releases access; provisioning
Debian on the device requires network access to Docker Hub. ELF header parsing
and safe archive extraction have focused unit tests. No test can substitute
for running the probes on the target device.

In the current development environment, Google Maven DNS resolution failed,
so the Android Gradle plugin, full Gradle build, lint and APK packaging could
not be verified locally. Kotlin sources were compiled directly against the
installed API 35 Android SDK; focused JVM tests and extraction of the pinned
Debian image layer were run independently. CI remains the required Android
build check.

To reproduce the Linux ELF artifacts outside CI, install the exact cross
compiler and dependencies listed in `.github/workflows/android.yml`, then run
`bash scripts/build-linux-probes.sh /tmp/nomad-probe-output`. The script rejects
other GCC versions, fixes the source date, records toolchain versions and
produces checksums. Gradle runs this script before packaging assets.
