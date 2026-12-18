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
        versionCode = 19
        versionName = "5.6.0"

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

// Launcher icon: decode the bundled logo into the res folders while this
// script is evaluated, before any task runs, so resource merging always
// sees the files. No extra source dir and no generation task: AGP rejects
// unregistered generated res dirs inside the build directory.
run {
    val resDir = layout.projectDirectory.dir("src/main/res").asFile
    val b64File = layout.projectDirectory.file("icon_base64.txt").asFile
    // Note: plain "java.util.Base64" does not compile here, because in a
    // Gradle script "java" is the Java plugin extension, not the package.
    val decoder = Class.forName("java.util.Base64")
        .getMethod("getDecoder").invoke(null)
    val bytes = decoder.javaClass
        .getMethod("decode", String::class.java)
        .invoke(decoder, b64File.readText().replace("\\s".toRegex(), ""))
        as ByteArray
    listOf("hdpi", "xhdpi", "xxhdpi", "xxxhdpi").forEach { density ->
        val dir = resDir.resolve("mipmap-$density").apply { mkdirs() }
        dir.resolve("ic_launcher.png").writeBytes(bytes)
        dir.resolve("ic_launcher_round.png").writeBytes(bytes)
    }
    resDir.resolve("drawable-nodpi").apply { mkdirs() }
        .resolve("ic_launcher_foreground_png.png").writeBytes(bytes)
    val anyDir = resDir.resolve("mipmap-anydpi-v26").apply { mkdirs() }
    anyDir.resolve("ic_launcher_round.xml").writeText(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
        "<adaptive-icon xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
        "    <background android:drawable=\"@color/ic_launcher_background\" />\n" +
        "    <foreground android:drawable=\"@drawable/ic_launcher_foreground\" />\n" +
        "</adaptive-icon>\n"
    )
}
