plugins {
    id("com.android.application")
}

apply(from = rootProject.file("gradle/plugin-release-signing.gradle"))

android {
    namespace = "com.anezium.rokidbus.plugin.kakaotalk"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.anezium.rokidbus.plugin.kakaotalk"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

tasks.named("preBuild").configure {
    doFirst {
        check(file("libs/kakaotalk-engine.aar").isFile) {
            "Run plugins/kakaotalk/native/Build-Android.ps1 with the provisioned Go and Android NDK toolchains."
        }
    }
}

dependencies {
    implementation(project(":bus-client"))
    implementation(files("libs/kakaotalk-engine.aar"))
    testImplementation("junit:junit:4.13.2")
}
