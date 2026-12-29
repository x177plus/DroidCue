import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// 发布签名与 OrbDrop 安卓版共用同一把钥匙（keystore.properties 与 keystore/ 均在 .gitignore 中）。
val signingProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun signingProp(name: String): String? =
    signingProperties.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
val signingStoreFile = signingProp("KEYSTORE_FILE")
val signingStorePassword = signingProp("KEYSTORE_PW")
val signingKeyAlias = signingProp("KEY_ALIAS")
val signingKeyPassword = signingProp("KEY_PW")
val hasReleaseSigning = signingStoreFile != null && signingStorePassword != null &&
    signingKeyAlias != null && signingKeyPassword != null

android {
    namespace = "dev.droidcue.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.x177plus.droidcue"
        minSdk = 30
        targetSdk = 35
        versionCode = 3
        versionName = "0.0.3"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                val storePath = requireNotNull(signingStoreFile)
                val candidate = File(storePath)
                storeFile = if (candidate.isAbsolute) candidate else rootProject.file(storePath)
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric installs Conscrypt as the JVM JSSE provider; its hostname lookup needs
            // reflective access to InetAddress on JDK 17 so later TLS tests (WebTls/WebConsole)
            // keep working regardless of test class order.
            it.jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
        }
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // Only arm64-v8a is shipped; drop other ABIs from bundled AARs (avoids duplicate libonnxruntime in x86).
        jniLibs.excludes += setOf("lib/armeabi-v7a/**", "lib/x86/**", "lib/x86_64/**")
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.28.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
