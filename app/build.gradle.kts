import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 从 keystore.properties 读取签名密码（文件在 .gitignore 中不提交）
fun File.readProps(): Map<String, String> {
    if (!exists()) return emptyMap()
    return readLines()
        .filter { "=" in it && !it.trimStart().startsWith("#") }
        .associate { line ->
            val (k, v) = line.split("=", limit = 2)
            k.trim() to v.trim()
        }
}

val keystoreProps = rootProject.file("keystore.properties").readProps()

android {
    namespace = "com.cyclink.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.cyclink.app"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file(keystoreProps["storeFile"] ?: "cyclink-release.jks")
            storePassword = keystoreProps["storePassword"] ?: ""
            keyAlias = keystoreProps["keyAlias"] ?: "cyclink"
            keyPassword = keystoreProps["keyPassword"] ?: ""
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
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
        buildConfig = true
    }

    // APK 输出文件名
    applicationVariants.all {
        outputs.all {
            val variantName = name.replaceFirstChar { it.uppercase() }
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl)
                .outputFileName = "骑行畅聊-${variantName}-v${versionName}.apk"
        }
    }
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    // Compose UI
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Activity & Lifecycle
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    // Core
    implementation("androidx.core:core-ktx:1.15.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Hilt (DI)
    // implementation("com.google.dagger:hilt-android:2.53.1")
    // kapt("com.google.dagger:hilt-android-compiler:2.53.1")
    // implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Timber (Logging)
    implementation("com.jakewharton.timber:timber:5.0.1")

    // Debug
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}