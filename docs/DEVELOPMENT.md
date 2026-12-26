# Development

The repository is intended to build in GitHub Actions without a local machine.
Push a branch or open a pull request to run the Android workflow; on success,
download the `nomad-vapp-debug` artifact from the workflow run. Signed APK
filenames include the short source commit SHA. Build logs and reports are
uploaded separately, including on failure where available.

The workflow's `gradle/actions/setup-gradle` step restores the Gradle User
Home cache when a compatible cache is available. Check that step's cache
messages and job summary, and the following **Report Gradle dependency cache**
step, to distinguish a restore from a cold cache. A cache hit or existing
files does not guarantee that all dependencies are available offline. Pull
requests normally read but do not write the default-branch cache. Retries reuse
the same Gradle User Home without refreshing dependencies; repository/network
failures are retried up to four times with bounded exponential backoff and
jitter. Non-transient failures exit immediately with Gradle's status.

The retry regression tests run in CI and can be run locally with:

```sh
bash scripts/test-gradle-ci.sh
```

## Persistent debug APK signing

CI applies the persistent PKCS#12 identity to **debug APKs only**. Never replace
the debug key: Android only accepts updates signed with the same identity.
`NOMAD_RELEASE_*` is reserved for a separate future production configuration;
no release signing secrets or production signing requirements are configured.
Release builds do not inherit the debug signing config and are not signed with
the persistent debug key.

### One-time setup from an Android phone

1. Install [Termux from F-Droid](https://f-droid.org/packages/com.termux/) and
   [Termux:API from F-Droid](https://f-droid.org/packages/com.termux.api/)
   from the same source. Open Termux and install the tools:

   ```sh
   pkg update && pkg install openjdk-17 coreutils gnupg termux-api
   ```

2. On the trusted phone, generate the keystore **once** in Termux's private
   storage:

   ```sh
   umask 077
   keytool -genkeypair -v -keystore "$HOME/nomad-debug-signing.p12" \
     -storetype PKCS12 -alias nomad-vapp -keyalg RSA -keysize 3072 \
     -validity 10000
   ```

   Enter and confirm a strong password when prompted, then answer the
   certificate identity questions and confirm the details. For PKCS#12, use the
   same password for the key and keystore; if prompted for a key password, press
   Enter to use the keystore password. Store it in a password manager; do not
   put it on the command line.

3. Keep the original file and create an encrypted backup with a separate
   strong backup passphrase:

   ```sh
   export GPG_TTY="$(tty)"
   gpg --symmetric --cipher-algo AES256 \
     --output "$HOME/nomad-debug-signing.p12.gpg" "$HOME/nomad-debug-signing.p12"
   gpg --decrypt "$HOME/nomad-debug-signing.p12.gpg" | cmp - "$HOME/nomad-debug-signing.p12"
   termux-share -a send "$HOME/nomad-debug-signing.p12.gpg"
   ```

   `cmp` prints nothing on a match. Share the encrypted backup to a storage
   location you control independently of the phone, then retrieve and verify
   it before removing anything. Keep the keystore and backup passwords safely
   stored separately from the backup. Losing the key or password prevents
   future in-place updates. Do not commit the file or place an unencrypted
   copy in shared phone storage, source control, or an issue.

4. On the phone, open
   [the repository Actions secrets page](https://github.com/denartes/Nomad-vApp/settings/secrets/actions)
   in a browser signed in as an administrator. If needed, enable the browser's
   **Desktop site** option. Under **Repository secrets**, tap **New repository
   secret** for each of the following names and values:

   | Secret name | Value |
   | --- | --- |
   | `NOMAD_DEBUG_KEYSTORE_BASE64` | The single-line base64 keystore value from the command below |
   | `NOMAD_DEBUG_STORE_PASSWORD` | The keystore password |
   | `NOMAD_DEBUG_KEY_ALIAS` | `nomad-vapp` |
   | `NOMAD_DEBUG_KEY_PASSWORD` | The same keystore password |

   To copy the encoded keystore without displaying it in the terminal, run:

   ```sh
   base64 -w 0 "$HOME/nomad-debug-signing.p12" | termux-clipboard-set
   ```

   Paste it into the `NOMAD_DEBUG_KEYSTORE_BASE64` value field and save.
   Return to Termux and clear the clipboard immediately:

   ```sh
   printf '' | termux-clipboard-set
   ```

   The clipboard temporarily contains the private key: use only a trusted
   device, keyboard, and browser; do not paste it in chat, logs, or a PR.
   Add and save the other three values separately. GitHub shows secret names
   after saving, but does not show their values again.

5. In GitHub repository settings, remove the old `NOMAD_SIGNING_*` repository
   secrets after adding and verifying the new `NOMAD_DEBUG_*` secrets. Then on
   the repository **Actions** tab, run the **Android** workflow on a trusted
   branch containing this change. Check that **Build and run tests**, **Verify
   packaged QEMU-Henge executable**, and **Upload debug APK** succeed. Download
   `nomad-vapp-debug` and verify that the debug certificate fingerprint remains
   identical in subsequent runs. Forked pull requests do not receive repository
   secrets; their workflows run lint and unit tests without producing a debug
   APK.

Do not commit the keystore or put its contents/passwords in workflow files.
Never regenerate the debug key for later builds. Debug APK packaging fails
locally when any `NOMAD_DEBUG_*` value is missing, and CI runs lint/unit tests
but skips debug APK packaging when secrets are unavailable. This prevents an
unsigned or differently signed APK from being mistaken for an update. The
workflow checks the debug APK certificate fingerprint against the configured
debug key. It retains application ID `org.nomad.vapp`; the Actions run number
remains the monotonically increasing version code.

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

To package a debug APK locally, set `NOMAD_DEBUG_KEYSTORE` to the protected
PKCS#12 file path and set `NOMAD_DEBUG_STORE_PASSWORD`,
`NOMAD_DEBUG_KEY_ALIAS`, and `NOMAD_DEBUG_KEY_PASSWORD` in the environment
before adding `assembleDebug` to that command. Debug APK packaging intentionally
fails when any debug signing value is missing. Release builds never use these
debug credentials; future production release signing will use a separate
`NOMAD_RELEASE_*` configuration.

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
