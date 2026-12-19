plugins {
    id("com.android.application")
}

apply(from = rootProject.file("gradle/plugin-release-signing.gradle"))

android {
    namespace = "com.anezium.rokidbus.glasses"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.anezium.rokidbus.glasses"
        minSdk = 31
        targetSdk = 32
        versionCode = 20604
        versionName = "2.6.4"
    }

    buildTypes {
        release {
            val optimize = providers.gradleProperty("nexusOptimizeHubs")
                .map { it.toBooleanStrict() }.getOrElse(false)
            isMinifyEnabled = optimize
            isShrinkResources = optimize
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                rootProject.file("gradle/hub-r8.pro"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        // YodaOS side-load compatibility intentionally keeps this glasses app on API 32.
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":bus-client"))
    implementation(project(":ink-engine"))
    implementation("com.google.android.flexbox:flexbox:3.0.0")
    implementation("com.airbnb.android:lottie:6.7.1")
    implementation("com.rokid.cxr:cxr-service-bridge:1.0-20260522.063600-105")
    implementation("dev.mobile:dadb:1.2.10")
    implementation(project(":kadb-compat"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation("junit:junit:4.13.2")
    // Plain-JUnit ink tests exercise wire JSON against the real org.json, not the
    // throwing android.jar stubs â€” same arrangement as :shared.
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.13")
    // Close the Nav page/draw/SDK/journey feedback loop against its actual compiled phone code.
    testImplementation(files(rootProject.project(":plugin-nav").layout.buildDirectory.file(
        "intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar",
    )).builtBy(":plugin-nav:bundleDebugClassesToRuntimeJar"))
    testRuntimeOnly(files(rootProject.project(":plugin-nav").layout.buildDirectory.file(
        "intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar",
    )).builtBy(":plugin-nav:processDebugResources"))
}
