# Development

The repository is intended to build in GitHub Actions without a local machine.
Push a branch or open a pull request to run the Android workflow; on success,
download the `nomad-vapp-debug` artifact from the workflow run. Build logs and
reports are uploaded separately, including on failure where available. No
successful workflow run has yet been verified.

The workflow uses JDK 17, Android SDK platform 35, build tools 35.0.0, NDK
27.3.13750724, Gradle 8.10.2, Android Gradle Plugin 8.7.3 and Kotlin 2.0.21.
The wrapper verifies the Gradle distribution SHA-256. The NDK is installed for
future native work; there are currently no native components to build.

With the same SDK and JDK available, the CI command is:

```sh
./gradlew --no-daemon --stacktrace --console plain lintDebug testDebugUnitTest assembleDebug
```

The debug APK is expected at `app/build/outputs/apk/debug/`. Building requires
access to Gradle distribution hosting, Google Maven and Maven Central. The
current investigation environment could download Gradle but could not resolve
Google's Maven host, so the Android plugin and APK build were not verified.
No tests or device are currently bundled with the project.
