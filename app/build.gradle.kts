// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

dependencies {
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
    }

    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/linuxProbes/assets"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/nativeProbeJniLibs"))
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/qemuHenge/jniLibs"))
}

val buildQemuHenge by tasks.registering(Exec::class) {
    val outputDirectory = layout.buildDirectory.dir("generated/qemuHenge")
    inputs.files(
        fileTree(rootProject.rootDir) {
            include(
                "app/src/**",
                "app/build.gradle.kts",
                "build.gradle.kts",
                "settings.gradle.kts",
                "gradle/**",
                "gradlew",
                "gradlew.bat",
                "gradle.properties",
                "scripts/**",
                "native/patches/**",
                "README.md",
                "LICENSE",
                "THIRD_PARTY_NOTICES.md",
                "docs/**",
                ".github/workflows/android.yml"
            )
            exclude("**/build/**")
        }
    )
    inputs.property("qemuHengeRevision", "28d4e2906703e241d50eb184437dcea0d062da09")
    inputs.property("qemuRevision", "005c61c0ef6f6ae615283440b4bb7be51b2c6ddd")
    outputs.dir(outputDirectory)
    environment(
        "ANDROID_NDK_HOME",
        android.ndkDirectory.absolutePath
    )
    commandLine(
        "bash",
        rootProject.file("scripts/build-qemu-henge.sh").absolutePath,
        outputDirectory.get().asFile.absolutePath
    )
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

tasks.named("preBuild").configure {
    dependsOn(buildLinuxProbes)
    dependsOn(buildQemuHenge)
}

tasks.matching { it.name == "mergeDebugNativeLibs" }.configureEach {
    dependsOn(
        tasks.matching {
            it.name == "externalNativeBuildDebug" || it.name.startsWith("buildCMakeDebug")
        }
    )
}
