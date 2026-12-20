import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    id("com.android.application")
}

// The verified executable stays under build/. Never ship it in a Nexus APK.
val runtime = layout.buildDirectory.dir("runtime")
val unpackCodex by tasks.registering {
    val archive = rootProject.layout.projectDirectory.file("build/codex-check/arm.tar.gz")
    inputs.file(archive)
    outputs.dir(runtime)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        archive.asFile.inputStream().use {
            DigestInputStream(it, digest).copyTo(OutputStream.nullOutputStream())
        }
        check(HexFormat.of().formatHex(digest.digest()) ==
            "822d7addc8c196cb61a6e34a6f5f95bbd8a60932c348784e70d6535582097a04") {
            "Expected the official Codex 0.179.0 aarch64 Linux musl archive"
        }
        val executable = tarTree(resources.gzip(archive)).matching {
            include("codex-aarch64-unknown-linux-musl")
        }.singleFile
        executable.copyTo(runtime.get().file("arm64-v8a/libcodex.so").asFile, overwrite = true)
    }
}

android {
    namespace = "com.anezium.rokidbus.codexprobe"
    compileSdk = 36
    defaultConfig {
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.179.0-probe"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    sourceSets["debug"].jniLibs.directories.add(runtime.get().asFile.path)
    sourceSets["debug"].kotlin.directories.add(rootProject.file("codex-client/src/fixture/kotlin").path)
    if (providers.gradleProperty("codexLoopback").orNull == "true") {
        sourceSets["debug"].manifest.srcFile("src/loopback/AndroidManifest.xml")
    }
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libcodex.so"
    }
}

androidComponents.beforeVariants { if (it.buildType != "debug") it.enable = false }
tasks.named("preBuild") { dependsOn(unpackCodex) }

dependencies {
    implementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    implementation(project(":codex-client"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
