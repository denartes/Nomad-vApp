# Development

The repository is intended to build in GitHub Actions without a local machine.
Push a branch or open a pull request to run the Android workflow; on success,
download the `nomad-vapp-debug` artifact from the workflow run. Build logs and
reports are uploaded separately, including on failure where available. No
successful workflow run has yet been verified.

The workflow uses JDK 17, Android SDK platform 35, build tools 35.0.0, CMake
3.22.1, NDK 27.3.13750724, Gradle 8.10.2, Android Gradle Plugin 8.7.3 and
Kotlin 2.0.21. It builds the JNI library and packaged Android executable with
the NDK. The two non-Bionic Linux ELF controls are generated from repository
sources using GCC 13.3.0, binutils 2.42 and cross glibc 2.39 packages pinned in
the workflow; the APK includes their build manifest and checksums. The static
ELF uses Linux syscalls directly and has no statically linked third-party
library. The wrapper verifies the Gradle distribution SHA-256.

With the same SDK and JDK available, the CI command is:

```sh
./gradlew --no-daemon --stacktrace --console plain lintDebug testDebugUnitTest assembleDebug
```

The debug APK is expected at `app/build/outputs/apk/debug/`. Building requires
access to Gradle distribution hosting, Google Maven and Maven Central. The
current investigation environment could download Gradle but could not resolve
Google's Maven host, so the Android plugin and APK build were not verified. ELF
header parsing has focused unit tests. No test can substitute for running the
probes on the target device.

To reproduce the Linux ELF artifacts outside CI, install the exact cross
compiler and dependencies listed in `.github/workflows/android.yml`, then run
`bash scripts/build-linux-probes.sh /tmp/nomad-probe-output`. The script rejects
other GCC versions, fixes the source date, records toolchain versions and
produces checksums. Gradle runs this script before packaging assets.
