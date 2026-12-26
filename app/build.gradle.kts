// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

import java.io.FileInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingStorePath = providers.environmentVariable("NOMAD_SIGNING_KEYSTORE").orNull
val signingStorePassword = providers.environmentVariable("NOMAD_SIGNING_STORE_PASSWORD").orNull
val signingKeyAlias = providers.environmentVariable("NOMAD_SIGNING_KEY_ALIAS").orNull
val signingKeyPassword = providers.environmentVariable("NOMAD_SIGNING_KEY_PASSWORD").orNull
val signingConfigured = listOf(
    signingStorePath,
    signingStorePassword,
    signingKeyAlias,
    signingKeyPassword
).all { !it.isNullOrBlank() }
val signingStore = signingStorePath?.let(::file)
val signingCertificateFingerprint = if (signingConfigured) {
    val keyStore = KeyStore.getInstance("PKCS12")
    FileInputStream(checkNotNull(signingStore)).use {
        keyStore.load(it, checkNotNull(signingStorePassword).toCharArray())
    }
    val certificate = keyStore.getCertificate(checkNotNull(signingKeyAlias))
        ?: throw GradleException("The configured APK signing alias has no certificate.")
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString(":") { "%02X".format(it) }
} else {
    "UNAVAILABLE"
}
val buildCommit = providers.environmentVariable("GITHUB_SHA")
    .orElse(providers.environmentVariable("NOMAD_GIT_SHA"))
    .orNull?.takeIf(String::isNotBlank) ?: run {
        val process = ProcessBuilder("git", "rev-parse", "HEAD")
            .directory(rootProject.rootDir)
            .start()
        val revision = process.inputStream.bufferedReader().use { it.readText().trim() }
        if (process.waitFor() != 0 || revision.isBlank()) {
            throw GradleException("Unable to identify the source Git commit for this APK.")
        }
        revision
    }
val buildRunId = providers.environmentVariable("GITHUB_RUN_ID").orElse("local-no-actions-run").get()
val buildTimestamp = providers.environmentVariable("NOMAD_BUILD_TIMESTAMP")
    .orElse(Instant.now().toString())
    .get()
val buildVersionCode = providers.environmentVariable("NOMAD_VERSION_CODE")
    .orNull?.toIntOrNull() ?: 1

if (!signingConfigured && gradle.startParameter.taskNames.any {
        it.equals("build", ignoreCase = true) ||
            it.equals("assemble", ignoreCase = true) ||
            it.contains("assemble", ignoreCase = true) ||
            it.contains("bundle", ignoreCase = true) ||
            it.contains("package", ignoreCase = true) ||
            it.contains("install", ignoreCase = true)
    }
) {
    throw GradleException(
        "APK packaging requires the persistent Nomad signing secrets. " +
            "See docs/DEVELOPMENT.md; refusing to use a different signing identity."
    )
}

gradle.taskGraph.whenReady { graph ->
    val apkTasksWithoutSigning = graph.allTasks.filter {
        it.name.matches(Regex("(package|assemble|bundle|install)(Debug|Release)(AndroidTest)?"))
    }
    if (!signingConfigured && apkTasksWithoutSigning.isNotEmpty()) {
        throw GradleException(
            "APK packaging requires the persistent Nomad signing secrets. " +
                "Refusing to produce an APK with a different signing identity."
        )
    }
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
        versionCode = buildVersionCode
        versionName = "0.1.0"
        buildConfigField("String", "GIT_COMMIT_SHA", "\"$buildCommit\"")
        buildConfigField("String", "GITHUB_ACTIONS_RUN_ID", "\"$buildRunId\"")
        buildConfigField("String", "BUILD_TIMESTAMP", "\"$buildTimestamp\"")
        buildConfigField("String", "SIGNING_CERT_SHA256", "\"$signingCertificateFingerprint\"")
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

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (signingConfigured) {
            create("nomadPersistent") {
                storeFile = signingStore
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        configureEach {
            if (signingConfigured) signingConfig = signingConfigs.getByName("nomadPersistent")
        }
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
