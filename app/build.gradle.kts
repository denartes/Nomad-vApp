plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

dependencies {
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("commons-io:commons-io:2.18.0")
    testImplementation("junit:junit:4.13.2")
}

android {
    namespace = "org.nomad.vapp"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "org.nomad.vapp"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-Wall", "-Wextra")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/libcortex-*.so"
    }

    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/linuxProbes/assets"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/nativeProbeJniLibs"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/cortexRuntime"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/cortexRuntimeAssets"))
}

val buildLinuxProbes by tasks.registering(Exec::class) {
    val outputDirectory = layout.buildDirectory.dir("generated/linuxProbes")
    inputs.files(fileTree("src/linuxProbe"))
    inputs.property("arm64CrossCompilerVersion", "13.3.0")
    outputs.dir(outputDirectory)
    commandLine(
        "bash",
        rootProject.file("scripts/build-linux-probes.sh").absolutePath,
        outputDirectory.get().asFile.absolutePath
    )
}

val prepareCortexRuntime by tasks.registering(Exec::class) {
    val outputDirectory = layout.buildDirectory.dir("generated/cortexRuntime")
    val assetDirectory = layout.buildDirectory.dir("generated/cortexRuntimeAssets")
    inputs.file(rootProject.file("scripts/prepare-cortex-runtime.sh"))
    inputs.property("cortexVersion", "1.30.12")
    inputs.property("cortexSourceCommit", "bd7a9fccb22c82e7a19a6353a58e2054e22e4777")
    inputs.property(
        "verifyCortexAttestation",
        providers.environmentVariable("CORTEX_VERIFY_ATTESTATION").orElse("false")
    )
    outputs.dir(outputDirectory)
    outputs.dir(assetDirectory)
    commandLine(
        "bash",
        rootProject.file("scripts/prepare-cortex-runtime.sh").absolutePath,
        outputDirectory.get().asFile.absolutePath,
        assetDirectory.get().asFile.absolutePath
    )
}

tasks.named("preBuild").configure {
    dependsOn(buildLinuxProbes, prepareCortexRuntime)
}

tasks.matching { it.name == "mergeDebugNativeLibs" }.configureEach {
    dependsOn(
        tasks.matching {
            it.name == "externalNativeBuildDebug" || it.name.startsWith("buildCMakeDebug")
        }
    )
}
