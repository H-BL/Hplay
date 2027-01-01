plugins {
    id("com.android.library")
}

android {
    namespace = "com.hpplay.host"
    compileSdk {
        version = release(37)
    }

    useLibrary("android.car", false)

    buildFeatures {
        aidl = true
    }

    defaultConfig {
        // Android 7.0+ (API 24) for ordinary head units. `:airplaymirror` stays at 28 (see its
        // build file); the manifest below overrides that library check with tools:overrideLibrary.
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        // Pre-existing findings in this module, refreshed 2027-01-02 so CI is green again;
        // new/edited code still fails the build.
        baseline = file("lint-baseline.xml")
    }
}

dependencies {
    api(project(":shared"))
    implementation(project(":airplaymirror"))
    implementation(libs.androidx.activity)
    implementation(libs.androidx.savedstate)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    testImplementation(libs.junit)
    // JVM 单测没有 Android 运行时的 org.json 实现，正式包继续使用系统类。
    testImplementation("org.json:json:20231013")
    constraints {
        implementation(libs.androidx.collection) {
            because("Without the Compose BOM, androidx.collection falls back to 1.4.2; keep the 1.5.0 this app already ships.")
        }
        implementation(libs.androidx.emoji2) {
            because("Without the Compose BOM, androidx.emoji2 falls back to 1.3.0; keep the 1.4.0 this app already ships.")
        }
    }
}
