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

// Launcher icon: decode the bundled logo into a generated res dir.
// Files are written while this script is evaluated, before any task runs,
// so resource merging always sees them (task-order matching failed before:
// real task names are mergeDebugResources etc., lowercase).
val iconResDir = layout.buildDirectory.dir("generated/icon-res").get().asFile
fun writeLauncherIconFiles() {
    val b64File = layout.projectDirectory.file("icon_base64.txt").asFile
    val bytes = java.util.Base64.getDecoder()
        .decode(b64File.readText().replace("\\s".toRegex(), ""))
    listOf("hdpi", "xhdpi", "xxhdpi", "xxxhdpi").forEach { density ->
        val dir = iconResDir.resolve("mipmap-$density").apply { mkdirs() }
        dir.resolve("ic_launcher.png").writeBytes(bytes)
        dir.resolve("ic_launcher_round.png").writeBytes(bytes)
    }
    iconResDir.resolve("drawable-nodpi").apply { mkdirs() }
        .resolve("ic_launcher_foreground_png.png").writeBytes(bytes)
    val anyDir = iconResDir.resolve("mipmap-anydpi-v26").apply { mkdirs() }
    anyDir.resolve("ic_launcher_round.xml").writeText(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
        "<adaptive-icon xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
        "    <background android:drawable=\"@color/ic_launcher_background\" />\n" +
        "    <foreground android:drawable=\"@drawable/ic_launcher_foreground\" />\n" +
        "</adaptive-icon>\n"
    )
}
writeLauncherIconFiles()
// Regenerate before resource tasks too, in case a clean wiped the build dir.
val generateLauncherIcon by tasks.registering {
    doLast { writeLauncherIconFiles() }
}
android.sourceSets.getByName("main") {
    res.srcDir(iconResDir)
}
tasks.configureEach {
    if ((name.startsWith("merge") || name.startsWith("process") ||
            name.startsWith("map")) &&
        (name.contains("Resources") || name.contains("SourceSet"))
    ) {
        dependsOn(generateLauncherIcon)
    }
}
