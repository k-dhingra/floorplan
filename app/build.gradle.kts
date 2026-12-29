plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// -PfakeCloud points a debug build at fakecloud/ on the host machine. Release builds ignore it.
// -PfakeCloud=127.0.0.1 reaches it through `adb reverse`, which Android 17 doesn't count as the local network.
val fakeCloud = providers.gradleProperty("fakeCloud").isPresent
val fakeHost = providers.gradleProperty("fakeCloud").orNull?.ifEmpty { null } ?: "10.0.2.2"

android {
    namespace = "app.floorplan"
    compileSdk = 37
    defaultConfig {
        applicationId = "app.floorplan"
        minSdk = 28
        targetSdk = 37
        versionCode = 21
        versionName = "0.14.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true; buildConfig = true }
    buildTypes {
        debug {
            // -PnextVersion makes the build that the update test installs over the normal one.
            if (providers.gradleProperty("nextVersion").isPresent) { defaultConfig.versionCode = 9999; defaultConfig.versionName = "99.0.0" }
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "FAKE_CLOUD", fakeCloud.toString())
            buildConfigField("String", "FAKE_HOST", "\"$fakeHost\"")
        }
        release {
            isMinifyEnabled = true; isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "FAKE_CLOUD", "false")
            buildConfigField("String", "FAKE_HOST", "\"\"")
            // Personal sideload only: updates must be built on the same PC to install over the top.
            signingConfig = signingConfigs.getByName("debug")
        }
        // The release build pointed at fakecloud/, so what is tested has been through the same shrinking.
        create("trial") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            matchingFallbacks += "release"
            buildConfigField("boolean", "FAKE_CLOUD", "true")
            buildConfigField("String", "FAKE_HOST", "\"$fakeHost\"")
        }
    }
    sourceSets.getByName("trial").res.directories.add("src/debug/res")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += setOf("META-INF/*.md", "META-INF/LICENSE*", "about.html", "bundle.properties") }
    lint { disable += "NewerVersionAvailable" }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.compose.runtime:runtime:1.11.1")
    implementation("org.jetbrains.compose.foundation:foundation:1.11.1")
    implementation("org.jetbrains.compose.ui:ui:1.11.1")
    implementation("org.jetbrains.compose.material3:material3:1.11.0-alpha07")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
