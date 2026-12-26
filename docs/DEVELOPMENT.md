# Development

The repository is intended to build in GitHub Actions without a local machine.
Push a branch or open a pull request to run the Android workflow; on success,
download the `nomad-vapp-debug` artifact from the workflow run. Signed APK
filenames include the short source commit SHA. Build logs and reports are
uploaded separately, including on failure where available.

## Persistent APK signing

All CI APKs use one PKCS#12 signing identity. Before distributing an APK, create
the key once on a trusted machine and retain a protected offline backup:

```sh
keytool -genkeypair -v -keystore nomad-signing.p12 -storetype PKCS12 \
  -alias nomad-vapp -keyalg RSA -keysize 3072 -validity 10000
base64 -w0 nomad-signing.p12
```

`keytool` prompts for the store and key passwords. Add the base64 output and
those values as GitHub Actions repository or environment secrets:

- `NOMAD_SIGNING_KEYSTORE_BASE64`
- `NOMAD_SIGNING_STORE_PASSWORD`
- `NOMAD_SIGNING_KEY_ALIAS` (for the command above, `nomad-vapp`)
- `NOMAD_SIGNING_KEY_PASSWORD`

Do not commit the keystore or put its contents/passwords in workflow files.
Never regenerate the key for later builds. APK packaging fails locally when
the secrets are not provided, and CI runs lint/unit tests but skips APK
packaging when secrets are unavailable (for example, on forked pull requests).
This prevents an unsigned or differently signed APK from being mistaken for an
update. The workflow checks the APK's certificate fingerprint against the
configured key. It retains application ID `org.nomad.vapp`; the Actions run
number is used as the monotonically increasing version code.

Android rejects an update signed by a different key. A previously installed APK
signed by an ephemeral GitHub-hosted debug key cannot be upgraded in place by
the new persistent key. Before the first persistent-key install, preserve the
guest disk from that legacy debug build. If ADB `run-as` is available for the
installed debug APK, a host-side backup/restore can be performed as follows:

```sh
adb exec-out run-as org.nomad.vapp cat \
  files/vm/alpine-3.22.8/guest-data.raw > guest-data.raw
# After installing the first APK signed by the persistent key:
adb push guest-data.raw /data/local/tmp/nomad-guest-data.raw
adb shell run-as org.nomad.vapp sh -c \
  'mkdir -p files/vm/alpine-3.22.8 && cp /data/local/tmp/nomad-guest-data.raw files/vm/alpine-3.22.8/guest-data.raw'
```

Verify the backup is nonempty and retain it until the restored installation
has been recovered and checked. Provisioning preserves an existing guest disk;
use **Recover / install** to inspect and recover its boot files without
formatting it. If `run-as` is not available, do not uninstall the legacy app
until a non-destructive disk export/recovery method has been established.

The workflow embeds the full Git SHA, Actions run ID, UTC build timestamp,
application version/version code, signing-certificate SHA-256 fingerprint,
and SHA-256 checksums for the installation and recovery scripts in app
diagnostics and VM log exports. APK artifacts include the short Git SHA.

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
./gradlew --no-daemon --stacktrace --console plain lintDebug testDebugUnitTest
```

To package an APK locally, set `NOMAD_SIGNING_KEYSTORE` to the protected
PKCS#12 file path and set `NOMAD_SIGNING_STORE_PASSWORD`,
`NOMAD_SIGNING_KEY_ALIAS`, and `NOMAD_SIGNING_KEY_PASSWORD` in the environment
before adding `assembleDebug` to that command. APK packaging intentionally
fails when any signing value is missing.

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
