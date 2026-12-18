plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.omnicode.ai"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.omnicode.ai"
        minSdk = 26
        targetSdk = 34
        versionCode = 17
        versionName = "5.4.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    androidResources {
        noCompress += listOf("gz", "tar", "tar.gz", "part")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation(platform("androidx.compose:compose-bom:2024.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.26.0")
    implementation("org.json:json:20231013")
}

// Launcher icon: decode the bundled logo into mipmap PNGs at build time.
val generateLauncherIcon by tasks.registering {
    val b64File = layout.projectDirectory.file("icon_base64.txt")
    val resDir = layout.projectDirectory.dir("src/main/res")
    inputs.file(b64File)
    doLast {
        val bytes = java.util.Base64.getDecoder()
            .decode(b64File.asFile.readText().replace("\\s".toRegex(), ""))
        listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi").forEach { density ->
            val dir = resDir.dir("mipmap-$density").asFile.apply { mkdirs() }
            dir.resolve("ic_launcher.png").writeBytes(bytes)
            dir.resolve("ic_launcher_round.png").writeBytes(bytes)
        }
        // Adaptive icon foreground = the logo PNG; round icon alias.
        val drawableDir = resDir.dir("drawable-nodpi").asFile.apply { mkdirs() }
        drawableDir.resolve("ic_launcher_foreground_png.png").writeBytes(bytes)
        val anyDir = resDir.dir("mipmap-anydpi-v26").asFile.apply { mkdirs() }
        anyDir.resolve("ic_launcher_round.xml").writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<adaptive-icon xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
            "    <background android:drawable=\"@color/ic_launcher_background\" />\n" +
            "    <foreground android:drawable=\"@drawable/ic_launcher_foreground\" />\n" +
            "</adaptive-icon>\n"
        )
    }
}
tasks.named("preBuild") { dependsOn(generateLauncherIcon) }
// The generated PNG/XML must exist before resources are merged/linked.
tasks.configureEach {
    if (name.contains("Merge") && name.contains("Resources") ||
        name.contains("Process") && name.contains("Resources") ||
        name.contains("Map") && name.contains("Resources")
    ) {
        dependsOn(generateLauncherIcon)
    }
}
