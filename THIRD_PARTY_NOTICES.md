# Third-party notices

The Gradle wrapper scripts and JAR are from
[Gradle 8.10.2](https://github.com/gradle/gradle/tree/v8.10.2), licensed under
the [Apache License 2.0](https://github.com/gradle/gradle/blob/v8.10.2/LICENSE).
The wrapper downloads a separately distributed Gradle binary whose SHA-256 is
pinned in `gradle-wrapper.properties`.

The build resolves Android Gradle Plugin and Kotlin Gradle Plugin as build-time
dependencies; their own distributions contain their applicable notices.
No PRoot, Termux, Debian, X11, GTK or Mousepad code or assets are included.
Before distributing any of them, audit their exact versions and dependencies,
preserve notices, and satisfy the relevant source-distribution obligations; see
the [licensing investigation](docs/TECHNICAL-INVESTIGATION.md#licensing).
